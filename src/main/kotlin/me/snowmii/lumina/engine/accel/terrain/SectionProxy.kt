package me.snowmii.lumina.engine.accel.terrain

import me.snowmii.lumina.engine.accel.closingOnFailure
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.accel.AccelerationStructure
import me.snowmii.lumina.vk.accel.BoxBlas
import me.snowmii.lumina.vk.commands.AsyncGpuReadback
import me.snowmii.lumina.vk.commands.barrierAfterAccelerationStructureBuild
import me.snowmii.lumina.vk.commands.bufferBarrier
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.commands.fillBuffer
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.VulkanMemory
import net.minecraft.core.SectionPos.SECTION_SIZE
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.KHRAccelerationStructure as AS

/** A section-sized box BLAS standing in for sections that have no geometry yet. */
internal class ProxyAabbBlas private constructor(
    private val acceleration: AccelerationStructure,
    private val storage: DeviceBuffer,
    private val input: DeviceBuffer,
    private val scratch: DeviceBuffer,
) : AutoCloseable {
    val address: Long get() = acceleration.deviceAddress()

    override fun close() {
        acceleration.close()
        storage.close()
        input.close()
        scratch.close()
    }

    companion object {
        private val BOX = floatArrayOf(0f, 0f, 0f, SECTION_SIZE.toFloat(), SECTION_SIZE.toFloat(), SECTION_SIZE.toFloat())
        private val BOX_BYTES = BOX.size * Float.SIZE_BYTES.toLong()

        fun record(context: VulkanContext, command: VkCommandBuffer): ProxyAabbBlas {
            val device = context.requireVkDevice()
            val scratchAlignment = VulkanMemory.scratchAlignment(context.requireVkPhysicalDevice())
            return closingOnFailure { owned ->
                val input = DeviceBuffer.createHostVisible(
                    device, BOX_BYTES, AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR,
                    deviceAddress = true,
                ).also(owned::add)
                input.mapped().asFloatBuffer().put(BOX)
                val box = BoxBlas(
                    input.deviceAddress(device), BOX_BYTES, AS.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR,
                )
                val sizes = box.sizes(device)
                val storage = DeviceBuffer.createDeviceLocal(
                    device, sizes.structure, AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, true,
                ).also(owned::add)
                val acceleration = AccelerationStructure.create(
                    device, storage, AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR, sizes.structure,
                ).also(owned::add)
                val scratch = DeviceBuffer.createDeviceLocal(
                    device, sizes.buildScratch + scratchAlignment, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true,
                ).also(owned::add)
                command.memoryBarrier(
                    VK10.VK_PIPELINE_STAGE_HOST_BIT,
                    AS.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                    VK10.VK_ACCESS_HOST_WRITE_BIT, AS.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR,
                )
                val scratchAddress = VulkanMemory.alignUp(scratch.deviceAddress(device), scratchAlignment)
                box.build(command, acceleration.handle(), scratchAddress)
                command.barrierAfterAccelerationStructureBuild()
                ProxyAabbBlas(acceleration, storage, input, scratch)
            }
        }
    }
}

internal class ProxyRequestReadback(private val context: VulkanContext) : AutoCloseable {
    private val device = context.requireVkDevice()
    private val slots = ArrayList<Slot>()
    private var closed = false
    private var generation = 0L

    @Synchronized
    fun acquire(slotCount: Int, sceneRevision: Long): Lease {
        check(!closed)
        val size = Integer.highestOneBit(maxOf(1, wordsFor(slotCount) * 2 - 1)).toLong() * Int.SIZE_BYTES
        var slot = slots.firstOrNull { !it.leased && it.token == null && it.size >= size }
        if (slot == null) {
            val unused = slots.firstOrNull { !it.leased && it.token == null }
            if (unused != null) {
                slots.remove(unused)
                unused.destroy()
            }
            slot = Slot(size).also(slots::add)
        }
        slot.leased = true
        slot.slotCount = slotCount
        slot.generation = generation
        slot.sceneRevision = sceneRevision
        return Lease(slot)
    }

    @Synchronized
    fun invalidate() {
        generation++
    }

    @Synchronized
    fun poll(onFrame: () -> Unit = {}, onHit: (Int, Long) -> Unit) {
        var polled = false
        for (slot in slots) {
            val token = slot.token ?: continue
            if (!context.isComplete(token)) continue
            val bytes = slot.readback.pollIfComplete()
            if (bytes != null && slot.generation == generation) {
                if (!polled) {
                    onFrame()
                    polled = true
                }
                val words = wordsFor(slot.slotCount)
                for (wordIndex in 0 until words) {
                    var bits = bytes.getInt(wordIndex * Int.SIZE_BYTES)
                    while (bits != 0) {
                        val index = wordIndex * Int.SIZE_BITS + Integer.numberOfTrailingZeros(bits)
                        if (index < slot.slotCount) onHit(index, slot.sceneRevision)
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
            command.bufferBarrier(
                bufferHandle, sizeBytes,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
            )
        }

        fun recordReadback(command: VkCommandBuffer) {
            check(live && !copied)
            check(slot.readback.beginRecord(sizeBytes))
            command.bufferBarrier(
                bufferHandle, sizeBytes,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_SHADER_WRITE_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                VK10.VK_ACCESS_TRANSFER_READ_BIT,
            )
            command.copyBuffer(bufferHandle, slot.readback.handle, sizeBytes)
            slot.readback.recordHostBarrier(command, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
            copied = true
        }

        fun markSubmitted(value: CompletionToken) {
            check(live)
            if (token == null || value > token!!) token = value
        }

        override fun close() = synchronized(this@ProxyRequestReadback) {
            if (!live) return@synchronized
            live = false
            slot.leased = false
            val submitted = token
            slot.token = submitted
            if (submitted != null && copied) slot.readback.onSubmitted(submitted)
            if (closed) retire(slot)
        }
    }

    internal inner class Slot(val size: Long) {
        val deviceBuffer = DeviceBuffer.createDeviceLocal(
            device, size,
            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT or
                VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
            false,
        )
        val readback = AsyncGpuReadback(context, VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT)
        var leased = false
        var token: CompletionToken? = null
        var slotCount = 0
        var generation = 0L
        var sceneRevision = 0L

        fun destroy() {
            readback.close()
            deviceBuffer.close()
        }
    }

    private fun retire(slot: Slot) {
        val token = slot.token
        if (token == null) slot.destroy() else context.retire(token) { slot.destroy() }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        for (slot in slots) if (!slot.leased) retire(slot)
        slots.clear()
    }
}

private fun wordsFor(slots: Int): Int = (slots + Int.SIZE_BITS - 1) / Int.SIZE_BITS
