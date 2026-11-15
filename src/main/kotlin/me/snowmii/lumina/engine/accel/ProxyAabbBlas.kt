package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.vk.AccelerationStructure
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.GpuBarriers
import me.snowmii.lumina.vk.VulkanAlignments
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.VulkanMemory
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.KHRAccelerationStructure as AS
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkAccelerationStructureBuildGeometryInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureBuildRangeInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureBuildSizesInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureGeometryKHR
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDeviceOrHostAddressConstKHR
import org.lwjgl.vulkan.VkDeviceOrHostAddressKHR
import org.lwjgl.vulkan.VkMemoryBarrier

internal class ProxyAabbBlas private constructor(
    private val context: VulkanContext,
    private val acceleration: AccelerationStructure,
    private val storage: DeviceBuffer,
    private val input: DeviceBuffer,
    private val scratch: DeviceBuffer,
) : AutoCloseable {
    val address: Long get() = acceleration.deviceAddress()

    override fun close() {
        acceleration.destroy()
        storage.destroy(context.requireVkDevice())
        input.destroy(context.requireVkDevice())
        scratch.destroy(context.requireVkDevice())
    }

    companion object {
        fun record(context: VulkanContext, command: VkCommandBuffer): ProxyAabbBlas {
            val device = context.requireVkDevice()
            val physical = context.requireVkPhysicalDevice()
            val scratchAlignment = VulkanAlignments.query(device, physical).scratch()
            var input: DeviceBuffer? = null
            var storage: DeviceBuffer? = null
            var scratch: DeviceBuffer? = null
            var acceleration: AccelerationStructure? = null
            try {
                input = DeviceBuffer.create(device, physical, 24L,
                    AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR or
                        VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
                    VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, true)
                val mapped = input.mapPersistently(device)
                for (i in 0 until 3) MemoryUtil.memPutFloat(mapped + i * 4L, 0f)
                for (i in 3 until 6) MemoryUtil.memPutFloat(mapped + i * 4L, 16f)
                MemoryStack.stackPush().use { stack ->
                    val geometry = VkAccelerationStructureGeometryKHR.calloc(1, stack)
                    geometry[0].sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_KHR)
                        .geometryType(AS.VK_GEOMETRY_TYPE_AABBS_KHR).flags(0)
                    geometry[0].geometry().aabbs()
                        .sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_AABBS_DATA_KHR)
                        .data(VkDeviceOrHostAddressConstKHR.calloc(stack).deviceAddress(input.deviceAddress(device)))
                        .stride(24L)
                    val info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack)
                    info[0].sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
                        .type(AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
                        .flags(AS.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
                        .mode(AS.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
                        .geometryCount(1).pGeometries(geometry)
                    val sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack)
                        .sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_SIZES_INFO_KHR)
                    AS.vkGetAccelerationStructureBuildSizesKHR(device, AS.VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR,
                        info[0], stack.ints(1), sizes)
                    storage = DeviceBuffer.createDeviceLocal(device, physical, sizes.accelerationStructureSize(),
                        AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, true)
                    acceleration = AccelerationStructure.createOnRange(device, storage, 0L,
                        sizes.accelerationStructureSize(), AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
                    scratch = DeviceBuffer.createDeviceLocal(device, physical, sizes.buildScratchSize() + scratchAlignment,
                        VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true)
                    val scratchAddress = VulkanMemory.alignUp(scratch.deviceAddress(device), scratchAlignment)
                    info[0].dstAccelerationStructure(acceleration.handle())
                        .scratchData(VkDeviceOrHostAddressKHR.calloc(stack).deviceAddress(scratchAddress))
                    val hostBarrier = VkMemoryBarrier.calloc(1, stack)
                    hostBarrier[0].sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER)
                        .srcAccessMask(VK10.VK_ACCESS_HOST_WRITE_BIT)
                        .dstAccessMask(AS.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR)
                    VK10.vkCmdPipelineBarrier(command, VK10.VK_PIPELINE_STAGE_HOST_BIT,
                        AS.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, 0, hostBarrier, null, null)
                    val range = VkAccelerationStructureBuildRangeInfoKHR.calloc(1, stack)
                    range[0].primitiveCount(1).primitiveOffset(0).firstVertex(0).transformOffset(0)
                    AS.vkCmdBuildAccelerationStructuresKHR(command, info, stack.pointers(range.address()))
                    GpuBarriers.afterAccelerationStructureBuild(command)
                }
                return ProxyAabbBlas(context, requireNotNull(acceleration), requireNotNull(storage),
                    input, requireNotNull(scratch))
            } catch (failure: Throwable) {
                acceleration?.destroy()
                storage?.destroy(device)
                input?.destroy(device)
                scratch?.destroy(device)
                throw failure
            }
        }
    }
}
