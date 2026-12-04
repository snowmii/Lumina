package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.vk.accel.BoxBlas
import me.snowmii.lumina.vk.accel.AccelerationStructure
import me.snowmii.lumina.vk.commands.barrierAfterAccelerationStructureBuild
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.device.VulkanContext
import me.snowmii.lumina.vk.memory.VulkanMemory
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.KHRAccelerationStructure as AS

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
        fun record(context: VulkanContext, command: VkCommandBuffer): ProxyAabbBlas {
            val device = context.requireVkDevice()
            val scratchAlignment = VulkanMemory.scratchAlignment(context.requireVkPhysicalDevice())
            var input: DeviceBuffer? = null
            var storage: DeviceBuffer? = null
            var scratch: DeviceBuffer? = null
            var acceleration: AccelerationStructure? = null
            try {
                input = DeviceBuffer.createHostVisible(
                    device, 24L, AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR,
                    deviceAddress = true,
                )
                val mapped = input.mappedAddress()
                for (i in 0 until 3) MemoryUtil.memPutFloat(mapped + i * 4L, 0f)
                for (i in 3 until 6) MemoryUtil.memPutFloat(mapped + i * 4L, 16f)
                val box = BoxBlas(
                    input.deviceAddress(device), 24L, AS.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR,
                )
                val sizes = box.sizes(device)
                storage = DeviceBuffer.createDeviceLocal(
                    device, sizes.structure, AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, true,
                )
                acceleration = AccelerationStructure.create(
                    device, storage, AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR, sizes.structure,
                )
                scratch = DeviceBuffer.createDeviceLocal(
                    device, sizes.buildScratch + scratchAlignment, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true,
                )
                command.memoryBarrier(
                    VK10.VK_PIPELINE_STAGE_HOST_BIT,
                    AS.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                    VK10.VK_ACCESS_HOST_WRITE_BIT, AS.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR,
                )
                val scratchAddress = VulkanMemory.alignUp(scratch.deviceAddress(device), scratchAlignment)
                box.build(command, acceleration.handle(), scratchAddress)
                command.barrierAfterAccelerationStructureBuild()
                return ProxyAabbBlas(requireNotNull(acceleration), requireNotNull(storage), input, requireNotNull(scratch))
            } catch (failure: Throwable) {
                acceleration?.close()
                storage?.close()
                input?.close()
                scratch?.close()
                throw failure
            }
        }
    }
}
