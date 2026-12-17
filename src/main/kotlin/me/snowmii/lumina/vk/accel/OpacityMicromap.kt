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
import org.lwjgl.vulkan.EXTOpacityMicromap
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.KHRSynchronization2
import org.lwjgl.vulkan.VK10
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
import org.lwjgl.vulkan.VkPhysicalDeviceOpacityMicromapPropertiesEXT
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2
import org.lwjgl.vulkan.VK11

internal fun maxOpacityMicromapLevel(device: VkDevice): Int = MemoryStack.stackPush().use { stack ->
    val micromap = VkPhysicalDeviceOpacityMicromapPropertiesEXT.calloc(stack).sType(
        EXTOpacityMicromap.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_OPACITY_MICROMAP_PROPERTIES_EXT,
    )
    val properties = VkPhysicalDeviceProperties2.calloc(stack)
        .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2).pNext(micromap.address())
    VK11.vkGetPhysicalDeviceProperties2(device.physicalDevice, properties)
    micromap.maxOpacity4StateSubdivisionLevel()
}

internal const val MICROMAP_TRIANGLE_BYTES = Int.SIZE_BYTES + 2L * Short.SIZE_BYTES

/** [levelCounts] holds, per subdivision level, how many 4-state micromap triangles have that level. */
private fun micromapUsage(stack: MemoryStack, levelCounts: IntArray): VkMicromapUsageEXT.Buffer? {
    val levels = levelCounts.indices.filter { levelCounts[it] > 0 }
    if (levels.isEmpty()) return null
    return VkMicromapUsageEXT.calloc(levels.size, stack).also { usage ->
        for ((i, level) in levels.withIndex()) {
            usage[i].count(levelCounts[level]).subdivisionLevel(level).format(VK_OPACITY_MICROMAP_FORMAT_4_STATE_EXT)
        }
    }
}

internal fun VkAccelerationStructureGeometryTrianglesDataKHR.attachOpacityMicromap(
    stack: MemoryStack, levelCounts: IntArray, handle: Long, indexAddress: Long,
) {
    val usage = micromapUsage(stack, levelCounts)
    val opacity = VkAccelerationStructureTrianglesOpacityMicromapEXT.calloc(stack)
        .sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_TRIANGLES_OPACITY_MICROMAP_EXT)
        .indexType(VK10.VK_INDEX_TYPE_UINT32).indexStride(Int.SIZE_BYTES.toLong()).micromap(handle)
        .usageCountsCount(usage?.remaining() ?: 0)
        .pUsageCounts(usage)
    opacity.indexBuffer().deviceAddress(indexAddress)
    pNext(opacity.address())
}

private fun fillMicromapBuildInfo(
    stack: MemoryStack, info: VkMicromapBuildInfoEXT, levelCounts: IntArray,
) {
    val usage = micromapUsage(stack, levelCounts)
    info.sType(VK_STRUCTURE_TYPE_MICROMAP_BUILD_INFO_EXT).type(VK_MICROMAP_TYPE_OPACITY_MICROMAP_EXT)
        .mode(VK_BUILD_MICROMAP_MODE_BUILD_EXT).flags(VK_BUILD_MICROMAP_PREFER_FAST_TRACE_BIT_EXT)
        .usageCountsCount(usage?.remaining() ?: 0)
        .pUsageCounts(usage).triangleArrayStride(MICROMAP_TRIANGLE_BYTES)
}

internal class MicromapSizes(val scratchBytes: Long, val storageBytes: Long)

private val emptyMicromapSizes = MicromapSizes(0L, 0L)

internal fun queryMicromapSizing(device: VkDevice, levelCounts: IntArray): MicromapSizes {
    if (levelCounts.sum() == 0) return emptyMicromapSizes
    return MemoryStack.stackPush().use { stack ->
        val info = VkMicromapBuildInfoEXT.calloc(stack)
        fillMicromapBuildInfo(stack, info, levelCounts)
        val sizes = VkMicromapBuildSizesInfoEXT.calloc(stack).sType(VK_STRUCTURE_TYPE_MICROMAP_BUILD_SIZES_INFO_EXT)
        vkGetMicromapBuildSizesEXT(
            device, KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR,
            info, sizes,
        )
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
        private val dataAddress: Long,
        private val triangleAddress: Long,
        private val scratchAddress: Long,
        private val levelCounts: IntArray,
    ) {
        internal fun fill(stack: MemoryStack, info: VkMicromapBuildInfoEXT) {
            fillMicromapBuildInfo(stack, info, levelCounts)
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
        fun create(device: VkDevice, levelCounts: IntArray, sharedQueueFamilies: IntArray? = null): OpacityMicromap {
            if (levelCounts.sum() == 0) return OpacityMicromap(device, 0L, null)
            val sizes = queryMicromapSizing(device, levelCounts)
            val storage = DeviceBuffer.createDeviceLocal(
                device, sizes.storageBytes, VK_BUFFER_USAGE_MICROMAP_STORAGE_BIT_EXT,
                deviceAddress = true, sharedQueueFamilies = sharedQueueFamilies,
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
        val barrier = VkMemoryBarrier2.calloc(1, stack).sType(KHRSynchronization2.VK_STRUCTURE_TYPE_MEMORY_BARRIER_2_KHR)
        val dependency = VkDependencyInfo.calloc(stack).sType(KHRSynchronization2.VK_STRUCTURE_TYPE_DEPENDENCY_INFO_KHR)
            .pMemoryBarriers(barrier)
        barrier.srcStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR)
            .srcAccessMask(KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR)
            .dstStageMask(VK_PIPELINE_STAGE_2_MICROMAP_BUILD_BIT_EXT)
            .dstAccessMask(KHRSynchronization2.VK_ACCESS_2_SHADER_READ_BIT_KHR)
        KHRSynchronization2.vkCmdPipelineBarrier2KHR(this, dependency)

        val infos = VkMicromapBuildInfoEXT.calloc(builds.size, stack)
        for (index in builds.indices) builds[index].fill(stack, infos[index])
        vkCmdBuildMicromapsEXT(this, infos)

        barrier.srcStageMask(VK_PIPELINE_STAGE_2_MICROMAP_BUILD_BIT_EXT)
            .srcAccessMask(VK_ACCESS_2_MICROMAP_WRITE_BIT_EXT)
            .dstStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR)
            .dstAccessMask(
                VK_ACCESS_2_MICROMAP_READ_BIT_EXT or
                    KHRSynchronization2.VK_ACCESS_2_ACCELERATION_STRUCTURE_READ_BIT_KHR or
                    KHRSynchronization2.VK_ACCESS_2_ACCELERATION_STRUCTURE_WRITE_BIT_KHR,
            )
        KHRSynchronization2.vkCmdPipelineBarrier2KHR(this, dependency)
    }
}
