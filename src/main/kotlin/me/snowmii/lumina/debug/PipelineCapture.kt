package me.snowmii.lumina.debug

import me.snowmii.lumina.vk.Profiler.ProfileSnapshot
import me.snowmii.lumina.vk.Profiler.ProfileSpan
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.TimeUnit

private const val DEFAULT_CAPTURE_DELAY_SECONDS = 5L
private const val MAX_CAPTURE_DELAY_SECONDS = 3600L
private const val CAPTURE_PROGRESS_SECONDS = 5L
private val CAPTURE_FRAME_STAGES = setOf("g-world", "g-gi")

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
    private val frames = ArrayList<RecordedFrame>(frameCount)
    private var seen = 0
    private var finished = false
    private var firstRtNanos: Long? = null
    private var timestampPeriodNs = 0.0
    private var droppedSpans = 0L
    @Volatile private var exportStatus: String? = null
    private var exportThread: Thread? = null
    private var lastProgressNanos: Long? = null
    private val settings = LinkedHashMap<Long, GpuCaptureSettings>()
    private val accel = LinkedHashMap<Long, AccelCaptureStats>()
    private val frameAllocs = LinkedHashMap<Long, Long>()
    private val featureOwners = LinkedHashMap<String, MutableFeatureTypeSummary>()
    private val timings = CaptureFrameTimings()

    private class RecordedFrame(
        val id: Long, val gpu: List<ProfileSpan>, val cpu: RecordedCpuFrame,
        val settings: GpuCaptureSettings?, val accel: AccelCaptureStats?,
        val takerInstrumented: Boolean, val elapsedNanos: (Long, Long) -> Long,
    ) {
        fun export(period: Double): GpuCaptureFrame =
            captureFrame(id, gpu, period, elapsedNanos).copy(
                takerInstrumented = takerInstrumented, settings = settings, cpu = cpu.export(), accel = accel,
            )
    }

    private class MutableFeatureTypeSummary(val name: String) {
        var seen = 0L
        var captured = 0L
        var changed = 0L
        var settled = 0L
        var unsettleable = 0L
        var captureNanos = 0L
        var allocBytes = 0L

        fun toSummary() = FeatureTypeSummary(name, seen, captured, changed, settled, unsettleable, captureNanos, allocBytes)
    }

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

    fun finish(reason: String? = null): Thread? {
        if (finished) return exportThread
        val completionReason = reason?.let { "$it. ${status()}" }
        finished = true
        val complete = frames.size >= frameCount
        val capturedAt = Instant.now().toString()
        exportStatus = "Saving ${frames.size} / $frameCount frames${if (complete) "" else " (incomplete)"}"
        logger.info("GPU capture: {}", exportStatus)
        return Thread.ofPlatform().daemon(false).name("lumina-profile-export").start {
            runCatching {
                val breakdown = featureOwners.values.map(MutableFeatureTypeSummary::toSummary)
                    .sortedByDescending { it.captureNanos }
                val takerSamples = if (taker.isEmpty()) emptyList() else {
                    val frameIds = frames.mapTo(HashSet()) { it.id }
                    taker.filter { it.frame in frameIds }
                }
                val report = GpuCaptureReport(capturedAt, timestampPeriodNs, droppedSpans, warmup,
                    frames.map { it.export(timestampPeriodNs) }, takerSamples,
                    complete = complete, requestedFrames = frameCount, completionReason = completionReason,
                    featureBreakdown = breakdown)
                writeGpuCapture(directory, report)
            }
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
        if (!finished) settings.putPending(frame, value)
    }
    fun recordAccel(frame: Long, value: AccelCaptureStats) {
        if (!finished) accel.putPending(frame, value)
    }
    fun recordFrameAlloc(frame: Long, bytes: Long) {
        if (!finished) frameAllocs.putPending(frame, bytes)
    }
    fun recordFeatureOwner(
        type: String, captured: Boolean, changed: Boolean, settled: Boolean, unsettleable: Boolean,
        captureNanos: Long, allocBytes: Long,
    ) {
        if (!isRecording) return
        val entry = featureOwners.getOrPut(type) { MutableFeatureTypeSummary(type) }
        entry.seen++
        if (captured) entry.captured++
        if (changed) entry.changed++
        if (settled) entry.settled++
        if (unsettleable) entry.unsettleable++
        entry.captureNanos += captureNanos
        entry.allocBytes += allocBytes
    }
    private fun <T> LinkedHashMap<Long, T>.putPending(frame: Long, value: T) {
        this[frame] = value
        while (size > 256) remove(keys.first())
    }
    val isActive: Boolean get() = !finished
    val isRecording: Boolean
        get() {
            if (finished) return false
            val start = firstRtNanos ?: return false
            return seen >= warmup && nanoTime() - start >= delayNanos
        }
    val instrumented = HashSet<Long>()
    private val taker = ArrayList<TakerSample>()
    fun recordTaker(sample: TakerSample) {
        if (finished) return
        taker += sample
        if (taker.size > frameCount) taker.removeAt(0)
    }

    fun accept(snapshot: ProfileSnapshot, elapsedNanos: (Long, Long) -> Long) {
        if (finished) return
        timestampPeriodNs = snapshot.gpuNanosPerTick
        droppedSpans = snapshot.droppedGpuSpans
        val gpuByFrame = LinkedHashMap<Long, MutableList<ProfileSpan>>()
        for (span in snapshot.spans) {
            if (span.domain == ProfileSpan.Domain.CPU) timings.recordCpuSpan(span)
            else gpuByFrame.getOrPut(span.frame) { ArrayList() }.add(span)
        }
        timings.trim()
        for ((id, spans) in gpuByFrame) {
            if (spans.none { it.label.name in CAPTURE_FRAME_STAGES }) continue
            val frameSettings = settings.remove(id)
            val frameAlloc = frameAllocs.remove(id)
            val rawAccel = accel.remove(id)
            val frameAccel = when {
                rawAccel != null && frameAlloc != null -> rawAccel.copy(rtAllocTotalBytes = frameAlloc)
                rawAccel != null -> rawAccel
                frameAlloc != null -> AccelCaptureStats(rtAllocTotalBytes = frameAlloc)
                else -> null
            }
            val frameTiming = timings.take(id)
            val now = nanoTime()
            val start = firstRtNanos ?: now.also { firstRtNanos = it }
            logProgress(now)
            if (now - start < delayNanos) continue
            val recorded = RecordedFrame(id, spans, frameTiming, frameSettings, frameAccel, id in instrumented, elapsedNanos)
            if (seen < warmup) {
                seen++
                continue
            }
            frames += recorded
            if (frames.size < frameCount) continue
            finish()
            return
        }
    }
}

internal data class GpuCaptureSpan(val id: Long, val parent: Long, val name: String, val startTick: String,
    val offsetNs: Long, val durationNs: Long)
internal data class GpuCaptureSettings(val width: Int, val height: Int, val bounces: Int, val samplesPerPixel: Int,
    val maxDistance: Float, val rrGuides: Boolean = false,
    val diffuseBounces: Int = 2, val neeAt: Boolean = true, val neeCandidates: Int = 5,
    val referenceMode: Boolean = false, val fixedSeed: Int? = null)
internal data class GpuCaptureFrame(val id: Long, val spans: List<GpuCaptureSpan>, val takerInstrumented: Boolean = false,
    val settings: GpuCaptureSettings? = null, val cpu: CaptureCpuFrame? = null, val accel: AccelCaptureStats? = null)
internal data class AccelCaptureStats(
    val blases: Int = 0, val stagedBytes: Long = 0L, val grownBytes: Long = 0L,
    val tlasMetadataBytes: Long = 0L,
    val terrainBlases: Int = 0, val featureBlases: Int = 0,
    val terrainInstances: Int = 0, val tlasInstances: Int = 0,
    val beTracked: Int = 0, val beVisible: Int = 0, val beStatic: Int = 0,
    val beCaptured: Int = 0, val beChanged: Int = 0, val beUnsettleable: Int = 0,
    val entTracked: Int = 0, val entExtracted: Int = 0, val entStatic: Int = 0,
    val entCaptured: Int = 0, val entChanged: Int = 0, val entUnsettleable: Int = 0,
    val staticFeatureOwners: Int = 0, val changingFeatureOwners: Int = 0,
    val staticFeatureTris: Int = 0, val changingFeatureTris: Int = 0,
    val viewerFeatureTris: Int = 0, val particleTris: Int = 0,
    val staticFeatureRebuilt: Boolean = false, val changingFeatureRebuilt: Boolean = false,
    val viewerFeatureRebuilt: Boolean = false,
    val featureGeometries: Int = 0, val dynamicRingSlots: Int = 0, val featureAllocatedBytes: Long = 0L,
    val textureUsed: Int = 0, val textureCapacity: Int = 0,
    val rtAllocTotalBytes: Long = 0L,
    val rtAllocExtractLevelBytes: Long = 0L,
    val rtAllocBeCaptureBytes: Long = 0L,
    val rtAllocEntityCaptureBytes: Long = 0L,
    val rtAllocParticleCaptureBytes: Long = 0L,
    val rtAllocFeaturePackBytes: Long = 0L,
    val rtAllocAccelBlasBytes: Long = 0L,
)
internal data class FeatureTypeSummary(
    val name: String,
    val seen: Long,
    val captured: Long,
    val changed: Long,
    val settled: Long,
    val unsettleable: Long,
    val captureNanos: Long,
    val allocBytes: Long,
)
internal data class CaptureCpuFrame(val spans: List<GpuCaptureSpan>, val frameIntervalNs: Long?)

internal class RecordedCpuFrame(val spans: List<ProfileSpan>, val frameIntervalNs: Long?) {
    fun export(): CaptureCpuFrame {
        val origin = spans.firstOrNull { it.label.name == "frame" }?.startTick
            ?: spans.minOfOrNull { it.startTick } ?: 0L
        return CaptureCpuFrame(spans.map {
            GpuCaptureSpan(it.id, it.parent, it.label.name, it.startTick.toString(),
                it.startTick - origin, it.durationNanos)
        }, frameIntervalNs)
    }
}

internal class CaptureFrameTimings {
    private val cpu = LinkedHashMap<Long, MutableList<ProfileSpan>>()
    private val intervals = LinkedHashMap<Long, Long>()

    fun recordInterval(frame: Long, nanos: Long) {
        intervals[frame] = nanos
        while (intervals.size > 256) intervals.remove(intervals.keys.first())
    }

    fun recordCpu(spans: List<ProfileSpan>) {
        for (span in spans) if (span.domain == ProfileSpan.Domain.CPU) {
            recordCpuSpan(span)
        }
        trim()
    }

    fun recordCpuSpan(span: ProfileSpan) {
        cpu.getOrPut(span.frame) { ArrayList() }.add(span)
    }

    fun trim() {
        while (cpu.size > 256) cpu.remove(cpu.keys.first())
    }

    fun take(frame: Long): RecordedCpuFrame = RecordedCpuFrame(cpu.remove(frame).orEmpty(), intervals.remove(frame))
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
    val featureBreakdown: List<FeatureTypeSummary> = emptyList(),
)

internal fun captureFrame(id: Long, spans: List<ProfileSpan>, period: Double,
    elapsedNanos: (Long, Long) -> Long = { begin, end -> ((end - begin) * period).toLong() }): GpuCaptureFrame {
    val origin = spans.firstOrNull { it.label.name == "g-frame" }?.startTick ?: spans.minOf { it.startTick }
    return GpuCaptureFrame(id, spans.map {
        GpuCaptureSpan(it.id, it.parent, it.label.name, java.lang.Long.toUnsignedString(it.startTick),
            elapsedNanos(origin, it.startTick), it.durationNanos)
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
