package me.snowmii.lumina.vk

import me.snowmii.lumina.vk.Profiler
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.VulkanMemory
import org.junit.Assume.assumeTrue
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Run with LUMINA_TEST_GPU=1 on a Vulkan 1.2 device; no Minecraft window is needed. */
class ProfilerGpuTest {
    @Test
    fun recycledSlotsWaitForNewWritesAndFramesPublishAtomically() {
        assumeTrue(System.getenv("LUMINA_TEST_GPU") == "1")
        MemoryStack.stackPush().use { stack ->
            val pointer = stack.mallocPointer(1)
            val application = VkApplicationInfo.calloc(stack).sType(VK10.VK_STRUCTURE_TYPE_APPLICATION_INFO)
                .apiVersion(VK12.VK_API_VERSION_1_2)
            val instanceInfo = VkInstanceCreateInfo.calloc(stack).sType(VK10.VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO)
                .pApplicationInfo(application)
            VulkanMemory.checkVk(VK10.vkCreateInstance(instanceInfo, null, pointer), "test instance")
            val instance = VkInstance(pointer[0], instanceInfo)
            try {
                val count = stack.mallocInt(1)
                VulkanMemory.checkVk(VK10.vkEnumeratePhysicalDevices(instance, count, null), "test devices")
                val physicals = stack.mallocPointer(count[0])
                VulkanMemory.checkVk(VK10.vkEnumeratePhysicalDevices(instance, count, physicals), "test devices")
                val physical = VkPhysicalDevice(physicals[0], instance)
                VK10.vkGetPhysicalDeviceQueueFamilyProperties(physical, count, null)
                val families = VkQueueFamilyProperties.calloc(count[0], stack)
                VK10.vkGetPhysicalDeviceQueueFamilyProperties(physical, count, families)
                val family = (0..<count[0]).first { families[it].queueFlags() and VK10.VK_QUEUE_GRAPHICS_BIT != 0 }
                val queues = VkDeviceQueueCreateInfo.calloc(1, stack)
                queues[0].sType(VK10.VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO).queueFamilyIndex(family)
                    .pQueuePriorities(stack.floats(1f))
                val features = VkPhysicalDeviceVulkan12Features.calloc(stack)
                    .sType(VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES).hostQueryReset(true)
                val deviceInfo = VkDeviceCreateInfo.calloc(stack).sType(VK10.VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO)
                    .pQueueCreateInfos(queues).pNext(features.address())
                VulkanMemory.checkVk(VK10.vkCreateDevice(physical, deviceInfo, null, pointer), "test device")
                val device = VkDevice(pointer[0], physical, deviceInfo)
                try {
                    VK10.vkGetDeviceQueue(device, family, 0, pointer)
                    val queue = VkQueue(pointer[0], device)
                    val poolInfo = VkCommandPoolCreateInfo.calloc(stack).sType(VK10.VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
                        .queueFamilyIndex(family)
                    val poolPointer = stack.mallocLong(1)
                    VulkanMemory.checkVk(VK10.vkCreateCommandPool(device, poolInfo, null, poolPointer), "test command pool")
                    val pool = poolPointer[0]
                    try {
                        val context = VulkanContext.fromCapturedDevice(
                            instance.address(), physical, device, queue.address(), family, 0, family, 0,
                            {
                                val allocate = VkCommandBufferAllocateInfo.calloc(stack)
                                    .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                                    .commandPool(pool).level(VK10.VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1)
                                VulkanMemory.checkVk(VK10.vkAllocateCommandBuffers(device, allocate, pointer), "test command buffer")
                                VkCommandBuffer(pointer[0], device).also { command ->
                                    val begin = VkCommandBufferBeginInfo.calloc(stack)
                                        .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                                    VulkanMemory.checkVk(VK10.vkBeginCommandBuffer(command, begin), "test begin")
                                }
                            },
                            { command ->
                                VulkanMemory.checkVk(VK10.vkEndCommandBuffer(command), "test end")
                                val submit = VkSubmitInfo.calloc(stack).sType(VK10.VK_STRUCTURE_TYPE_SUBMIT_INFO)
                                    .pCommandBuffers(stack.pointers(command.address()))
                                VulkanMemory.checkVk(VK10.vkQueueSubmit(queue, submit, 0), "test submit")
                                VulkanMemory.checkVk(VK10.vkQueueWaitIdle(queue), "test completion")
                            },
                            { it.run() },
                        )
                        Profiler.create(context, Profiler.Config(2)).use { profiler ->
                            fun record(name: String): VkCommandBuffer = context.allocateRecordingCommandBuffer().also {
                                profiler.gpu(it, profiler.label(name)).close()
                            }
                            profiler.beginFrame(0)
                            context.enqueueOnEngineEncoder(record("old"))
                            profiler.beginFrame(1)
                            assertEquals("old", profiler.snapshot().spans().single().label().name())
                            val recycled = record("new")
                            profiler.beginFrame(2)
                            assertTrue(profiler.snapshot().spans().isEmpty(), "old availability must not masquerade as a new write")
                            context.enqueueOnEngineEncoder(recycled)
                            profiler.beginFrame(3)
                            assertEquals("new", profiler.snapshot().spans().single().label().name())
                            val first = record("first")
                            val second = record("second")
                            context.enqueueOnEngineEncoder(first)
                            profiler.beginFrame(4)
                            assertTrue(profiler.snapshot().spans().isEmpty(), "partial GPU frames must not be published")
                            context.enqueueOnEngineEncoder(second)
                            profiler.beginFrame(5)
                            assertEquals(setOf("first", "second"), profiler.snapshot().spans().map { it.label().name() }.toSet())
                            assertTrue(profiler.snapshot().spans().all { it.frame() == 3L })
                            val full = record("full")
                            val full2 = record("full2")
                            val dropped = record("dropped")
                            context.enqueueOnEngineEncoder(full)
                            context.enqueueOnEngineEncoder(full2)
                            context.enqueueOnEngineEncoder(dropped)
                            profiler.beginFrame(6)
                            assertTrue(profiler.snapshot().spans().isEmpty(), "exhausted frames must not become partial averages")
                            assertEquals(1L, profiler.snapshot().droppedGpuSpans())
                            val buffer = DeviceBuffer.createDeviceLocal(
                                device, physical, 8L * 1024 * 1024, VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, false,
                            )
                            try {
                                val begin = context.allocateRecordingCommandBuffer()
                                val parent = profiler.gpuBegin(begin, profiler.label("frame"))
                                val work = context.allocateRecordingCommandBuffer()
                                profiler.gpu(work, profiler.label("fill")).use {
                                    VK10.vkCmdFillBuffer(work, buffer.handle(), 0, buffer.size(), 0)
                                }
                                val end = context.allocateRecordingCommandBuffer()
                                parent.end(end)
                                context.enqueueOnEngineEncoder(begin)
                                context.enqueueOnEngineEncoder(work)
                                profiler.beginFrame(7)
                                assertTrue(profiler.snapshot().spans().isEmpty())
                                context.enqueueOnEngineEncoder(end)
                                profiler.beginFrame(8)
                                val spans = profiler.snapshot().spans().associateBy { it.label().name() }
                                val outer = spans.getValue("frame")
                                val inner = spans.getValue("fill")
                                assertEquals(outer.id(), inner.parent())
                                assertEquals(outer.frame(), inner.frame())
                                assertTrue(inner.durationNanos() > 0, "real GPU work must have nonzero elapsed time")
                                val offset = (inner.startTick() - outer.startTick()) * profiler.snapshot().gpuNanosPerTick()
                                assertTrue(offset >= 0)
                                assertTrue(offset + inner.durationNanos() <= outer.durationNanos() + 2,
                                    "nested GPU interval must fit in its parent across command buffers")

                                val siblings = context.allocateRecordingCommandBuffer()
                                profiler.gpu(siblings, profiler.label("taker")).use {
                                    VK10.vkCmdFillBuffer(siblings, buffer.handle(), 0, buffer.size(), 0)
                                }
                                profiler.gpu(siblings, profiler.label("copy")).close()
                                context.enqueueOnEngineEncoder(siblings)
                                profiler.beginFrame(9)
                                val adjacent = profiler.snapshot().spans().associateBy { it.label().name() }
                                val taker = adjacent.getValue("taker")
                                val copy = adjacent.getValue("copy")
                                val startDelta = (copy.startTick() - taker.startTick()) * profiler.snapshot().gpuNanosPerTick()
                                assertTrue(startDelta >= 0, "TOP timestamps preserve command order")
                                assertTrue(startDelta + copy.durationNanos() + 2 >= taker.durationNanos(),
                                    "the following BOTTOM timestamp must include preceding work completion")
                            } finally {
                                buffer.destroy(device)
                            }
                        }
                        Profiler.create(context, Profiler.Config(35)).use { profiler ->
                            profiler.beginFrame(0)
                            val commands = List(35) { index ->
                                context.allocateRecordingCommandBuffer().also {
                                    profiler.gpu(it, profiler.label("batch-$index")).close()
                                }
                            }
                            // Leave a hole inside the first polling batch, with ready results
                            // on both sides and beyond the batch boundary.
                            commands.forEachIndexed { index, command ->
                                if (index != 16) context.enqueueOnEngineEncoder(command)
                            }
                            profiler.beginFrame(1)
                            assertEquals(1, profiler.snapshot().pendingGpuSpans())
                            assertTrue(profiler.snapshot().spans().isEmpty(), "incomplete frame stays unpublished")
                            context.enqueueOnEngineEncoder(commands[16])
                            profiler.beginFrame(2)
                            val spans = profiler.snapshot().spans()
                            assertEquals(35, spans.size)
                            assertEquals((0..<35).map { "batch-$it" }.toSet(), spans.map { it.label().name() }.toSet())
                            assertTrue(spans.all { it.frame() == 0L })
                        }
                    } finally {
                        VK10.vkDestroyCommandPool(device, pool, null)
                    }
                } finally {
                    VK10.vkDestroyDevice(device, null)
                }
            } finally {
                VK10.vkDestroyInstance(instance, null)
            }
        }
    }
}
