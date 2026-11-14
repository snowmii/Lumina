package me.snowmii.lumina.engine.accel

import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.EXTMemoryBudget
import org.lwjgl.vulkan.KHRGetPhysicalDeviceProperties2
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK11
import org.lwjgl.vulkan.VkExtensionProperties
import org.lwjgl.vulkan.VkPhysicalDevice
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryBudgetPropertiesEXT
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties2
import java.nio.ByteBuffer

internal class DeviceLocalMemoryBudget private constructor(private val physical: VkPhysicalDevice) {
    data class Heap(val index: Int, val deviceLocal: Boolean, val usage: Long, val budget: Long)

    fun heaps(): List<Heap> = query { memory, budget ->
        List(memory.memoryHeapCount()) { i ->
            val deviceLocal = memory.memoryHeaps(i).flags() and VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT != 0
            Heap(i, deviceLocal, budget.heapUsage(i), budget.heapBudget(i))
        }
    }

    fun sample(): Long? = query { memory, budget ->
        var heap = -1
        var largest = 0L
        for (i in 0 until memory.memoryHeapCount()) {
            val candidate = memory.memoryHeaps(i)
            if (candidate.flags() and VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT != 0 && candidate.size() > largest) {
                heap = i
                largest = candidate.size()
            }
        }
        if (heap < 0 || budget.heapBudget(heap) == 0L) null
        else terrainGrowthBytes(budget.heapBudget(heap), budget.heapUsage(heap))
    }

    private inline fun <T> query(
        read: (VkPhysicalDeviceMemoryProperties, VkPhysicalDeviceMemoryBudgetPropertiesEXT) -> T,
    ): T = MemoryStack.stackPush().use { stack ->
        val budget = VkPhysicalDeviceMemoryBudgetPropertiesEXT.calloc(stack)
            .sType(EXTMemoryBudget.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MEMORY_BUDGET_PROPERTIES_EXT)
        val props = VkPhysicalDeviceMemoryProperties2.calloc(stack)
            .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MEMORY_PROPERTIES_2).pNext(budget.address())
        val capabilities = physical.capabilities
        if (capabilities.vkGetPhysicalDeviceMemoryProperties2 != 0L) {
            VK11.vkGetPhysicalDeviceMemoryProperties2(physical, props)
        } else {
            KHRGetPhysicalDeviceProperties2.vkGetPhysicalDeviceMemoryProperties2KHR(physical, props)
        }
        read(props.memoryProperties(), budget)
    }

    companion object {
        fun create(physical: VkPhysicalDevice): DeviceLocalMemoryBudget? {
            val capabilities = physical.capabilities
            if (capabilities.vkGetPhysicalDeviceMemoryProperties2 == 0L &&
                capabilities.vkGetPhysicalDeviceMemoryProperties2KHR == 0L) return null
            return MemoryStack.stackPush().use { stack ->
                val count = stack.mallocInt(1)
                if (VK10.vkEnumerateDeviceExtensionProperties(physical, null as ByteBuffer?, count, null) != VK10.VK_SUCCESS) {
                    return@use null
                }
                VkExtensionProperties.calloc(count[0]).use extensions@{ extensions ->
                    if (VK10.vkEnumerateDeviceExtensionProperties(physical, null as ByteBuffer?, count, extensions) != VK10.VK_SUCCESS) {
                        return@extensions null
                    }
                    for (i in 0 until count[0]) {
                        if (extensions[i].extensionNameString() == EXTMemoryBudget.VK_EXT_MEMORY_BUDGET_EXTENSION_NAME) {
                            return@extensions DeviceLocalMemoryBudget(physical)
                        }
                    }
                    null
                }
            }
        }
    }
}

internal fun terrainGrowthBytes(budget: Long, usage: Long): Long =
    (budget - usage - minOf(budget / 8, 1536L shl 20)).coerceAtLeast(0L)
