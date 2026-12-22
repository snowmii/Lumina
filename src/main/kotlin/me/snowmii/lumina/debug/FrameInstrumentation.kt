package me.snowmii.lumina.debug

import com.sun.management.ThreadMXBean
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.debug.Profiler
import org.lwjgl.vulkan.VkCommandBuffer
import org.slf4j.LoggerFactory
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicBoolean

object FrameInstrumentation {
    enum class Zone(val text: String) {
        FRAME("frame"),
        UPDATE("update"),
        EXTRACT("extract"),
        RENDER("render"),
        WORLD("world"),
        ACCEL("accel"),
        FEATURES("features"),
        TERRAIN("terrain"),
        TLAS("tlas"),
        LIGHTS("lights"),
        PATH_TRACE("path-trace"),
        EXPOSURE("exposure"),
        POST("post"),
        DLSS("dlss"),
        DISPLAY("display"),
    }

    data class ZoneStat(val label: String, val avgMs: Double, val maxMs: Double, val isGpu: Boolean)
    data class TimingReport(
        val fps: Double,
        val frameMs: Double,
        val gpuFrameMs: Double,
        val worldGpuMs: Double,
        val allocMbPerFrame: Double,
        val settingsSummary: String,
        val accelSummary: String,
        val zones: List<ZoneStat>,
    )

    private class State(val context: VulkanContext, val profiler: Profiler) {
        val labels: Map<Zone, Profiler.ProfileLabel> = Zone.entries.associateWith { profiler.label(it.text) }
        fun label(zone: Zone): Profiler.ProfileLabel = labels.getValue(zone)
    }

    private val logger = LoggerFactory.getLogger("lumina-perf")
    private val noopScope = Profiler.Scope {}
    private val capturing = AtomicBoolean()
    private val allocBean: ThreadMXBean? =
        (ManagementFactory.getThreadMXBean() as? ThreadMXBean)?.takeIf { it.isThreadAllocatedMemorySupported }

    @Volatile
    private var state: State? = null
    @Volatile
    private var lastObservedNanos = 0L
    @Volatile
    private var latestReport: TimingReport? = null
    @Volatile
    private var settingsSummary = ""
    @Volatile
    private var accelSummary = ""
    @Volatile
    var lastSnapshot: Profiler.ProfileSnapshot? = null; private set

    private var frameGpu: Profiler.GpuSpan? = null
    private var worldGpu: Profiler.GpuSpan? = null
    private var frameId = 0L
    private var lastFrameNanos = 0L
    private var frameAllocStart = 0L
    private var emaFrameMs = 0.0
    private var emaAllocMb = 0.0
    private var lastGpuFrameMs = 0.0
    private var lastWorldGpuMs = 0.0
    private var reportCounter = 0

    val isObserving: Boolean get() = capturing.get() || System.nanoTime() - lastObservedNanos < OBSERVE_WINDOW_NANOS
    val isCapturing: Boolean get() = capturing.get()

    fun install() {
        VulkanContext.onRegistered { context ->
            close()
            state = State(context, Profiler.create(context, Profiler.Config(1024)))
        }
    }

    fun close() {
        val prev = state ?: return
        state = null
        frameGpu = null
        worldGpu = null
        prev.profiler.close()
    }

    fun markObserved() {
        lastObservedNanos = System.nanoTime()
    }

    fun timingReport(): TimingReport? = latestReport.also { markObserved() }
    fun recordSettings(summary: String) {
        settingsSummary = summary
    }

    fun recordAccel(summary: String) {
        accelSummary = summary
    }

    fun toggleCapture(): String {
        if (state == null) return "Profiler unavailable"
        val next = !capturing.get()
        capturing.set(next)
        return if (next) "Capture started" else "Capture stopped"
    }

    @JvmStatic
    fun beginFrame() {
        val now = System.nanoTime()
        if (lastFrameNanos > 0L) {
            val ms = (now - lastFrameNanos) * 1e-6
            emaFrameMs = if (emaFrameMs == 0.0) ms else emaFrameMs * 0.9 + ms * 0.1
        }
        lastFrameNanos = now
        frameAllocStart = allocatedBytes()
        val active = state ?: return
        active.profiler.advanceFrame(frameId++)
        if (!isObserving) return
        val snap = active.profiler.collect()
        lastSnapshot = snap
        for (span in snap.spans) {
            if (span.domain != Profiler.ProfileSpan.Domain.GPU) continue
            when (span.label.name) {
                Zone.FRAME.text -> lastGpuFrameMs = span.durationNanos * 1e-6
                Zone.WORLD.text -> lastWorldGpuMs = span.durationNanos * 1e-6
            }
        }
        if (++reportCounter % REPORT_INTERVAL == 0 || latestReport == null) {
            latestReport = buildReport(snap)
        }
    }

    @JvmStatic
    fun endFrame() {
        val allocMb = (allocatedBytes() - frameAllocStart).coerceAtLeast(0L) / (1024.0 * 1024.0)
        emaAllocMb = if (emaAllocMb == 0.0) allocMb else emaAllocMb * 0.9 + allocMb * 0.1
        if (capturing.get() && reportCounter % CAPTURE_LOG_INTERVAL == 0) {
            latestReport?.let { r ->
                logger.info(
                    "fps={:.1f} frame={:.2f}ms gpu={:.2f}ms world={:.2f}ms alloc={:.2f}MB",
                    r.fps,
                    r.frameMs,
                    r.gpuFrameMs,
                    r.worldGpuMs,
                    r.allocMbPerFrame,
                )
            }
        }
    }

    @JvmStatic
    fun beginGpuFrame() {
        val active = state ?: return
        if (!isObserving) return
        frameGpu = active.profiler.gpuBegin(active.context.allocateRecordingCommandBuffer(), active.label(Zone.FRAME))
    }

    @JvmStatic
    fun endGpuFrame() {
        val active = state ?: return
        val span = frameGpu ?: return
        frameGpu = null
        span.end(active.context.allocateRecordingCommandBuffer())
    }

    @JvmStatic
    fun beginWorld() {
        val active = state ?: return
        if (!isObserving) return
        worldGpu = active.profiler.gpuBegin(active.context.allocateRecordingCommandBuffer(), active.label(Zone.WORLD))
    }

    @JvmStatic
    fun endWorld() {
        val active = state ?: return
        val span = worldGpu ?: return
        worldGpu = null
        span.end(active.context.allocateRecordingCommandBuffer())
    }

    @JvmStatic
    fun beginUpdate() = Unit
    @JvmStatic
    fun endUpdate() = Unit
    @JvmStatic
    fun beginExtract() = Unit
    @JvmStatic
    fun endExtract() = Unit
    @JvmStatic
    fun beginRender() = Unit
    @JvmStatic
    fun endRender() = Unit

    @JvmStatic
    fun cpu(zone: Zone): Profiler.Scope =
        if (!isObserving) noopScope else state?.let { it.profiler.cpu(it.label(zone)) } ?: noopScope

    fun gpu(commandBuffer: VkCommandBuffer, zone: Zone): Profiler.Scope =
        if (!isObserving) noopScope else state?.let { it.profiler.gpu(commandBuffer, it.label(zone)) } ?: noopScope

    fun gpu(commandBuffer: VkCommandBuffer, label: String): Profiler.Scope =
        if (!isObserving) noopScope else state?.let { it.profiler.gpu(commandBuffer, it.profiler.label(label)) } ?: noopScope

    fun captureGpu(commandBuffer: VkCommandBuffer, label: String): Profiler.Scope =
        if (!capturing.get()) noopScope else state?.let { it.profiler.gpu(commandBuffer, it.profiler.label(label)) }
            ?: noopScope

    fun gpu(zone: Zone): Profiler.Scope {
        val active = state ?: return noopScope
        if (!isObserving) return noopScope
        val span = active.profiler.gpuBegin(active.context.allocateRecordingCommandBuffer(), active.label(zone))
        return Profiler.Scope { span.end(active.context.allocateRecordingCommandBuffer()) }
    }

    private fun buildReport(snapshot: Profiler.ProfileSnapshot): TimingReport {
        val zones = snapshot.spans
            .groupBy { it.label.name to (it.domain == Profiler.ProfileSpan.Domain.GPU) }
            .map { (key, spans) ->
                val avg = spans.sumOf { it.durationNanos } / (spans.size * 1e6)
                val max = (spans.maxOfOrNull { it.durationNanos } ?: 0L) * 1e-6
                ZoneStat(key.first, avg, max, key.second)
            }
            .sortedByDescending { it.avgMs }
            .take(MAX_REPORT_ZONES)
        val fps = if (emaFrameMs > 0.0) 1000.0 / emaFrameMs else 0.0
        return TimingReport(fps, emaFrameMs, lastGpuFrameMs, lastWorldGpuMs, emaAllocMb, settingsSummary, accelSummary, zones)
    }

    private fun allocatedBytes(): Long = allocBean?.getThreadAllocatedBytes(Thread.currentThread().threadId()) ?: 0L

    private const val OBSERVE_WINDOW_NANOS = 1_500_000_000L
    private const val REPORT_INTERVAL = 15
    private const val CAPTURE_LOG_INTERVAL = 60
    private const val MAX_REPORT_ZONES = 12
}
