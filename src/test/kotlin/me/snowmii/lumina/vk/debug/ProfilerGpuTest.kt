package me.snowmii.lumina.vk.debug

import me.snowmii.lumina.vk.withTestGpu
import me.snowmii.lumina.vk.memory.DeviceBuffer
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProfilerGpuTest {
    @Test
    fun recycledSlotsWaitForNewWritesAndFramesPublishAtomically() {
        withTestGpu { gpu ->
            val context = gpu.context
            val device = gpu.device
            Profiler.create(context, Profiler.Config(2)).use { profiler ->
                fun record(name: String): VkCommandBuffer = context.allocateRecordingCommandBuffer().also {
                    profiler.gpu(it, profiler.label(name)).close()
                }
                profiler.beginFrame(0)
                context.enqueueOnEngineEncoder(record("old"))
                profiler.beginFrame(1)
                assertEquals("old", profiler.snapshot().spans.single().label.name)
                val recycled = record("new")
                profiler.beginFrame(2)
                assertTrue(profiler.snapshot().spans.isEmpty(), "old availability must not masquerade as a new write")
                context.enqueueOnEngineEncoder(recycled)
                profiler.beginFrame(3)
                assertEquals("new", profiler.snapshot().spans.single().label.name)
                val first = record("first")
                val second = record("second")
                context.enqueueOnEngineEncoder(first)
                profiler.beginFrame(4)
                assertTrue(profiler.snapshot().spans.isEmpty(), "partial GPU frames must not be published")
                context.enqueueOnEngineEncoder(second)
                profiler.beginFrame(5)
                assertEquals(setOf("first", "second"), profiler.snapshot().spans.map { it.label.name }.toSet())
                assertTrue(profiler.snapshot().spans.all { it.frame == 3L })
                val full = record("full")
                val full2 = record("full2")
                val dropped = record("dropped")
                context.enqueueOnEngineEncoder(full)
                context.enqueueOnEngineEncoder(full2)
                context.enqueueOnEngineEncoder(dropped)
                profiler.beginFrame(6)
                assertTrue(profiler.snapshot().spans.isEmpty(), "exhausted frames must not become partial averages")
                val buffer = DeviceBuffer.createDeviceLocal(
                    device, 8L * 1024 * 1024, VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, false,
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
                    assertTrue(profiler.snapshot().spans.isEmpty())
                    context.enqueueOnEngineEncoder(end)
                    profiler.beginFrame(8)
                    val spans = profiler.snapshot().spans.associateBy { it.label.name }
                    val outer = spans.getValue("frame")
                    val inner = spans.getValue("fill")
                    assertEquals(outer.id, inner.parent)
                    assertEquals(outer.frame, inner.frame)
                    assertTrue(inner.durationNanos > 0, "real GPU work must have nonzero elapsed time")
                    val offset = (inner.startTick - outer.startTick) * profiler.snapshot().gpuNanosPerTick
                    assertTrue(offset >= 0)
                    assertTrue(offset + inner.durationNanos <= outer.durationNanos + 2,
                        "nested GPU interval must fit in its parent across command buffers")

                    val siblings = context.allocateRecordingCommandBuffer()
                    profiler.gpu(siblings, profiler.label("taker")).use {
                        VK10.vkCmdFillBuffer(siblings, buffer.handle(), 0, buffer.size(), 0)
                    }
                    profiler.gpu(siblings, profiler.label("copy")).close()
                    context.enqueueOnEngineEncoder(siblings)
                    profiler.beginFrame(9)
                    val adjacent = profiler.snapshot().spans.associateBy { it.label.name }
                    val taker = adjacent.getValue("taker")
                    val copy = adjacent.getValue("copy")
                    val startDelta = (copy.startTick - taker.startTick) * profiler.snapshot().gpuNanosPerTick
                    assertTrue(startDelta >= 0, "TOP timestamps preserve command order")
                    assertTrue(startDelta + copy.durationNanos + 2 >= taker.durationNanos,
                        "the following BOTTOM timestamp must include preceding work completion")
                } finally {
                    buffer.close()
                }
            }
            Profiler.create(context, Profiler.Config(35)).use { profiler ->
                profiler.beginFrame(0)
                val commands = List(35) { index ->
                    context.allocateRecordingCommandBuffer().also {
                        profiler.gpu(it, profiler.label("batch-$index")).close()
                    }
                }
                commands.forEachIndexed { index, command ->
                    if (index != 16) context.enqueueOnEngineEncoder(command)
                }
                profiler.beginFrame(1)
                assertTrue(profiler.snapshot().spans.isEmpty(), "incomplete frame stays unpublished")
                context.enqueueOnEngineEncoder(commands[16])
                profiler.beginFrame(2)
                val spans = profiler.snapshot().spans
                assertEquals(35, spans.size)
                assertEquals((0..<35).map { "batch-$it" }.toSet(), spans.map { it.label.name }.toSet())
                assertTrue(spans.all { it.frame == 0L })
            }
        }
    }
}
