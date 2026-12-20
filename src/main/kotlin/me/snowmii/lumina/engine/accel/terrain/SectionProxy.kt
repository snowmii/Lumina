package me.snowmii.lumina.engine.accel.terrain

import me.snowmii.lumina.engine.accel.AccelResources
import me.snowmii.lumina.engine.accel.closingOnFailure
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.accel.AccelerationStructure
import me.snowmii.lumina.vk.accel.BoxBlas
import me.snowmii.lumina.vk.commands.AsyncGpuReadback
import me.snowmii.lumina.vk.commands.barrierAfterAccelerationStructureBuild
import me.snowmii.lumina.vk.commands.barrierAfterTransfer
import me.snowmii.lumina.vk.commands.bufferBarrier
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.commands.fillBuffer
import me.snowmii.lumina.vk.memory.DeviceBuffer
import net.minecraft.core.SectionPos.SECTION_SIZE
import net.minecraft.util.Mth
import org.lwjgl.vulkan.KHRAccelerationStructure as AS
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer

internal class ProxyAabbBlas private constructor(
    private val acceleration: AccelerationStructure, private val storage: DeviceBuffer,
) : AutoCloseable {
    val address: Long get() = acceleration.deviceAddress()
    override fun close() { acceleration.close(); storage.close() }

    companion object {
        private val BOX = floatArrayOf(0f, 0f, 0f, SECTION_SIZE.toFloat(), SECTION_SIZE.toFloat(), SECTION_SIZE.toFloat())
        private val BOX_BYTES = BOX.size * Float.SIZE_BYTES.toLong()

        fun record(resources: AccelResources, command: VkCommandBuffer): ProxyAabbBlas = closingOnFailure { owned ->
            val device = resources.device
            val inputAddress = resources.arenas.uploadTransient(command, BOX_BYTES, Long.SIZE_BYTES.toLong()) { it.asFloatBuffer().put(BOX) }
            val box = BoxBlas(inputAddress, BOX_BYTES, AS.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
            val sizes = box.sizes(device)
            val storage = DeviceBuffer.createDeviceLocal(device, sizes.structure, AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, true).also(owned::add)
            val accel = AccelerationStructure.create(device, storage, AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR, sizes.structure).also(owned::add)
            val scratch = resources.arenas.transient.allocate(sizes.buildScratch, resources.scratchAlignment).address
            command.barrierAfterTransfer()
            box.build(command, accel.handle(), scratch)
            command.barrierAfterAccelerationStructureBuild()
            ProxyAabbBlas(accel, storage)
        }
    }
}

internal class ProxyRequestReadback(private val context: VulkanContext) : AutoCloseable {
    private val device = context.requireVkDevice()
    private val slots = ArrayList<Slot>()
    private var closed = false
    private var generation = 0L

    fun acquire(slotCount: Int, sceneRevision: Long): Lease {
        check(!closed)
        val size = Mth.smallestEncompassingPowerOfTwo(maxOf(1, wordsFor(slotCount))).toLong() * Int.SIZE_BYTES
        var slot = slots.firstOrNull { !it.leased && it.token == null && it.size >= size }
        if (slot == null) {
            slots.firstOrNull { !it.leased && it.token == null }?.let { slots.remove(it); it.destroy() }
            slot = Slot(size).also(slots::add)
        }
        slot.leased = true; slot.slotCount = slotCount; slot.generation = generation; slot.sceneRevision = sceneRevision
        return Lease(slot)
    }

    fun invalidate() { generation++ }

    fun poll(onFrame: () -> Unit = {}, onHit: (Int, Long) -> Unit) {
        var polled = false
        for (slot in slots) {
            val token = slot.token ?: continue
            if (!context.isComplete(token)) continue
            val bytes = slot.readback.pollIfComplete()
            if (bytes != null && slot.generation == generation) {
                if (!polled) { onFrame(); polled = true }
                for (w in 0 until wordsFor(slot.slotCount)) {
                    var bits = bytes.getInt(w * Int.SIZE_BYTES)
                    while (bits != 0) {
                        val idx = w * Int.SIZE_BITS + Integer.numberOfTrailingZeros(bits)
                        if (idx < slot.slotCount) onHit(idx, slot.sceneRevision)
                        bits = bits and (bits - 1)
                    }
                }
            }
            slot.token = null
        }
    }

    internal inner class Lease internal constructor(private val slot: Slot) : AutoCloseable {
        private var live = true
        private var copied = false
        private var token: CompletionToken? = null
        val bufferHandle: Long get() = slot.deviceBuffer.handle()
        val sizeBytes: Long get() = slot.size

        fun clear(command: VkCommandBuffer) {
            check(live)
            command.fillBuffer(bufferHandle, 0L, sizeBytes, 0)
            command.bufferBarrier(bufferHandle, sizeBytes, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT)
        }

        fun recordReadback(command: VkCommandBuffer) {
            val usedBytes = wordsFor(slot.slotCount).toLong() * Int.SIZE_BYTES
            check(live && !copied && usedBytes in 1..sizeBytes && slot.readback.beginRecord(sizeBytes))
            command.bufferBarrier(
                bufferHandle, usedBytes,
                context.shaderStages or VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_ACCESS_SHADER_WRITE_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_TRANSFER_READ_BIT,
            )
            command.copyBuffer(bufferHandle, slot.readback.handle, usedBytes)
            slot.readback.recordHostBarrier(
                command, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT, usedBytes,
            )
            copied = true
        }

        fun markSubmitted(value: CompletionToken) {
            check(live)
            if (token == null || value > token!!) token = value
        }

        override fun close() {
            if (!live) return
            live = false; slot.leased = false; slot.token = token
            if (token != null && copied) slot.readback.onSubmitted(token!!)
            if (closed) retire(slot)
        }
    }

    internal inner class Slot(val size: Long) {
        val deviceBuffer = DeviceBuffer.createDeviceLocal(device, size,
            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, false)
        val readback = AsyncGpuReadback(context, VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT)
        var leased = false; var token: CompletionToken? = null; var slotCount = 0; var generation = 0L; var sceneRevision = 0L
        fun destroy() { readback.close(); deviceBuffer.close() }
    }

    private fun retire(slot: Slot) {
        val t = slot.token
        if (t == null) slot.destroy() else context.retire(t, slot::destroy)
    }

    override fun close() {
        if (closed) return
        closed = true
        for (slot in slots) if (!slot.leased) retire(slot)
        slots.clear()
    }
}

private fun wordsFor(slots: Int): Int = (slots + Int.SIZE_BITS - 1) / Int.SIZE_BITS
