package me.snowmii.lumina.vk.debug

import com.sun.management.ThreadMXBean
import me.snowmii.lumina.vk.VulkanContext
import org.lwjgl.vulkan.VkCommandBuffer
import java.lang.management.ManagementFactory

object FrameInstrumentation {
    /** [frame] just ended; [spans] also carries GPU spans of earlier frames, each tagged with its own frame. */
    class FrameSample(val frame: Long, val intervalMs: Double, val allocMb: Double, val spans: List<Profiler.ProfileSpan>)

    private class State(val context: VulkanContext, val profiler: Profiler)

    private val noopScope = Profiler.Scope {}
    private val allocBean =
        (ManagementFactory.getThreadMXBean() as? ThreadMXBean)?.takeIf { it.isThreadAllocatedMemorySupported }
    private val openCpu = ArrayDeque<Profiler.Scope>()

    @Volatile
    private var state: State? = null
    private var observing = false
    private var lastObservedNanos = Long.MIN_VALUE / 2
    private var frame = 0L
    private var frameStartNanos = 0L
    private var frameStartAlloc = 0L
    private var frameGpu: Profiler.Scope? = null
    private var history = ZoneHistory()

    var recorder: ((FrameSample) -> Unit)? = null

    fun install() = VulkanContext.onRegistered { context ->
        close()
        state = State(context, Profiler.create(context, Profiler.Config(GPU_SPANS)))
    }

    fun close() {
        val previous = state ?: return
        state = null; observing = false; frameGpu = null; openCpu.clear(); history = ZoneHistory()
        previous.profiler.close()
    }

    fun timingReport(): ZoneHistory.Report? = history.report.also { lastObservedNanos = System.nanoTime() }

    @JvmStatic
    fun beginFrame() {
        val active = state ?: return
        while (openCpu.isNotEmpty()) end()
        val now = System.nanoTime()
        val alloc = allocBean?.currentThreadAllocatedBytes ?: 0L
        val ended = frame++
        active.profiler.advanceFrame(frame)
        if (observing) {
            val sample = FrameSample(
                ended, (now - frameStartNanos) * 1e-6, (alloc - frameStartAlloc) / BYTES_PER_MIB,
                active.profiler.collect().spans,
            )
            history.add(sample, now)
            recorder?.invoke(sample)
        }
        frameStartNanos = now; frameStartAlloc = alloc
        observing = recorder != null || now - lastObservedNanos < OBSERVE_WINDOW_NANOS
        begin("frame")
    }

    @JvmStatic
    fun endFrame() = end()

    @JvmStatic
    fun beginGpuFrame() {
        frameGpu = gpu("frame")
    }

    @JvmStatic
    fun endGpuFrame() {
        frameGpu?.close(); frameGpu = null
    }

    @JvmStatic
    fun begin(zone: String) = openCpu.addLast(cpu(zone))

    @JvmStatic
    fun end() {
        openCpu.removeLastOrNull()?.close()
    }

    @JvmStatic
    fun cpu(zone: String): Profiler.Scope =
        if (!observing) noopScope else state?.profiler?.let { it.cpu(it.label(zone)) } ?: noopScope

    fun gpu(commandBuffer: VkCommandBuffer, zone: String): Profiler.Scope {
        val timing = if (observing) state?.profiler?.let { it.gpu(commandBuffer, it.label(zone)) } else null
        if (!GpuBreadcrumbs.enabled) return timing ?: noopScope
        GpuBreadcrumbs.begin(commandBuffer, zone)
        return Profiler.Scope { timing?.close(); GpuBreadcrumbs.end(commandBuffer, zone) }
    }

    /** Spans every command buffer the engine enqueues between this call and the scope's close. */
    @JvmStatic
    fun gpu(zone: String): Profiler.Scope {
        val active = state?.takeIf { observing } ?: return noopScope
        val begin = active.context.allocateRecordingCommandBuffer()
        val span = active.profiler.gpuBegin(begin, active.profiler.label(zone))
        active.context.enqueueOnEngineEncoder(begin)
        return Profiler.Scope {
            val end = active.context.allocateRecordingCommandBuffer()
            span.end(end)
            active.context.enqueueOnEngineEncoder(end)
        }
    }

    private const val GPU_SPANS = 1024
    private const val OBSERVE_WINDOW_NANOS = 1_500_000_000L
    private const val BYTES_PER_MIB = 1024.0 * 1024.0
}
