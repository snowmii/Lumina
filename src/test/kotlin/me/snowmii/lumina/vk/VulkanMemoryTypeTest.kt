package me.snowmii.lumina.vk

import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil.memPutInt
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkMemoryHeap
import org.lwjgl.vulkan.VkMemoryType
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class VulkanMemoryTypeTest {
    @Test
    fun hostTransfersPreferNonLocalAndRespectBufferCompatibility() {
        val visible = VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT
        val coherent = visible or VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT
        val cached = VK10.VK_MEMORY_PROPERTY_HOST_CACHED_BIT
        val local = VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT
        MemoryStack.stackPush().use { stack ->
            val memory = VkPhysicalDeviceMemoryProperties.calloc(stack)
            memPutInt(memory.address() + VkPhysicalDeviceMemoryProperties.MEMORYHEAPCOUNT, 2)
            memPutInt(memory.address() + VkPhysicalDeviceMemoryProperties.MEMORYTYPECOUNT, 5)
            memPutInt(memory.memoryHeaps(0).address() + VkMemoryHeap.FLAGS, VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT)
            fun memoryType(index: Int, heap: Int, flags: Int) {
                val address = memory.memoryTypes(index).address()
                memPutInt(address + VkMemoryType.HEAPINDEX, heap)
                memPutInt(address + VkMemoryType.PROPERTYFLAGS, flags)
            }
            memoryType(0, 0, coherent or local or cached)
            memoryType(1, 1, visible or cached)
            memoryType(2, 1, coherent)
            memoryType(3, 1, coherent or cached)
            memoryType(4, 0, local)

            assertEquals(2, VulkanMemory.selectMemoryType(memory, 0b11111, coherent, true, 0))
            assertEquals(3, VulkanMemory.selectMemoryType(memory, 0b11111, coherent, true, cached))
            assertEquals(2, VulkanMemory.selectMemoryType(memory, 0b10111, coherent, true, cached))
            assertEquals(0, VulkanMemory.selectMemoryType(memory, 0b10011, coherent, true, cached))
            assertEquals(0, VulkanMemory.selectMemoryType(memory, 0b11111, coherent, false, 0))
            assertFailsWith<IllegalStateException> {
                VulkanMemory.selectMemoryType(memory, 0b10010, coherent, true, cached)
            }
        }
    }
}
