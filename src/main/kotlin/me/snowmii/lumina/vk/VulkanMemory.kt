package me.snowmii.lumina.vk

import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK11
import org.lwjgl.vulkan.VkPhysicalDevice
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructurePropertiesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2

object VulkanMemory {
    @JvmStatic
    fun findMemoryType(physicalDevice: VkPhysicalDevice, typeFilter: Int, properties: Int): Int =
        findMemoryType(physicalDevice, typeFilter, properties, false, 0)

    internal fun findMemoryType(
        physicalDevice: VkPhysicalDevice,
        typeFilter: Int,
        properties: Int,
        preferNonLocal: Boolean,
        preferredProperties: Int,
    ): Int = MemoryStack.stackPush().use { stack ->
        val memory = VkPhysicalDeviceMemoryProperties.calloc(stack)
        VK10.vkGetPhysicalDeviceMemoryProperties(physicalDevice, memory)
        selectMemoryType(memory, typeFilter, properties, preferNonLocal, preferredProperties)
    }

    internal fun selectMemoryType(
        memory: VkPhysicalDeviceMemoryProperties,
        typeFilter: Int,
        required: Int,
        preferNonLocal: Boolean,
        preferred: Int,
    ): Int {
        var best = -1
        var bestScore = -1
        for (index in 0 until memory.memoryTypeCount()) {
            if (typeFilter and (1 shl index) == 0) continue
            val type = memory.memoryTypes(index)
            if (type.propertyFlags() and required != required) continue
            val nonLocal = memory.memoryHeaps(type.heapIndex()).flags() and VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT == 0
            val score = (if (preferNonLocal && nonLocal) 2 else 0) +
                (if (type.propertyFlags() and preferred == preferred) 1 else 0)
            if (score > bestScore) {
                best = index
                bestScore = score
            }
        }
        check(best >= 0) { "No suitable Vulkan memory type for properties $required" }
        return best
    }

    @JvmStatic
    fun minAccelerationStructureScratchOffsetAlignment(physicalDevice: VkPhysicalDevice): Int =
        MemoryStack.stackPush().use { stack ->
            val acceleration = VkPhysicalDeviceAccelerationStructurePropertiesKHR.calloc(stack).sType(
                KHRAccelerationStructure.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ACCELERATION_STRUCTURE_PROPERTIES_KHR
            )
            val properties = VkPhysicalDeviceProperties2.calloc(stack)
                .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2)
                .pNext(acceleration.address())
            VK11.vkGetPhysicalDeviceProperties2(physicalDevice, properties)
            maxOf(acceleration.minAccelerationStructureScratchOffsetAlignment(), 64)
        }

    @JvmStatic
    fun alignUp(address: Long, alignment: Long): Long = (address + alignment - 1L) and -alignment

    @JvmStatic
    fun checkVk(result: Int, label: String) {
        if (result == VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY) {
            throw GpuMemoryExhaustedException("$label failed with VkResult $result")
        }
        check(result == VK10.VK_SUCCESS) { "$label failed with VkResult $result" }
    }
}

/** Recoverable GPU memory exhaustion: the caller may shed resident data and retry next frame. */
class GpuMemoryExhaustedException(message: String) : IllegalStateException(message)
