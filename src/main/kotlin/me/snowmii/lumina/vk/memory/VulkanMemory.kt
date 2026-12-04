package me.snowmii.lumina.vk.memory

import org.lwjgl.system.MemoryStack
import org.lwjgl.util.vma.Vma
import org.lwjgl.util.vma.VmaAllocatorCreateInfo
import org.lwjgl.util.vma.VmaVulkanFunctions
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK11
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkPhysicalDevice
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructurePropertiesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2
import java.util.concurrent.ConcurrentHashMap

object VulkanMemory {
    private val allocators = ConcurrentHashMap<Long, Long>()

    /** Flags added to Minecraft's VMA allocator for ray-tracing buffer addresses and VK_EXT_memory_budget tracking. */
    @JvmStatic
    fun requiredAllocatorFlags(device: VkDevice): Int =
        Vma.VMA_ALLOCATOR_CREATE_BUFFER_DEVICE_ADDRESS_BIT or
            if (device.capabilities.VK_EXT_memory_budget) Vma.VMA_ALLOCATOR_CREATE_EXT_MEMORY_BUDGET_BIT else 0

    @JvmStatic
    fun registerAllocator(device: VkDevice, vma: Long) {
        allocators[device.address()] = vma
    }

    fun allocatorOf(device: VkDevice): Long =
        checkNotNull(allocators[device.address()]) { "No VMA allocator registered for this VkDevice" }

    /** Creates and registers a Vulkan 1.2 VMA allocator for standalone tests without Minecraft's VulkanDevice. */
    fun createAllocator(device: VkDevice): Long = MemoryStack.stackPush().use { stack ->
        val instance = device.physicalDevice.instance
        val info = VmaAllocatorCreateInfo.calloc(stack)
            .flags(requiredAllocatorFlags(device))
            .instance(instance)
            .vulkanApiVersion(VK12.VK_API_VERSION_1_2)
            .device(device)
            .physicalDevice(device.physicalDevice)
            .pVulkanFunctions(VmaVulkanFunctions.calloc(stack).set(instance, device))
        val pointer = stack.mallocPointer(1)
        checkVk(Vma.vmaCreateAllocator(info, pointer), "vmaCreateAllocator")
        pointer[0].also { registerAllocator(device, it) }
    }

    fun destroyAllocator(device: VkDevice) {
        allocators.remove(device.address())?.let(Vma::vmaDestroyAllocator)
    }

    @JvmStatic
    fun scratchAlignment(physicalDevice: VkPhysicalDevice): Long = MemoryStack.stackPush().use { stack ->
        val acceleration = VkPhysicalDeviceAccelerationStructurePropertiesKHR.calloc(stack).sType(
            KHRAccelerationStructure.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ACCELERATION_STRUCTURE_PROPERTIES_KHR,
        )
        val properties = VkPhysicalDeviceProperties2.calloc(stack)
            .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2)
            .pNext(acceleration.address())
        VK11.vkGetPhysicalDeviceProperties2(physicalDevice, properties)
        maxOf(acceleration.minAccelerationStructureScratchOffsetAlignment().toLong(), 1L)
    }

    @JvmStatic
    fun alignUp(value: Long, alignment: Long): Long = (value + alignment - 1L) and -alignment

    @JvmStatic
    fun nextPowerOfTwo(value: Long): Long = if (value <= 1L) 1L else java.lang.Long.highestOneBit(value - 1L) shl 1

    @JvmStatic
    fun checkVk(result: Int, label: String) {
        if (result == VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY) {
            throw GpuMemoryExhaustedException("$label failed with VkResult $result")
        }
        check(result == VK10.VK_SUCCESS) { "$label failed with VkResult $result" }
    }
}

class GpuMemoryExhaustedException(message: String) : IllegalStateException(message)
