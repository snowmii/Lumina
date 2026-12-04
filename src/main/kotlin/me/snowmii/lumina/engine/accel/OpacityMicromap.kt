package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.vk.TriangleExtension
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.VulkanMemory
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
import org.lwjgl.vulkan.VkAccelerationStructureTrianglesOpacityMicromapEXT
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDependencyInfo
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkMemoryBarrier2
import org.lwjgl.vulkan.VkMicromapBuildInfoEXT
import org.lwjgl.vulkan.VkMicromapBuildSizesInfoEXT
import org.lwjgl.vulkan.VkMicromapCreateInfoEXT
import org.lwjgl.vulkan.VkMicromapUsageEXT
import java.nio.ByteBuffer

internal fun micromapUsage(stack: MemoryStack, count: Int): VkMicromapUsageEXT.Buffer? =
    if (count == 0) null else VkMicromapUsageEXT.calloc(1, stack).also {
        it[0].count(count).subdivisionLevel(OpacityMicromapData.LEVEL).format(VK_OPACITY_MICROMAP_FORMAT_4_STATE_EXT)
    }

internal fun attachOpacityMicromap(
    stack: MemoryStack,
    triangles: org.lwjgl.vulkan.VkAccelerationStructureGeometryTrianglesDataKHR,
    data: OpacityMicromapData,
    geometry: Int,
    handle: Long,
    indexAddress: Long,
) {
    if (!data.geometryEnabled.getOrElse(geometry) { false }) return
    val opacity = VkAccelerationStructureTrianglesOpacityMicromapEXT.calloc(stack)
        .sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_TRIANGLES_OPACITY_MICROMAP_EXT)
        .indexType(VK10.VK_INDEX_TYPE_UINT32).indexStride(Int.SIZE_BYTES.toLong()).micromap(handle)
        .usageCountsCount(if (data.geometryUsage[geometry] == 0) 0 else 1)
        .pUsageCounts(micromapUsage(stack, data.geometryUsage[geometry]))
    opacity.indexBuffer().deviceAddress(indexAddress)
    triangles.pNext(opacity.address())
}

internal fun opacityExtension(data: OpacityMicromapData, handle: Long, indicesAddress: Long) =
    TriangleExtension { stack, triangles, geometry, firstTriangle ->
        attachOpacityMicromap(
            stack, triangles, data, geometry, handle, indicesAddress + firstTriangle * Int.SIZE_BYTES.toLong(),
        )
    }

private fun fillMicromapBuildInfo(stack: MemoryStack, info: VkMicromapBuildInfoEXT, count: Int) {
    info.sType(VK_STRUCTURE_TYPE_MICROMAP_BUILD_INFO_EXT).type(VK_MICROMAP_TYPE_OPACITY_MICROMAP_EXT)
        .mode(VK_BUILD_MICROMAP_MODE_BUILD_EXT).flags(VK_BUILD_MICROMAP_PREFER_FAST_TRACE_BIT_EXT)
        .usageCountsCount(if (count == 0) 0 else 1)
        .pUsageCounts(micromapUsage(stack, count)).triangleArrayStride(OpacityMicromapData.DESCRIPTOR_BYTES)
}

internal fun queryMicromapSizing(device: VkDevice, data: OpacityMicromapData): BlasSizing {
    if (data.triangles.isEmpty()) return BlasSizing.EMPTY
    return MemoryStack.stackPush().use { stack ->
        val info = VkMicromapBuildInfoEXT.calloc(stack)
        fillMicromapBuildInfo(stack, info, data.triangles.size)
        val sizes = VkMicromapBuildSizesInfoEXT.calloc(stack).sType(VK_STRUCTURE_TYPE_MICROMAP_BUILD_SIZES_INFO_EXT)
        vkGetMicromapBuildSizesEXT(device, KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR,
            info, sizes)
        BlasSizing(sizes.buildScratchSize(), sizes.micromapSize())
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
        val data: OpacityMicromapData,
        val indicesAddress: Long,
        val scratchAddress: Long,
    ) {
        fun fill(stack: MemoryStack, info: VkMicromapBuildInfoEXT) {
            fillMicromapBuildInfo(stack, info, data.triangles.size)
            info.dstMicromap(handle)
            info.data().deviceAddress(indicesAddress + data.dataOffset)
            info.triangleArray().deviceAddress(indicesAddress + data.triangleOffset)
            info.scratchData().deviceAddress(scratchAddress)
        }
    }

    fun stage(
        data: OpacityMicromapData,
        scratchAddress: Long,
        upload: (Long, (ByteBuffer) -> Unit) -> Long,
    ): Build {
        check(handle != VK10.VK_NULL_HANDLE && data.indices.isNotEmpty())
        val address = upload(data.uploadBytes) { host ->
            host.asIntBuffer().put(data.indices)
            host.position(data.triangleOffset.toInt())
            for (i in data.triangles.indices) {
                host.putInt(i * OpacityMicromapData.BYTES_PER_TRIANGLE)
                    .putShort(OpacityMicromapData.LEVEL.toShort())
                    .putShort(VK_OPACITY_MICROMAP_FORMAT_4_STATE_EXT.toShort())
            }
            host.position(data.dataOffset.toInt())
            for (triangle in data.triangles) host.put(triangle)
            host.position(data.uploadBytes.toInt())
        }
        return Build(handle, data, address, scratchAddress)
    }

    override fun close() {
        if (closed) return
        closed = true
        if (handle != 0L) vkDestroyMicromapEXT(device, handle, null)
        storage?.close()
    }

    companion object {
        fun recordBatch(cmd: VkCommandBuffer, builds: List<Build>) {
            if (builds.isEmpty()) return
            MemoryStack.stackPush().use { stack ->
                val barrier = VkMemoryBarrier2.calloc(1, stack).sType(VK13.VK_STRUCTURE_TYPE_MEMORY_BARRIER_2)
                val dependency = VkDependencyInfo.calloc(stack).sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                    .pMemoryBarriers(barrier)
                barrier.srcStageMask(VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT)
                    .srcAccessMask(VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT)
                    .dstStageMask(VK_PIPELINE_STAGE_2_MICROMAP_BUILD_BIT_EXT)
                    .dstAccessMask(VK13.VK_ACCESS_2_SHADER_READ_BIT)
                pipelineBarrier(cmd, dependency)

                val infos = VkMicromapBuildInfoEXT.calloc(builds.size, stack)
                for (index in builds.indices) builds[index].fill(stack, infos[index])
                vkCmdBuildMicromapsEXT(cmd, infos)

                barrier.srcStageMask(VK_PIPELINE_STAGE_2_MICROMAP_BUILD_BIT_EXT)
                    .srcAccessMask(VK_ACCESS_2_MICROMAP_WRITE_BIT_EXT)
                    .dstStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR)
                    .dstAccessMask(VK_ACCESS_2_MICROMAP_READ_BIT_EXT or
                        KHRSynchronization2.VK_ACCESS_2_ACCELERATION_STRUCTURE_READ_BIT_KHR or
                        KHRSynchronization2.VK_ACCESS_2_ACCELERATION_STRUCTURE_WRITE_BIT_KHR)
                pipelineBarrier(cmd, dependency)
            }
        }

        private fun pipelineBarrier(cmd: VkCommandBuffer, dependency: VkDependencyInfo) {
            if (cmd.device.capabilities.Vulkan13) VK13.vkCmdPipelineBarrier2(cmd, dependency)
            else KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dependency)
        }

        fun create(device: VkDevice, data: OpacityMicromapData): OpacityMicromap {
            if (data.triangles.isEmpty()) return OpacityMicromap(device, 0L, null)
            val sizes = queryMicromapSizing(device, data)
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

private val OpacityMicromapData.triangleOffset: Long
    get() = VulkanMemory.alignUp(indices.size * Int.SIZE_BYTES.toLong(), OpacityMicromapData.ALIGNMENT)

private val OpacityMicromapData.dataOffset: Long
    get() = triangleOffset + VulkanMemory.alignUp(
        triangles.size * OpacityMicromapData.DESCRIPTOR_BYTES, OpacityMicromapData.ALIGNMENT,
    )
