package me.snowmii.lumina

import me.snowmii.lumina.vk.ProfileSnapshot
import me.snowmii.lumina.vk.ProfileSpan
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.TimeUnit

private const val DEFAULT_CAPTURE_DELAY_SECONDS = 5L
private const val MAX_CAPTURE_DELAY_SECONDS = 3600L
private const val CAPTURE_PROGRESS_SECONDS = 5L
private val CAPTURE_FRAME_STAGES = setOf("g-world", "g-gi")

/** Bounded capture of world frames; file generation happens after sampling, off the render thread. */
internal class PipelineCapture(
    private val directory: Path,
    private val frameCount: Int,
    private val warmup: Int,
    private val delayNanos: Long = TimeUnit.SECONDS.toNanos(
        java.lang.Long.getLong("lumina.profile.delaySeconds", DEFAULT_CAPTURE_DELAY_SECONDS)
            .coerceIn(0L, MAX_CAPTURE_DELAY_SECONDS)),
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private val logger = LoggerFactory.getLogger("lumina-profiler")
    private val frames = ArrayList<GpuCaptureFrame>()
    private var seen = 0
    private var finished = false
    private var firstRtNanos: Long? = null
    private var timestampPeriodNs = 0.0
    private var droppedSpans = 0L
    @Volatile private var exportStatus: String? = null
    private var exportThread: Thread? = null
    private var lastProgressNanos: Long? = null
    private val settings = LinkedHashMap<Long, GpuCaptureSettings>()
    private val timings = CaptureFrameTimings()

    init {
        logger.info("GPU capture armed: {} frames after {}s delay and {} warmup frames; output: {}",
            frameCount, TimeUnit.NANOSECONDS.toSeconds(delayNanos), warmup, directory.toAbsolutePath())
    }

    fun status(): String {
        val start = firstRtNanos
        val remaining = start?.let { delayNanos - (nanoTime() - it) } ?: 0L
        return exportStatus ?: when {
            start == null -> "Waiting for world frames (enter a world)"
            remaining > 0L -> "Settling: ${TimeUnit.NANOSECONDS.toSeconds(remaining - 1L) + 1L}s remaining"
            seen < warmup -> "Warmup: $seen / $warmup world frames"
            else -> "Recording: ${frames.size} / $frameCount frames"
        }
    }

    private fun logProgress(now: Long) {
        val previous = lastProgressNanos
        if (previous == null || now - previous >= TimeUnit.SECONDS.toNanos(CAPTURE_PROGRESS_SECONDS)) {
            logger.info("GPU capture progress: {}", status())
            lastProgressNanos = now
        }
    }

    val isFinished: Boolean get() = finished

    fun finishOnWorldExit() {
        if (firstRtNanos != null) finish("World left before capture completed")
    }

    /** Snapshot on the render thread; only the immutable report crosses to the writer. */
    fun finish(reason: String? = null): Thread? {
        if (finished) return exportThread
        val completionReason = reason?.let { "$it. ${status()}" }
        finished = true
        val complete = frames.size >= frameCount
        val report = GpuCaptureReport(Instant.now().toString(), timestampPeriodNs,
            droppedSpans, warmup, frames.toList(), taker.filter { sample -> frames.any { it.id == sample.frame } },
            complete = complete, requestedFrames = frameCount, completionReason = completionReason)
        exportStatus = "Saving ${frames.size} / $frameCount frames${if (complete) "" else " (incomplete)"}"
        logger.info("GPU capture: {}", exportStatus)
        return Thread.ofPlatform().daemon(false).name("lumina-profile-export").start {
            runCatching { writeGpuCapture(directory, report) }
                .onSuccess {
                    exportStatus = "${if (complete) "Saved" else "Saved incomplete capture"}: ${it.toAbsolutePath()}"
                    logger.info("GPU profile saved: {}", it.toAbsolutePath())
                }
                .onFailure {
                    exportStatus = "Save failed: ${it.message}; output: ${directory.toAbsolutePath()}"
                    logger.error("Could not save GPU profile to {}", directory.toAbsolutePath(), it)
                }
        }.also { exportThread = it }
    }
    fun recordFrameInterval(frame: Long, nanos: Long) {
        if (!finished) timings.recordInterval(frame, nanos)
    }
    fun recordSettings(frame: Long, value: GpuCaptureSettings) {
        if (finished) return
        settings[frame] = value
        while (settings.size > 256) settings.remove(settings.keys.first())
    }
    private val streaming = LinkedHashMap<Long, StreamingFrameStats>()
    fun recordStreaming(frame: Long, value: StreamingFrameStats) {
        if (finished) return
        streaming[frame] = value
        while (streaming.size > 256) streaming.remove(streaming.keys.first())
    }
    val isActive: Boolean get() = !finished
    val instrumented = HashSet<Long>()
    private val taker = ArrayList<TakerSample>()
    fun recordTaker(sample: TakerSample) {
        if (finished) return
        taker += sample
        if (taker.size > frameCount) taker.removeAt(0)
    }

    fun accept(snapshot: ProfileSnapshot, elapsedNanos: (Long, Long) -> Long) {
        if (finished) return
        timestampPeriodNs = snapshot.gpuNanosPerTick()
        droppedSpans = snapshot.droppedGpuSpans()
        val gpuByFrame = LinkedHashMap<Long, MutableList<ProfileSpan>>()
        for (span in snapshot.spans()) {
            if (span.domain() == ProfileSpan.Domain.CPU) timings.recordCpuSpan(span)
            else gpuByFrame.getOrPut(span.frame()) { ArrayList() }.add(span)
        }
        timings.trim()
        for ((id, spans) in gpuByFrame) {
            // Startup world frames matter even while acceleration/GI is not ready yet.
            if (spans.none { it.label().name() in CAPTURE_FRAME_STAGES }) continue
            val frameSettings = settings.remove(id)
            val frameStreaming = streaming.remove(id)
            val frameTiming = timings.take(id)
            val now = nanoTime()
            val start = firstRtNanos ?: now.also { firstRtNanos = it }
            logProgress(now)
            if (now - start < delayNanos) continue
            if (seen < warmup) {
                seen++
                continue
            }
            frames += captureFrame(id, spans, snapshot.gpuNanosPerTick(), elapsedNanos)
                .copy(takerInstrumented = id in instrumented, settings = frameSettings, cpu = frameTiming, streaming = frameStreaming)
            if (frames.size < frameCount) continue
            finish()
            return
        }
    }
}

internal data class GpuCaptureSpan(val id: Long, val parent: Long, val name: String, val startTick: String,
    val offsetNs: Long, val durationNs: Long)
internal data class GpuCaptureSettings(val width: Int, val height: Int, val bounces: Int, val samplesPerPixel: Int,
    val pbrDepthMultiplier: Float, val maxDistance: Float, val rrGuides: Boolean = false,
    val diffuseBounces: Int = 2, val neeAt: Boolean = true, val neeCandidates: Int = 5,
    val referenceMode: Boolean = false, val fixedSeed: Int? = null)
internal data class GpuCaptureFrame(val id: Long, val spans: List<GpuCaptureSpan>, val takerInstrumented: Boolean = false,
    val settings: GpuCaptureSettings? = null, val cpu: CaptureCpuFrame? = null, val streaming: StreamingFrameStats? = null)
internal data class StreamingFrameStats(val pending: Int, val ready: Int, val offered: Long, val completed: Long,
    val candidateChecks: Int, val triangleAllowance: Int, val maxQueueLatencyNs: Long,
    val phase: String? = null, val completedBlases: Long = 0L,
    val offeredTriangles: Long = 0L, val completedTriangles: Long = 0L)
internal data class CaptureCpuFrame(val spans: List<GpuCaptureSpan>, val frameIntervalNs: Long?)

/** CPU scopes finish before delayed GPU queries; join by frame ID, never by snapshot order. */
internal class CaptureFrameTimings {
    private val cpu = LinkedHashMap<Long, MutableList<ProfileSpan>>()
    private val intervals = LinkedHashMap<Long, Long>()

    fun recordInterval(frame: Long, nanos: Long) {
        intervals[frame] = nanos
        while (intervals.size > 256) intervals.remove(intervals.keys.first())
    }

    fun recordCpu(spans: List<ProfileSpan>) {
        for (span in spans) if (span.domain() == ProfileSpan.Domain.CPU) {
            recordCpuSpan(span)
        }
        trim()
    }

    fun recordCpuSpan(span: ProfileSpan) {
        cpu.getOrPut(span.frame()) { ArrayList() }.add(span)
    }

    fun trim() {
        while (cpu.size > 256) cpu.remove(cpu.keys.first())
    }

    fun take(frame: Long): CaptureCpuFrame {
        val spans = cpu.remove(frame).orEmpty()
        val origin = spans.firstOrNull { it.label().name() == "frame" }?.startTick()
            ?: spans.minOfOrNull { it.startTick() } ?: 0L
        return CaptureCpuFrame(spans.map {
            GpuCaptureSpan(it.id(), it.parent(), it.label().name(), it.startTick().toString(),
                it.startTick() - origin, it.durationNanos())
        }, intervals.remove(frame))
    }
}
internal data class TakerStage(val name: String, val ticks: Long, val calls: Long)
internal data class TakerSample(val frame: Long, val width: Int, val height: Int, val stages: List<TakerStage>)
internal data class GpuCaptureReport(val capturedAt: String, val timestampPeriodNs: Double,
    val droppedSpans: Long, val warmupFrames: Int, val frames: List<GpuCaptureFrame>,
    val taker: List<TakerSample> = emptyList(),
    val measurement: String = "Vulkan TOP_OF_PIPE to BOTTOM_OF_PIPE; elapsed intervals include waits and overlap. " +
        "Nanoseconds are units, not guaranteed 1 ns precision. World frames include startup before GI is ready.",
    val complete: Boolean = true,
    val requestedFrames: Int = frames.size,
    val completionReason: String? = null,
)

internal fun captureFrame(id: Long, spans: List<ProfileSpan>, period: Double,
    elapsedNanos: (Long, Long) -> Long = { begin, end -> ((end - begin) * period).toLong() }): GpuCaptureFrame {
    val origin = spans.firstOrNull { it.label().name() == "g-frame" }?.startTick() ?: spans.minOf { it.startTick() }
    return GpuCaptureFrame(id, spans.map {
        GpuCaptureSpan(it.id(), it.parent(), it.label().name(), java.lang.Long.toUnsignedString(it.startTick()),
            elapsedNanos(origin, it.startTick()), it.durationNanos())
    })
}

private const val MAX_RETAINED_CAPTURES = 5

internal fun pruneOldCaptures(directory: Path, retainCount: Int = MAX_RETAINED_CAPTURES) {
    runCatching {
        if (!Files.exists(directory)) return
        val existing = Files.list(directory).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.fileName.toString().startsWith("pipeline-") }
                .toList()
        }
        val groups = existing.groupBy {
            val name = it.fileName.toString()
            name.substringBefore(".").substringBefore("-cpu").substringBefore("-taker")
        }
        if (groups.size > retainCount) {
            val sortedKeys = groups.keys.sorted()
            val toRemove = sortedKeys.take(groups.size - retainCount)
            for (key in toRemove) {
                groups[key]?.forEach { runCatching { Files.deleteIfExists(it) } }
            }
        }
    }
}

internal fun writeGpuCapture(directory: Path, report: GpuCaptureReport): Path {
    Files.createDirectories(directory)
    pruneOldCaptures(directory, MAX_RETAINED_CAPTURES - 1)
    val json = com.google.gson.Gson().toJson(report)
    val basename = "pipeline-${System.currentTimeMillis()}"
    Files.writeString(directory.resolve("$basename.json"), json)
    val csv = buildString {
        appendLine("frame,span,parent,stage,offset_ns,duration_ns")
        for (frame in report.frames) for (span in frame.spans) {
            appendLine("${frame.id},${span.id},${span.parent},${span.name},${span.offsetNs},${span.durationNs}")
        }
    }
    Files.writeString(directory.resolve("$basename.csv"), csv)
    Files.writeString(directory.resolve("$basename-cpu.csv"), buildString {
        appendLine("frame,span,parent,stage,offset_ns,duration_ns")
        for (frame in report.frames) {
            frame.cpu?.frameIntervalNs?.let { appendLine("${frame.id},0,0,frame-interval,0,$it") }
            for (span in frame.cpu?.spans.orEmpty()) {
                appendLine("${frame.id},${span.id},${span.parent},${span.name},${span.offsetNs},${span.durationNs}")
            }
        }
    })
    if (report.taker.isNotEmpty()) Files.writeString(directory.resolve("$basename-taker.csv"), buildString {
        appendLine("frame,stage,shader_clock_ticks,sampled_calls")
        for (sample in report.taker) for (stage in sample.stages) {
            appendLine("${sample.frame},${stage.name},${stage.ticks},${stage.calls}")
        }
    })
    val template = requireNotNull(PipelineCapture::class.java.getResourceAsStream("/assets/lumina/profiler.html"))
        .bufferedReader().use { it.readText() }
    return Files.writeString(directory.resolve("$basename.html"), template.replace("/*CAPTURE_DATA*/null", json))
}
