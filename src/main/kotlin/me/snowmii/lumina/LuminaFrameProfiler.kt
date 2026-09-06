package me.snowmii.lumina

import me.snowmii.vklib.api.ProfileLabel
import me.snowmii.vklib.api.ProfileSpan
import me.snowmii.vklib.api.Profiler
import me.snowmii.vklib.api.VulkanContextListeners
import org.slf4j.LoggerFactory
import java.util.ArrayDeque
import java.util.Locale

/** Shared render profiler. Capture stays engine-free in vk-lib; this is Minecraft lifecycle/display glue. */
object LuminaFrameProfiler {
    enum class Zone(val text: String) {
        FRAME("frame"), UPDATE("update"), EXTRACT("extract"), RENDER("render"),
        WORLD("world"), LUMINA("lumina"), BLIT("blit"), UPLOAD("upload"),
        ACCEL("accel"), ACCEL_SELECT("accel-select"), ACCEL_SYNC("accel-sync"),
        ACCEL_BLAS("accel-blas"), ACCEL_TLAS("accel-tlas"),
        GI("gi"), COMPOSITE("composite"),
        GPU_ACCEL_BLAS("g-accel-blas"), GPU_ACCEL_METADATA("g-accel-meta"), GPU_ACCEL_TLAS("g-accel-tlas"),
        GPU_GIVER("g-giver"), GPU_TAKER("g-taker"), GPU_COPY("g-copy"),
    }

    private val logger = LoggerFactory.getLogger("lumina-profiler")
    private val cpuFrames = ArrayDeque<FrameEntry>()
    private val gpuFrames = ArrayDeque<FrameEntry>()
    private val wallIntervals = ArrayDeque<Long>()
    private var lastFrameNanos = 0L
    @Volatile private var state: State? = null
    private var frame = 0L
    private var frameCpu: Profiler.Scope? = null
    private var worldCpu: Profiler.Scope? = null
    private var updateCpu: Profiler.Scope? = null
    private var extractCpu: Profiler.Scope? = null
    private var renderCpu: Profiler.Scope? = null

    fun install() {
        VulkanContextListeners.onRegistered { context ->
            val previous = state
            state = null
            frameCpu = null
            worldCpu = null
            updateCpu = null
            extractCpu = null
            renderCpu = null
            cpuFrames.clear()
            gpuFrames.clear()
            wallIntervals.clear()
            lastFrameNanos = 0L
            runCatching { previous?.profiler?.close() }
            runCatching {
                val profiler = Profiler.create(context, Profiler.Config(256))
                state = State(profiler, Zone.entries.associateWith { profiler.label(it.text) })
            }.onFailure { logger.warn("Frame profiler unavailable", it) }
        }
    }

    @JvmStatic
    fun beginFrame() {
        val now = System.nanoTime()
        if (lastFrameNanos > 0L) {
            val delta = now - lastFrameNanos
            if (delta in 500_000L..2_000_000_000L) {
                wallIntervals.addLast(delta)
                while (wallIntervals.size > 180) wallIntervals.removeFirst()
            }
        }
        lastFrameNanos = now

        val active = state ?: return
        active.profiler.beginFrame(frame++)
        val snapshot = active.profiler.snapshot()
        recordFrames(snapshot.spans())
        frameCpu = active.profiler.cpu(active.label(Zone.FRAME))
    }

    @JvmStatic
    fun endFrame() {
        frameCpu?.close()
        frameCpu = null
    }

    @JvmStatic
    fun beginUpdate() {
        updateCpu = cpu(Zone.UPDATE)
    }

    @JvmStatic
    fun endUpdate() {
        updateCpu?.close()
        updateCpu = null
    }

    @JvmStatic
    fun beginExtract() {
        extractCpu = cpu(Zone.EXTRACT)
    }

    @JvmStatic
    fun endExtract() {
        extractCpu?.close()
        extractCpu = null
    }

    @JvmStatic
    fun beginRender() {
        renderCpu = cpu(Zone.RENDER)
    }

    @JvmStatic
    fun endRender() {
        renderCpu?.close()
        renderCpu = null
    }

    @JvmStatic
    fun beginWorld() {
        val active = state ?: return
        worldCpu = active.profiler.cpu(active.label(Zone.WORLD))
    }

    @JvmStatic
    fun endWorld() {
        worldCpu?.close()
        worldCpu = null
    }

    fun cpu(zone: Zone): Profiler.Scope = state?.let { it.profiler.cpu(it.label(zone)) } ?: Profiler.Scope {}

    fun gpu(commandBuffer: org.lwjgl.vulkan.VkCommandBuffer, zone: Zone): Profiler.Scope =
        state?.let { it.profiler.gpu(commandBuffer, it.label(zone)) } ?: Profiler.Scope {}

    private var cachedDebugLines: List<String> = emptyList()
    private var lastDebugComputeNanos: Long = 0L

    fun debugLines(): List<String> {
        val now = System.nanoTime()
        if (now - lastDebugComputeNanos < 200_000_000L && cachedDebugLines.isNotEmpty()) {
            return cachedDebugLines
        }
        lastDebugComputeNanos = now
        trimCpuFrames(now)
        val completeCpuFrames = cpuFrames.map { it.spans }.filter { spans -> spans.any { it.label().name() == Zone.FRAME.text } }
        val cpuValuesList = completeCpuFrames.map(::frameValues)
        val cpu = summarizeFrames(completeCpuFrames)

        val nonZeroGpuFrames = gpuFrames.map { it.spans }.filter(List<*>::isNotEmpty)
        val gpuValuesList = nonZeroGpuFrames.map(::frameValues)
        val gpu = summarizeFrames(nonZeroGpuFrames)

        val avgWallNanos = if (wallIntervals.isNotEmpty()) wallIntervals.average().toLong() else 0L
        val peakWallNanos = if (wallIntervals.isNotEmpty()) wallIntervals.maxOrNull() ?: 0L else 0L
        val realFps = runCatching { net.minecraft.client.Minecraft.getInstance().fps }.getOrDefault(0)

        val totalCpuMeanNanos = if (cpuValuesList.isNotEmpty()) cpuValuesList.sumOf { it[Zone.FRAME.text] ?: 0L } / cpuValuesList.size else 0L
        val totalCpuPeakNanos = cpuValuesList.maxOfOrNull { it[Zone.FRAME.text] ?: 0L } ?: 0L
        val luminaCpuMeanNanos = if (cpuValuesList.isNotEmpty()) cpuValuesList.sumOf { it[Zone.LUMINA.text] ?: 0L } / cpuValuesList.size else 0L
        val luminaCpuPeakNanos = cpuValuesList.maxOfOrNull { it[Zone.LUMINA.text] ?: 0L } ?: 0L

        val displayFrameAvgMs = when {
            avgWallNanos > 0L -> avgWallNanos / 1_000_000.0
            realFps > 0 -> 1000.0 / realFps
            else -> totalCpuMeanNanos / 1_000_000.0
        }
        val displayFramePeakMs = when {
            peakWallNanos > 0L -> peakWallNanos / 1_000_000.0
            else -> maxOf(displayFrameAvgMs, totalCpuPeakNanos / 1_000_000.0)
        }
        val fpsText = when {
            realFps > 0 -> "$realFps FPS"
            displayFrameAvgMs > 0.0 -> String.format(Locale.ROOT, "%.1f FPS", 1000.0 / displayFrameAvgMs)
            else -> "- FPS"
        }

        val cpuPercent = if (totalCpuMeanNanos > 0L) ((luminaCpuMeanNanos.toDouble() / totalCpuMeanNanos) * 100.0).toInt().coerceIn(0, 100) else 0

        val gpuGiZones = listOf(Zone.GPU_TAKER, Zone.GPU_COPY)
        val gpuGiTexts = gpuGiZones.map { it.text }
        val totalGpuMeanNanos = if (gpuValuesList.isNotEmpty()) gpuValuesList.sumOf { gv -> gpuGiTexts.sumOf { gv[it] ?: 0L } } / gpuValuesList.size else 0L
        val singleFrameGpuPeakNanos = gpuValuesList.maxOfOrNull { gv -> gpuGiTexts.sumOf { gv[it] ?: 0L } } ?: 0L

        val update = cpu[Zone.UPDATE.text]
        val extract = cpu[Zone.EXTRACT.text]
        val world = cpu[Zone.WORLD.text]
        val mcMeanNanos = maxOf(0L, totalCpuMeanNanos - luminaCpuMeanNanos)
        val mcPeakNanos = cpuValuesList.maxOfOrNull { maxOf(0L, (it[Zone.FRAME.text] ?: 0L) - (it[Zone.LUMINA.text] ?: 0L)) } ?: 0L

        val accel = cpu[Zone.ACCEL.text]
        val select = cpu[Zone.ACCEL_SELECT.text]
        val sync = cpu[Zone.ACCEL_SYNC.text]
        val gi = cpu[Zone.GI.text]
        val composite = cpu[Zone.COMPOSITE.text]

        val prepDetail = if (sync != null && sync.maxFrameNanos >= 50_000L) {
            "  (select ${ms(select?.meanNanos ?: 0L)}, sync ${ms(sync.meanNanos)})"
        } else {
            "  (select ${ms(select?.meanNanos ?: 0L)})"
        }

        val asTexts = listOf(Zone.GPU_ACCEL_BLAS.text, Zone.GPU_ACCEL_TLAS.text)
        val asMeanNanos = if (gpuValuesList.isNotEmpty()) gpuValuesList.sumOf { gv -> asTexts.sumOf { gv[it] ?: 0L } } / gpuValuesList.size else 0L
        val singleFrameAsPeakNanos = gpuValuesList.maxOfOrNull { gv -> asTexts.sumOf { gv[it] ?: 0L } } ?: 0L
        val cpuBlas = cpu[Zone.ACCEL_BLAS.text]
        val hasAsBuild = singleFrameAsPeakNanos >= 50_000L || (cpuBlas != null && cpuBlas.maxFrameNanos >= 50_000L)

        val asBuildLine = if (hasAsBuild) {
            "    AS Build    : ${ms(asMeanNanos)} / ${ms(singleFrameAsPeakNanos)} ms  (BLAS ${ms(gpu[Zone.GPU_ACCEL_BLAS.text]?.meanNanos ?: 0L)}, TLAS ${ms(gpu[Zone.GPU_ACCEL_TLAS.text]?.meanNanos ?: 0L)})"
        } else {
            "    AS Build    : idle"
        }

        val lines = listOf(
            String.format(Locale.ROOT, "[Frame] %.1f / %.1f ms (%s) | Total CPU: %.1f / %.1f ms", displayFrameAvgMs, displayFramePeakMs, fpsText, totalCpuMeanNanos / 1_000_000.0, totalCpuPeakNanos / 1_000_000.0),
            String.format(Locale.ROOT, "  Lumina Cost : CPU %.1f / %.1f ms (%d%%) | GPU %.1f / %.1f ms", luminaCpuMeanNanos / 1_000_000.0, luminaCpuPeakNanos / 1_000_000.0, cpuPercent, totalGpuMeanNanos / 1_000_000.0, singleFrameGpuPeakNanos / 1_000_000.0),
            "  CPU (avg / max ms)",
            "    Minecraft   : ${ms(mcMeanNanos)} / ${ms(mcPeakNanos)} ms  (update ${ms(update?.meanNanos ?: 0L)}, extract ${ms(extract?.meanNanos ?: 0L)}, world ${ms(world?.meanNanos ?: 0L)})",
            "    Lumina RT   : ${cpuValue(cpu[Zone.LUMINA.text])} ms",
            "      Prep & AS : ${cpuValue(accel)} ms$prepDetail",
            "      GI Record : ${cpuValue(gi)} ms",
            "      Composite : ${cpuValue(composite)} ms",
            "  GPU (avg / max ms)",
            "    Total GI    : ${ms(totalGpuMeanNanos)} / ${ms(singleFrameGpuPeakNanos)} ms",
            "      Taker     : ${cpuValue(gpu[Zone.GPU_TAKER.text])} ms",
            "      Copy      : ${cpuValue(gpu[Zone.GPU_COPY.text])} ms",
            asBuildLine,
        )
        cachedDebugLines = lines
        return lines
    }

    private fun recordFrames(spans: List<ProfileSpan>) {
        if (spans.isEmpty()) return
        val now = System.nanoTime()
        var currentFrame = -1L
        var currentDomain = ProfileSpan.Domain.CPU
        var currentList = ArrayList<ProfileSpan>()
        for (i in spans.indices) {
            val span = spans[i]
            val domain = span.domain()
            val f = span.frame()
            if (currentFrame != f || currentDomain != domain) {
                if (currentList.isNotEmpty()) {
                    val target = if (currentDomain == ProfileSpan.Domain.CPU) cpuFrames else gpuFrames
                    target.addLast(FrameEntry(now, currentList))
                    currentList = ArrayList()
                }
                currentFrame = f
                currentDomain = domain
            }
            currentList.add(span)
        }
        if (currentList.isNotEmpty()) {
            val target = if (currentDomain == ProfileSpan.Domain.CPU) cpuFrames else gpuFrames
            target.addLast(FrameEntry(now, currentList))
        }
        trimFrames(now)
    }

    private fun trimCpuFrames(now: Long) = trimFrames(now)

    private fun trimFrames(now: Long) {
        val cutoff = now - 3_000_000_000L
        while (cpuFrames.peekFirst()?.timestampNanos ?: Long.MAX_VALUE < cutoff) cpuFrames.removeFirst()
        while (gpuFrames.peekFirst()?.timestampNanos ?: Long.MAX_VALUE < cutoff) gpuFrames.removeFirst()
    }

    private fun cpuValue(summary: CpuZoneSummary?): String =
        summary?.let { "${ms(it.meanNanos)} / ${ms(it.maxFrameNanos)}" } ?: "0.0 / 0.0"

    private fun ms(nanos: Long): String = String.format(Locale.ROOT, "%.1f", nanos / 1_000_000.0)

    private data class FrameEntry(val timestampNanos: Long, val spans: List<ProfileSpan>)

    private data class State(
        val profiler: Profiler,
        val labels: Map<Zone, ProfileLabel>,
    ) {
        fun label(zone: Zone): ProfileLabel = labels.getValue(zone)
    }

}

internal data class CpuZoneSummary(val meanNanos: Long, val maxFrameNanos: Long)

private fun frameValues(frame: List<ProfileSpan>): Map<String, Long> =
    frame.groupBy { it.label().name() }.mapValues { (_, spans) -> spans.sumOf(ProfileSpan::durationNanos) }

private fun summarizeFrames(frames: List<List<ProfileSpan>>): Map<String, CpuZoneSummary> {
    if (frames.isEmpty()) return emptyMap()
    val values = frames.map(::frameValues)
    val names = values.asSequence().flatMap { it.keys.asSequence() }.toSet()
    return names.associateWith { name ->
        val mean = values.sumOf { it[name] ?: 0L } / values.size
        val peak = values.maxOfOrNull { it[name] ?: 0L } ?: 0L
        CpuZoneSummary(mean, peak)
    }
}

/** Average includes zero for optional scopes; max is true peak across the sliding window. */
internal fun summarizeCpuFrames(frames: List<List<ProfileSpan>>): Map<String, CpuZoneSummary> {
    val complete = frames.filter { frame -> frame.any { it.label().name() == LuminaFrameProfiler.Zone.FRAME.text } }
    return summarizeFrames(complete)
}

internal fun summarizeGpuFrames(frames: List<List<ProfileSpan>>): Map<String, CpuZoneSummary> =
    summarizeFrames(frames.filter(List<*>::isNotEmpty))
