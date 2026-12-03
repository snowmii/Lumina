package me.snowmii.lumina.engine.gi

import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.GpuBarriers
import me.snowmii.lumina.vk.VulkanContext
import net.minecraft.core.SectionPos
import org.joml.Vector3f
import org.joml.Vector3fc
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.KHRRayTracingPipeline
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import kotlin.math.cos

internal class SharcCache(private val context: VulkanContext) : AutoCloseable {
    private val buffer = DeviceBuffer.createDeviceLocal(
        context.requireVkDevice(), BYTE_SIZE,
        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, false,
    )
    private val changed = LongOpenHashSet()
    private val header = MemoryUtil.memAllocInt(HEADER_UPLOAD_WORDS)
    private var needsClear = true
    private var changedEverywhere = false
    private val lastSunDirection = Vector3f(Float.NaN)
    private var lastSunScale = Double.NaN
    private var lastBlockLightScale = Double.NaN

    fun handle(): Long = buffer.handle()

    fun markSectionsChanged(sectionKeys: List<Long>) {
        if (needsClear || changedEverywhere) return
        for (i in 0 until sectionKeys.size) {
            changed.add(sectionKeys[i])
            if (changed.size > MAX_CHANGED) {
                changedEverywhere = true
                changed.clear()
                return
            }
        }
    }

    fun invalidate() {
        needsClear = true
        changedEverywhere = false
        changed.clear()
    }

    fun observeLighting(sunDirection: Vector3fc, sunScale: Double, blockLightScale: Double) {
        val sunJumped = sunDirection.dot(lastSunDirection) < SUN_JUMP_COSINE
        if (sunJumped || sunScale != lastSunScale || blockLightScale != lastBlockLightScale) changedEverywhere = true
        lastSunDirection.set(sunDirection)
        lastSunScale = sunScale
        lastBlockLightScale = blockLightScale
    }

    fun prepare(command: VkCommandBuffer): Int {
        if (needsClear) {
            LuminaFrameProfiler.captureGpu(command, "g-sharc-clear") {
                beforeTransfer(command)
                VK10.vkCmdFillBuffer(command, buffer.handle(), 0L, BYTE_SIZE, 0)
                afterTransfer(command)
            }
            needsClear = false
            changedEverywhere = false
            changed.clear()
            return 0
        }
        if (changedEverywhere) {
            changedEverywhere = false
            changed.clear()
            return MAX_CHANGED + 1
        }
        val count = changed.size
        if (count == 0) return 0
        if (count > MAX_CHANGED) {
            changed.clear()
            return MAX_CHANGED + 1
        }
        var i = 0
        val iterator = changed.iterator()
        while (iterator.hasNext()) {
            val section = iterator.nextLong()
            header.put(i * 3, SectionPos.x(section)).put(i * 3 + 1, SectionPos.y(section)).put(i * 3 + 2, SectionPos.z(section))
            i++
        }
        changed.clear()
        LuminaFrameProfiler.captureGpu(command, "g-sharc-upload") {
            beforeTransfer(command)
            VK10.nvkCmdUpdateBuffer(command, buffer.handle(), 4L, count * 12L, MemoryUtil.memAddress(header))
            afterTransfer(command)
        }
        return count
    }

    private val shaderStages: Int
        get() = VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or
            if (context.rayTracingPipelineEnabled) KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR else 0

    private fun beforeTransfer(command: VkCommandBuffer) = GpuBarriers.memory(
        command, shaderStages, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
        VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
    )

    private fun afterTransfer(command: VkCommandBuffer) = GpuBarriers.memory(
        command, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, shaderStages,
        VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
    )

    override fun close() {
        MemoryUtil.memFree(header)
        buffer.close()
    }

    companion object {
        const val CAPACITY = 1 shl 18
        const val RESOLVE_GROUP_SIZE = 64
        private const val HEADER_WORDS = 64
        private const val CELL_WORDS = 16
        private const val MAX_CHANGED = 15
        private const val HEADER_UPLOAD_WORDS = MAX_CHANGED * 3
        private const val SUN_JUMP_DEGREES = 2.0
        private val SUN_JUMP_COSINE = cos(Math.toRadians(SUN_JUMP_DEGREES)).toFloat()
        const val BYTE_SIZE = (HEADER_WORDS + CAPACITY.toLong() * CELL_WORDS) * 4
    }
}
