package me.snowmii.lumina.vk.commands

import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.memory.VulkanMemory
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo
import org.lwjgl.vulkan.VkCommandBufferBeginInfo
import org.lwjgl.vulkan.VkCommandPoolCreateInfo
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkQueue
import org.lwjgl.vulkan.VkSemaphoreCreateInfo
import org.lwjgl.vulkan.VkSemaphoreTypeCreateInfo
import org.lwjgl.vulkan.VkSubmitInfo
import org.lwjgl.vulkan.VkTimelineSemaphoreSubmitInfo
import java.util.concurrent.atomic.AtomicLong

internal class AsyncComputeQueue(
    private val device: VkDevice,
    queueHandle: Long,
    queueFamily: Int,
) : AutoCloseable {
    private val queue = VkQueue(queueHandle, device)
    private val tokenContextId = nextContextId.incrementAndGet()
    val semaphore: Long = MemoryStack.stackPush().use { stack ->
        val typeInfo = VkSemaphoreTypeCreateInfo.calloc(stack)
            .sType(VK12.VK_STRUCTURE_TYPE_SEMAPHORE_TYPE_CREATE_INFO)
            .semaphoreType(VK12.VK_SEMAPHORE_TYPE_TIMELINE)
            .initialValue(0L)
        val info = VkSemaphoreCreateInfo.calloc(stack)
            .sType(VK10.VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO)
            .pNext(typeInfo.address())
        val out = stack.mallocLong(1)
        VulkanMemory.checkVk(VK10.vkCreateSemaphore(device, info, null, out), "vkCreateSemaphore")
        out[0]
    }
    private val pool: Long = try {
        MemoryStack.stackPush().use { stack ->
            val info = VkCommandPoolCreateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
                .flags(VK10.VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                .queueFamilyIndex(queueFamily)
            val out = stack.mallocLong(1)
            VulkanMemory.checkVk(VK10.vkCreateCommandPool(device, info, null, out), "vkCreateCommandPool")
            out[0]
        }
    } catch (failure: Throwable) {
        VK10.vkDestroySemaphore(device, semaphore, null)
        throw failure
    }
    private val inFlight = ArrayDeque<Slot>()
    private val free = ArrayDeque<Slot>()
    private val retirements = ArrayDeque<Pair<Long, () -> Unit>>()
    private var nextValue = 0L
    private var completedValue = 0L

    private class Slot(val commandBuffer: VkCommandBuffer) {
        var value = 0L
    }

    fun completedToken(): CompletionToken = CompletionToken(tokenContextId, completedValue)

    fun retire(token: CompletionToken, action: () -> Unit) {
        if (completedValue >= token.value) action() else retirements.addLast(token.value to action)
    }

    fun pollCompleted(): CompletionToken {
        if (inFlight.isNotEmpty()) {
            completedValue = MemoryStack.stackPush().use { stack ->
                val out = stack.mallocLong(1)
                VulkanMemory.checkVk(VK12.vkGetSemaphoreCounterValue(device, semaphore, out), "vkGetSemaphoreCounterValue")
                out[0]
            }
            recycleCompleted()
        }
        return completedToken()
    }

    fun submit(record: (VkCommandBuffer) -> Unit): CompletionToken =
        checkNotNull(submitIfNonEmpty { cb -> record(cb); true })

    fun submitIfNonEmpty(record: (VkCommandBuffer) -> Boolean): CompletionToken? {
        val slot = free.removeFirstOrNull() ?: allocateSlot()
        VulkanMemory.checkVk(VK10.vkResetCommandBuffer(slot.commandBuffer, 0), "vkResetCommandBuffer")
        MemoryStack.stackPush().use { stack ->
            val begin = VkCommandBufferBeginInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)
            VulkanMemory.checkVk(VK10.vkBeginCommandBuffer(slot.commandBuffer, begin), "vkBeginCommandBuffer")
        }
        val value = nextValue + 1L
        try {
            val shouldSubmit = record(slot.commandBuffer)
            VulkanMemory.checkVk(VK10.vkEndCommandBuffer(slot.commandBuffer), "vkEndCommandBuffer")
            if (!shouldSubmit) {
                free.addLast(slot)
                return null
            }
            MemoryStack.stackPush().use { stack ->
                val timeline = VkTimelineSemaphoreSubmitInfo.calloc(stack)
                    .sType(VK12.VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO)
                    .pSignalSemaphoreValues(stack.longs(value))
                val submit = VkSubmitInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_SUBMIT_INFO)
                    .pNext(timeline.address())
                    .pCommandBuffers(stack.pointers(slot.commandBuffer))
                    .pSignalSemaphores(stack.longs(semaphore))
                VulkanMemory.checkVk(VK10.vkQueueSubmit(queue, submit, VK10.VK_NULL_HANDLE), "vkQueueSubmit")
            }
        } catch (failure: Throwable) {
            free.addLast(slot)
            throw failure
        }
        nextValue = value
        slot.value = value
        inFlight.addLast(slot)
        return CompletionToken(tokenContextId, value)
    }

    fun waitIdle() {
        VulkanMemory.checkVk(VK10.vkQueueWaitIdle(queue), "vkQueueWaitIdle")
        completedValue = nextValue
        recycleCompleted()
    }

    private fun recycleCompleted() {
        while (inFlight.firstOrNull()?.let { it.value <= completedValue } == true) free.addLast(inFlight.removeFirst())
        while (retirements.firstOrNull()?.let { it.first <= completedValue } == true) retirements.removeFirst().second()
    }

    override fun close() {
        waitIdle()
        free.clear()
        VK10.vkDestroyCommandPool(device, pool, null)
        VK10.vkDestroySemaphore(device, semaphore, null)
    }

    private fun allocateSlot(): Slot = MemoryStack.stackPush().use { stack ->
        val alloc = VkCommandBufferAllocateInfo.calloc(stack)
            .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
            .commandPool(pool)
            .level(VK10.VK_COMMAND_BUFFER_LEVEL_PRIMARY)
            .commandBufferCount(1)
        val cmdOut = stack.mallocPointer(1)
        VulkanMemory.checkVk(VK10.vkAllocateCommandBuffers(device, alloc, cmdOut), "vkAllocateCommandBuffers")
        Slot(VkCommandBuffer(cmdOut[0], device))
    }

    private companion object {
        private val nextContextId = AtomicLong(1_000_000L)
    }
}
