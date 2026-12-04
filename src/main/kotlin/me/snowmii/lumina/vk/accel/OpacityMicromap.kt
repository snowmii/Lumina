package me.snowmii.lumina.vk.accel

import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.VulkanMemory
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_ACCESS_2_MICROMAP_READ_BIT_EXT
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_ACCESS_2_MICROMAP_WRITE_BIT_EXT
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_BUFFER_USAGE_MICROMAP_STORAGE_BIT_EXT
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_BUILD_MICROMAP_MODE_BUILD_EXT
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_BUILD_MICROMAP_PREFER_FAST_TRACE_BIT_EXT
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_MICROMAP_TYPE_OPACITY_MICROMAP_EXT
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_OPACITY_MICROMAP_FORMAT_4_STATE_EXT
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_PIPELINE_STAGE_2_MICROMAP_BUILD_BIT_EXT
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_TRIANGLES_OPACITY_MICROMAP_EXT
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_STRUCTURE_TYPE_MICROMAP_BUILD_INFO_EXT
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_STRUCTURE_TYPE_MICROMAP_BUILD_SIZES_INFO_EXT
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_STRUCTURE_TYPE_MICROMAP_CREATE_INFO_EXT
import org.lwjgl.vulkan.EXTOpacityMicromap.vkCmdBuildMicromapsEXT
import org.lwjgl.vulkan.EXTOpacityMicromap.vkCreateMicromapEXT
import org.lwjgl.vulkan.EXTOpacityMicromap.vkDestroyMicromapEXT
import org.lwjgl.vulkan.EXTOpacityMicromap.vkGetMicromapBuildSizesEXT
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.KHRSynchronization2
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK13
import org.lwjgl.vulkan.VkAccelerationStructureGeometryTrianglesDataKHR
import org.lwjgl.vulkan.VkAccelerationStructureTrianglesOpacityMicromapEXT
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDependencyInfo
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkMemoryBarrier2
import org.lwjgl.vulkan.VkMicromapBuildInfoEXT
import org.lwjgl.vulkan.VkMicromapBuildSizesInfoEXT
import org.lwjgl.vulkan.VkMicromapCreateInfoEXT
import org.lwjgl.vulkan.VkMicromapUsageEXT

internal const val MICROMAP_TRIANGLE_BYTES = Int.SIZE_BYTES + 2L * Short.SIZE_BYTES

private fun micromapUsage(stack: MemoryStack, count: Int, subdivisionLevel: Int): VkMicromapUsageEXT.Buffer? =
    if (count == 0) null else VkMicromapUsageEXT.calloc(1, stack).also {
        it[0].count(count).subdivisionLevel(subdivisionLevel).format(VK_OPACITY_MICROMAP_FORMAT_4_STATE_EXT)
    }

internal fun VkAccelerationStructureGeometryTrianglesDataKHR.attachOpacityMicromap(
    stack: MemoryStack, count: Int, subdivisionLevel: Int, handle: Long, indexAddress: Long,
) {
    val opacity = VkAccelerationStructureTrianglesOpacityMicromapEXT.calloc(stack)
        .sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_TRIANGLES_OPACITY_MICROMAP_EXT)
        .indexType(VK10.VK_INDEX_TYPE_UINT32).indexStride(Int.SIZE_BYTES.toLong()).micromap(handle)
        .usageCountsCount(if (count == 0) 0 else 1)
        .pUsageCounts(micromapUsage(stack, count, subdivisionLevel))
    opacity.indexBuffer().deviceAddress(indexAddress)
    pNext(opacity.address())
}

private fun fillMicromapBuildInfo(
    stack: MemoryStack, info: VkMicromapBuildInfoEXT, count: Int, subdivisionLevel: Int,
) {
    info.sType(VK_STRUCTURE_TYPE_MICROMAP_BUILD_INFO_EXT).type(VK_MICROMAP_TYPE_OPACITY_MICROMAP_EXT)
        .mode(VK_BUILD_MICROMAP_MODE_BUILD_EXT).flags(VK_BUILD_MICROMAP_PREFER_FAST_TRACE_BIT_EXT)
        .usageCountsCount(if (count == 0) 0 else 1)
        .pUsageCounts(micromapUsage(stack, count, subdivisionLevel)).triangleArrayStride(MICROMAP_TRIANGLE_BYTES)
}

internal class MicromapSizes(val scratchBytes: Long, val storageBytes: Long)

private val emptyMicromapSizes = MicromapSizes(0L, 0L)

internal fun queryMicromapSizing(device: VkDevice, count: Int, subdivisionLevel: Int): MicromapSizes {
    if (count == 0) return emptyMicromapSizes
    return MemoryStack.stackPush().use { stack ->
        val info = VkMicromapBuildInfoEXT.calloc(stack)
        fillMicromapBuildInfo(stack, info, count, subdivisionLevel)
        val sizes = VkMicromapBuildSizesInfoEXT.calloc(stack).sType(VK_STRUCTURE_TYPE_MICROMAP_BUILD_SIZES_INFO_EXT)
        vkGetMicromapBuildSizesEXT(device, KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR,
            info, sizes)
        MicromapSizes(sizes.buildScratchSize(), sizes.micromapSize())
    }
}

internal class OpacityMicromap private constructor(
    private val device: VkDevice,
    val handle: Long,
    private val storage: DeviceBuffer?,
) : AutoCloseable {
    private var closed = false

    class Build(
        val handle: Long,
        val indicesAddress: Long,
        private val dataAddress: Long,
        private val triangleAddress: Long,
        private val scratchAddress: Long,
        private val count: Int,
        private val subdivisionLevel: Int,
    ) {
        internal fun fill(stack: MemoryStack, info: VkMicromapBuildInfoEXT) {
            fillMicromapBuildInfo(stack, info, count, subdivisionLevel)
            info.dstMicromap(handle)
            info.data().deviceAddress(dataAddress)
            info.triangleArray().deviceAddress(triangleAddress)
            info.scratchData().deviceAddress(scratchAddress)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        if (handle != 0L) vkDestroyMicromapEXT(device, handle, null)
        storage?.close()
    }

    companion object {
        fun create(device: VkDevice, count: Int, subdivisionLevel: Int): OpacityMicromap {
            if (count == 0) return OpacityMicromap(device, 0L, null)
            val sizes = queryMicromapSizing(device, count, subdivisionLevel)
            val storage = DeviceBuffer.createDeviceLocal(
                device, sizes.storageBytes, VK_BUFFER_USAGE_MICROMAP_STORAGE_BIT_EXT, deviceAddress = true,
            )
            try {
                return MemoryStack.stackPush().use { stack ->
                    val info = VkMicromapCreateInfoEXT.calloc(stack).sType(VK_STRUCTURE_TYPE_MICROMAP_CREATE_INFO_EXT)
                        .buffer(storage.handle()).offset(0L).size(sizes.storageBytes)
                        .type(VK_MICROMAP_TYPE_OPACITY_MICROMAP_EXT)
                    val handle = stack.mallocLong(1)
                    VulkanMemory.checkVk(vkCreateMicromapEXT(device, info, null, handle), "vkCreateMicromapEXT")
                    OpacityMicromap(device, handle[0], storage)
                }
            } catch (failure: Throwable) {
                storage.close()
                throw failure
            }
        }
    }
}

internal fun VkCommandBuffer.buildOpacityMicromaps(builds: List<OpacityMicromap.Build>) {
    if (builds.isEmpty()) return
    MemoryStack.stackPush().use { stack ->
        val barrier = VkMemoryBarrier2.calloc(1, stack).sType(VK13.VK_STRUCTURE_TYPE_MEMORY_BARRIER_2)
        val dependency = VkDependencyInfo.calloc(stack).sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
            .pMemoryBarriers(barrier)
        barrier.srcStageMask(VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT)
            .srcAccessMask(VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT)
            .dstStageMask(VK_PIPELINE_STAGE_2_MICROMAP_BUILD_BIT_EXT)
            .dstAccessMask(VK13.VK_ACCESS_2_SHADER_READ_BIT)
        micromapBarrier(dependency)

        val infos = VkMicromapBuildInfoEXT.calloc(builds.size, stack)
        for (index in builds.indices) builds[index].fill(stack, infos[index])
        vkCmdBuildMicromapsEXT(this, infos)

        barrier.srcStageMask(VK_PIPELINE_STAGE_2_MICROMAP_BUILD_BIT_EXT)
            .srcAccessMask(VK_ACCESS_2_MICROMAP_WRITE_BIT_EXT)
            .dstStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR)
            .dstAccessMask(VK_ACCESS_2_MICROMAP_READ_BIT_EXT or
                KHRSynchronization2.VK_ACCESS_2_ACCELERATION_STRUCTURE_READ_BIT_KHR or
                KHRSynchronization2.VK_ACCESS_2_ACCELERATION_STRUCTURE_WRITE_BIT_KHR)
        micromapBarrier(dependency)
    }
}

private fun VkCommandBuffer.micromapBarrier(dependency: VkDependencyInfo) {
    if (device.capabilities.Vulkan13) VK13.vkCmdPipelineBarrier2(this, dependency)
    else KHRSynchronization2.vkCmdPipelineBarrier2KHR(this, dependency)
}
