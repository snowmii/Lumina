package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.vk.VulkanMemory
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_OPACITY_MICROMAP_FORMAT_4_STATE_EXT
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_TRIANGLES_OPACITY_MICROMAP_EXT
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_STRUCTURE_TYPE_MICROMAP_BUILD_INFO_EXT
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_STRUCTURE_TYPE_MICROMAP_BUILD_SIZES_INFO_EXT
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_STRUCTURE_TYPE_MICROMAP_CREATE_INFO_EXT
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_MICROMAP_TYPE_OPACITY_MICROMAP_EXT
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_BUILD_MICROMAP_MODE_BUILD_EXT
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_BUILD_MICROMAP_PREFER_FAST_TRACE_BIT_EXT
import org.lwjgl.vulkan.EXTOpacityMicromap.vkGetMicromapBuildSizesEXT
import org.lwjgl.vulkan.EXTOpacityMicromap.vkCmdBuildMicromapsEXT
import org.lwjgl.vulkan.EXTOpacityMicromap.vkCreateMicromapEXT
import org.lwjgl.vulkan.EXTOpacityMicromap.vkDestroyMicromapEXT
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkAccelerationStructureTrianglesOpacityMicromapEXT
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkMemoryBarrier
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

private fun micromapBuildInfo(stack: MemoryStack, count: Int): VkMicromapBuildInfoEXT.Buffer =
    VkMicromapBuildInfoEXT.calloc(1, stack).also {
        it[0].sType(VK_STRUCTURE_TYPE_MICROMAP_BUILD_INFO_EXT).type(VK_MICROMAP_TYPE_OPACITY_MICROMAP_EXT)
            .mode(VK_BUILD_MICROMAP_MODE_BUILD_EXT).flags(VK_BUILD_MICROMAP_PREFER_FAST_TRACE_BIT_EXT)
            .usageCountsCount(if (count == 0) 0 else 1)
            .pUsageCounts(micromapUsage(stack, count)).triangleArrayStride(OpacityMicromapData.DESCRIPTOR_BYTES)
    }

internal fun queryMicromapSizing(device: VkDevice, data: OpacityMicromapData): BlasSizing {
    if (data.triangles.isEmpty()) return BlasSizing.EMPTY
    return MemoryStack.stackPush().use { stack ->
        val info = micromapBuildInfo(stack, data.triangles.size)
        val sizes = VkMicromapBuildSizesInfoEXT.calloc(stack).sType(VK_STRUCTURE_TYPE_MICROMAP_BUILD_SIZES_INFO_EXT)
        vkGetMicromapBuildSizesEXT(device, KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR,
            info[0], sizes)
        BlasSizing(sizes.buildScratchSize(), sizes.micromapSize())
    }
}

/** Owned with its BLAS, including on drivers that retain micromap references after building. */
internal class OpacityMicromap private constructor(
    private val device: VkDevice,
    val handle: Long,
    private val storage: GpuBufferArena.Slice?,
) : AutoCloseable {
    private var closed = false

    /** Upload indices + descriptors + states once. Inputs retire with the build submission. */
    fun record(
        cmd: VkCommandBuffer,
        data: OpacityMicromapData,
        scratchAddress: Long,
        upload: (Long, (ByteBuffer) -> Unit) -> GpuBufferArena.Slice,
    ): Long {
        if (data.indices.isEmpty()) return 0L
        val triangleOffset = budgetAligned(data.indices.size * Int.SIZE_BYTES.toLong(), OpacityMicromapData.ALIGNMENT)
        val dataOffset = triangleOffset + budgetAligned(
            data.triangles.size * OpacityMicromapData.DESCRIPTOR_BYTES, OpacityMicromapData.ALIGNMENT)
        val input = upload(data.uploadBytes) { host ->
            host.asIntBuffer().put(data.indices)
            host.position(triangleOffset.toInt())
            for (i in data.triangles.indices) {
                host.putInt(i * OpacityMicromapData.BYTES_PER_TRIANGLE)
                    .putShort(OpacityMicromapData.LEVEL.toShort())
                    .putShort(VK_OPACITY_MICROMAP_FORMAT_4_STATE_EXT.toShort())
            }
            host.position(dataOffset.toInt())
            for (triangle in data.triangles) host.put(triangle)
            host.position(data.uploadBytes.toInt())
        }
        val address = input.deviceAddress(device)
        if (handle == 0L) return address
        MemoryStack.stackPush().use { stack ->
            // Micromap build is an extension stage, absent from the shared AS transfer helper.
            barrier(cmd, stack, VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT)
            val info = micromapBuildInfo(stack, data.triangles.size)
            info[0].dstMicromap(handle)
            info[0].data().deviceAddress(address + dataOffset)
            info[0].triangleArray().deviceAddress(address + triangleOffset)
            info[0].scratchData().deviceAddress(scratchAddress)
            vkCmdBuildMicromapsEXT(cmd, info)
            // Orders micromap writes and scratch reuse before the dependent BLAS build.
            barrier(cmd, stack, VK10.VK_ACCESS_MEMORY_WRITE_BIT,
                VK10.VK_ACCESS_MEMORY_READ_BIT or VK10.VK_ACCESS_MEMORY_WRITE_BIT)
        }
        return address
    }

    override fun close() {
        if (closed) return
        closed = true
        if (handle != 0L) vkDestroyMicromapEXT(device, handle, null)
        storage?.close()
    }

    companion object {
        fun create(
            device: VkDevice,
            data: OpacityMicromapData,
            allocate: (Long, Long) -> GpuBufferArena.Slice,
        ): OpacityMicromap {
            if (data.triangles.isEmpty()) return OpacityMicromap(device, 0L, null)
            val sizes = queryMicromapSizing(device, data)
            val storage = allocate(sizes.storageBytes, OpacityMicromapData.ALIGNMENT)
            try {
                return MemoryStack.stackPush().use { stack ->
                    val info = VkMicromapCreateInfoEXT.calloc(stack).sType(VK_STRUCTURE_TYPE_MICROMAP_CREATE_INFO_EXT)
                        .buffer(storage.handle()).offset(storage.offset).size(sizes.storageBytes)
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

        private fun barrier(cmd: VkCommandBuffer, stack: MemoryStack, source: Int, destination: Int) {
            val memory = VkMemoryBarrier.calloc(1, stack)
            memory[0].sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER).srcAccessMask(source).dstAccessMask(destination)
            VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, memory, null, null)
        }
    }
}
