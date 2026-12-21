package me.snowmii.lumina.debug

import com.mojang.blaze3d.platform.InputConstants
import me.snowmii.lumina.ui.LuminaUi
import me.snowmii.lumina.vk.debug.Profiler.ProfileSnapshot
import me.snowmii.lumina.vk.debug.Profiler.ProfileSpan
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper
import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.TimeUnit

private const val DEFAULT_CAPTURE_DELAY_SECONDS = 5L
private const val MAX_CAPTURE_DELAY_SECONDS = 3600L
private const val CAPTURE_PROGRESS_SECONDS = 5L
internal const val MAX_CAPTURE_FRAMES = 100_000
internal val CAPTURE_DIRECTORY_FORMAT: java.time.format.DateTimeFormatter =
    java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
private val CAPTURE_FRAME_STAGES = setOf("g-world", "g-gi")

internal class PipelineCapture(
    private val directory: Path,
    private val frameCount: Int,
    private val warmup: Int,
    private val joins: Int = 1,
    private val delayNanos: Long = TimeUnit.SECONDS.toNanos(
        java.lang.Long.getLong("lumina.profile.delaySeconds", DEFAULT_CAPTURE_DELAY_SECONDS)
            .coerceIn(0L, MAX_CAPTURE_DELAY_SECONDS),
    ),
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private val logger = LoggerFactory.getLogger("lumina-profiler")
    private val frames = ArrayList<RecordedFrame>(frameCount)
    private var seen = 0
    private var finished = false
    private var firstRtNanos: Long? = null
    private var timestampPeriodNs = 0.0
    private var droppedSpans = 0L

    @Volatile
    private var exportStatus: String? = null
    private var exportThread: Thread? = null
    private var lastProgressNanos: Long? = null
    private val settings = LinkedHashMap<Long, GpuCaptureSettings>()
    private val accel = LinkedHashMap<Long, AccelCaptureStats>()
    private val frameAllocs = LinkedHashMap<Long, Long>()
    private val timings = CaptureFrameTimings()

    private class RecordedFrame(
        val id: Long, val gpu: List<ProfileSpan>, val cpu: RecordedCpuFrame,
        val settings: GpuCaptureSettings?, val accel: AccelCaptureStats?,
        val elapsedNanos: (Long, Long) -> Long,
    ) {
        fun export(): GpuCaptureFrame =
            GpuCaptureFrame(id, captureGpuSpans(gpu, elapsedNanos), settings, cpu.export(), accel)
    }

    init {
        logger.info(
            "GPU capture armed: {} frames after {}s delay and {} warmup frames; output: {}",
            frameCount, TimeUnit.NANOSECONDS.toSeconds(delayNanos), warmup, directory.toAbsolutePath(),
        )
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

    var joinsDone = 1
        private set

    /** Set once this join's share of the frames is recorded; the profiler then leaves and joins again. */
    var rejoinRequested = false
        private set

    fun finishOnWorldExit() {
        if (rejoinRequested) return
        if (firstRtNanos != null) finish("World left before capture completed")
    }

    fun rejoined() {
        rejoinRequested = false
        joinsDone++
        logger.info("GPU capture: join {} starts at recorded frame {}", joinsDone, frames.size)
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
                val report = GpuCaptureReport(
                    capturedAt, timestampPeriodNs, droppedSpans, warmup,
                    frames.map { it.export() },
                    complete = complete, requestedFrames = frameCount, completionReason = completionReason,
                )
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
            if (seen < warmup) {
                seen++
                continue
            }
            if (rejoinRequested) continue
            frames += RecordedFrame(id, spans, frameTiming, frameSettings, frameAccel, elapsedNanos)
            if (joinsDone < joins && frames.size >= frameCount.toLong() * joinsDone / joins) {
                rejoinRequested = true
                continue
            }
            if (frames.size < frameCount) continue
            finish()
            return
        }
    }
}

internal data class GpuCaptureSpan(
    val id: Long, val parent: Long, val name: String, val startTick: String,
    val offsetNs: Long, val durationNs: Long,
)

internal data class GpuCaptureSettings(
    val width: Int, val height: Int, val bounces: Int, val samplesPerPixel: Int,
    val maxDistance: Float, val rrGuides: Boolean = false,
    val diffuseBounces: Int = 2, val neeAt: Boolean = true,
    val referenceMode: Boolean = false, val fixedSeed: Int? = null,
)

internal data class GpuCaptureFrame(
    val id: Long, val spans: List<GpuCaptureSpan>,
    val settings: GpuCaptureSettings? = null, val cpu: CaptureCpuFrame? = null, val accel: AccelCaptureStats? = null,
)

internal data class AccelCaptureStats(
    val blases: Int = 0, val stagedBytes: Long = 0L, val grownBytes: Long = 0L,
    val tlasMetadataBytes: Long = 0L,
    val terrainBlases: Int = 0, val featureBlases: Int = 0,
    val terrainInstances: Int = 0, val tlasInstances: Int = 0,
    val worldFeatureTris: Int = 0, val viewerFeatureTris: Int = 0,
    val textureUsed: Int = 0, val textureCapacity: Int = 0,
    val rtAllocTotalBytes: Long = 0L,
    val rtAllocExtractLevelBytes: Long = 0L,
    val rtAllocGuiBytes: Long = 0L,
    val rtAllocWorldBytes: Long = 0L,
    val rtAllocBeCaptureBytes: Long = 0L,
    val rtAllocEntityCaptureBytes: Long = 0L,
    val rtAllocParticleCaptureBytes: Long = 0L,
    val rtAllocFeaturePackBytes: Long = 0L,
    val rtAllocAccelBlasBytes: Long = 0L,
    val rtAllocGiBytes: Long = 0L,
    val rtAllocUploadBytes: Long = 0L,
)

internal data class CaptureCpuFrame(val spans: List<GpuCaptureSpan>, val frameIntervalNs: Long?)

internal class RecordedCpuFrame(val spans: List<ProfileSpan>, val frameIntervalNs: Long?) {
    fun export(): CaptureCpuFrame {
        val origin = spans.firstOrNull { it.label.name == "frame" }?.startTick
            ?: spans.minOfOrNull { it.startTick } ?: 0L
        return CaptureCpuFrame(
            spans.map {
                GpuCaptureSpan(
                    it.id, it.parent, it.label.name, it.startTick.toString(),
                    it.startTick - origin, it.durationNanos,
                )
            },
            frameIntervalNs,
        )
    }
}

internal class CaptureFrameTimings {
    private val cpu = LinkedHashMap<Long, MutableList<ProfileSpan>>()
    private val intervals = LinkedHashMap<Long, Long>()

    fun recordInterval(frame: Long, nanos: Long) {
        intervals[frame] = nanos
        while (intervals.size > 256) intervals.remove(intervals.keys.first())
    }

    fun recordCpuSpan(span: ProfileSpan) {
        cpu.getOrPut(span.frame) { ArrayList() }.add(span)
    }

    fun trim() {
        while (cpu.size > 256) cpu.remove(cpu.keys.first())
    }

    fun take(frame: Long): RecordedCpuFrame = RecordedCpuFrame(cpu.remove(frame).orEmpty(), intervals.remove(frame))
}

internal data class GpuCaptureReport(
    val capturedAt: String, val timestampPeriodNs: Double,
    val droppedSpans: Long, val warmupFrames: Int, val frames: List<GpuCaptureFrame>,
    val measurement: String = "Vulkan TOP_OF_PIPE to BOTTOM_OF_PIPE; elapsed intervals include waits and overlap. " +
        "Nanoseconds are units, not guaranteed 1 ns precision. World frames include startup before GI is ready.",
    val complete: Boolean = true,
    val requestedFrames: Int = frames.size,
    val completionReason: String? = null,
)

internal fun captureGpuSpans(spans: List<ProfileSpan>, elapsedNanos: (Long, Long) -> Long): List<GpuCaptureSpan> {
    val origin = spans.firstOrNull { it.label.name == "g-frame" }?.startTick ?: spans.minOf { it.startTick }
    return spans.map {
        GpuCaptureSpan(
            it.id, it.parent, it.label.name, java.lang.Long.toUnsignedString(it.startTick),
            elapsedNanos(origin, it.startTick), it.durationNanos,
        )
    }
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
            name.substringBefore(".").substringBefore("-cpu")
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
    Files.writeString(directory.resolve("$basename.csv"), captureSpanCsv(report.frames, cpu = false))
    Files.writeString(directory.resolve("$basename-cpu.csv"), captureSpanCsv(report.frames, cpu = true))
    val template = requireNotNull(PipelineCapture::class.java.getResourceAsStream("/assets/lumina/profiler.html"))
        .bufferedReader().use { it.readText() }
    return Files.writeString(directory.resolve("$basename.html"), template.replace("/*CAPTURE_DATA*/null", json))
}

private fun captureSpanCsv(frames: List<GpuCaptureFrame>, cpu: Boolean): String = buildString {
    appendLine("frame,span,parent,stage,offset_ns,duration_ns")
    for (frame in frames) {
        val spans = if (cpu) {
            frame.cpu?.frameIntervalNs?.let { appendLine("${frame.id},0,0,frame-interval,0,$it") }
            frame.cpu?.spans.orEmpty()
        } else {
            frame.spans
        }
        for (span in spans) {
            appendLine("${frame.id},${span.id},${span.parent},${span.name},${span.offsetNs},${span.durationNs}")
        }
    }
}

internal object CaptureController {
    @Volatile
    private var capture: PipelineCapture? = System.getProperty("lumina.profile.directory")?.let {
        PipelineCapture(
            Path.of(it),
            Integer.getInteger("lumina.profile.frames", 600).coerceIn(1, MAX_CAPTURE_FRAMES),
            Integer.getInteger("lumina.profile.warmup", 120).coerceIn(0, MAX_CAPTURE_FRAMES),
            BenchmarkRunner.joinServers.size.coerceAtLeast(1),
        )
    }

    val isActive: Boolean get() = capture?.isActive == true
    val isRecording: Boolean get() = capture?.isRecording == true
    val isFinished: Boolean get() = capture?.isFinished == true

    fun status(): String? = capture?.status()

    fun toggle(profilerAvailable: Boolean): String {
        val running = capture?.takeIf { it.isActive }
        if (running != null) {
            running.finish("Stopped by user")
            capture = null
            return "Profile capture stopped, saving"
        }
        if (!profilerAvailable) return "Profiler unavailable"
        val directory = Minecraft.getInstance().gameDirectory.toPath()
            .resolve("profiles")
            .resolve(java.time.LocalDateTime.now().format(CAPTURE_DIRECTORY_FORMAT))
        capture = PipelineCapture(directory, MAX_CAPTURE_FRAMES, warmup = 0, delayNanos = 0L)
        return "Profile capture started"
    }

    fun finish(reason: String) {
        capture?.finish(reason)
    }

    fun finishOnStop() {
        capture?.finish("Client stopped before capture completed")
    }

    fun finishOnWorldExit() {
        capture?.finishOnWorldExit()
    }

    fun clear() {
        capture = null
    }

    fun recordFrameInterval(frame: Long, nanos: Long) {
        capture?.recordFrameInterval(frame, nanos)
    }

    fun recordSettings(frame: Long, settings: GpuCaptureSettings) {
        capture?.recordSettings(frame, settings)
    }

    fun recordAccel(frame: Long, stats: AccelCaptureStats) {
        capture?.recordAccel(frame, stats)
    }

    fun recordFrameAlloc(frame: Long, bytes: Long) {
        capture?.recordFrameAlloc(frame, bytes)
    }

    fun accept(snapshot: ProfileSnapshot, elapsedNanos: (Long, Long) -> Long) {
        capture?.accept(snapshot, elapsedNanos)
    }

    fun pendingRejoin(): PipelineCapture? = capture?.takeIf { it.rejoinRequested }
}

internal object CaptureKey {
    private val key = KeyMapping(
        "key.lumina.capture", InputConstants.KEY_F8, LuminaUi.KEY_CATEGORY,
    )

    fun install() {
        KeyMappingHelper.registerKeyMapping(key)
        ClientTickEvents.END_CLIENT_TICK.register { minecraft ->
            while (key.consumeClick()) {
                minecraft.player?.sendSystemMessage(Component.literal(FrameInstrumentation.toggleCapture()))
            }
        }
    }
}
