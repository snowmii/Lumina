package me.snowmii.lumina

import me.snowmii.vklib.api.ProfileLabel
import me.snowmii.vklib.api.ProfileSpan
import it.unimi.dsi.fastutil.objects.Object2LongMap
import it.unimi.dsi.fastutil.objects.Object2LongMaps
import me.snowmii.vklib.api.Profiler
import me.snowmii.vklib.api.VulkanContextListeners
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents
import org.slf4j.LoggerFactory
import java.util.ArrayDeque
import java.util.Locale
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.EXTDebugUtils
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDebugUtilsLabelEXT

/** Shared render profiler. Capture stays engine-free in vk-lib; this is Minecraft lifecycle/display glue. */
object LuminaFrameProfiler {
    enum class Zone(val text: String) {
        FRAME("frame"), ACQUIRE("swapchain-acquire"), UPDATE("update"), EXTRACT("extract"),
        EXTRACT_LEVEL("extract-level"), EXTRACT_GUI("extract-gui"), PROFILE_PROCESS("profile-process"),
        PROFILE_HUD("profile-hud"),
        TASKS("tasks"), RENDER("render"),
        WORLD("world"), WORLD_FEATURES("world-features"), WORLD_CHUNKS("world-chunks"), WORLD_GRAPH("world-graph"),
        WORLD_GRAPH_SETUP("world-graph-setup"),
        WORLD_PREPARE("world-prepare"), FEATURE_PREPARE("feature-prepare"), DYNAMIC_PACK("dynamic-pack"),
        GUI("gui"), SWAPCHAIN_BLIT("swapchain-blit"),
        SUBMIT("submit"), SUBMIT_WAIT("submit-wait"), PRESENT("present"), LIMITER("frame-limiter"),
        LUMINA("lumina"), BLIT("blit"), UPLOAD("upload"),
        UPLOAD_EVICT("upload-evict"), UPLOAD_SCAN("upload-scan"), UPLOAD_RECAPTURE("upload-recapture"),
        ACCEL("accel"), ACCEL_LOCK("accel-lock"), SCENE_LOCK("scene-lock"),
        ACCEL_SELECT("accel-select"), ACCEL_CANDIDATES("accel-candidates"), ACCEL_REACHABILITY("accel-reachability"), ACCEL_SYNC("accel-sync"),
        ACCEL_PLAN("accel-plan"), ACCEL_BLAS("accel-blas"), ACCEL_TLAS("accel-tlas"),
        ACCEL_COMMIT("accel-commit"), ACCEL_COMMIT_SHARED("accel-commit-shared"),
        ACCEL_RECLAIM("accel-reclaim"), ACCEL_UPLOAD("accel-upload"),
        ACCEL_TABLES("accel-tables"), ACCEL_TERRAIN("accel-terrain"),
        ACCEL_OPACITY_RECORD("accel-opacity-record"), ACCEL_BLAS_BUILD_CPU("accel-blas-build-cpu"),
        ACCEL_BLAS_REGISTER("accel-blas-register"), DLSS("dlss"),
        GI("gi"), GI_BINDINGS("gi-bindings"), GI_COMMAND("gi-command"),
        GI_DISPATCH_RECORD("gi-dispatch-record"), TAKER_READBACK("taker-readback"), TAKER_DECODE("taker-decode"),
        GI_SUBMIT("gi-submit"), GI_SKY_CPU("gi-sky-cpu"), GI_LIGHT_CATALOG("gi-light-catalog"), GI_LIGHT_SURFACES("gi-light-surfaces"), GI_LIGHT_UPLOAD("gi-light-upload"), COMPOSITE("composite"),
        GPU_FRAME("g-frame"), GPU_WORLD("g-world"), GPU_GI("g-gi"),
        GPU_LUMINA("g-lumina"), GPU_BLIT("g-scene-copy"), GPU_ACCEL("g-accel"),
        GPU_INPUT("g-input-transitions"), GPU_COMPOSITE("g-composite"),
        GPU_ACCEL_BLAS("g-accel-blas"), GPU_ACCEL_TERRAIN("g-accel-terrain"),
        GPU_ACCEL_METADATA("g-accel-meta"), GPU_ACCEL_TLAS("g-accel-tlas"),
        GPU_ACCEL_OPACITY("g-accel-opacity"), GPU_ACCEL_BUILD("g-accel-build"),
        GPU_ACCEL_UPLOAD("g-accel-upload"),
        GPU_ACCEL_BARRIER("g-accel-barrier"),
        GPU_CLEAR("g-clear"), GPU_SKY_CACHE("g-sky-cache"),
        GPU_REFLECTION("g-reflection"),
        GPU_TAKER("g-taker"), GPU_GIVER("g-giver"),
        GPU_SUN_BOUNCE("g-sun-bounce"),
        GPU_RESOLVE("g-resolve"), GPU_EXPOSURE("g-exposure"), GPU_LIGHT_LEARN("g-light-learn"),
        GPU_RR_DISOCCLUSION("g-rr-disocclusion"),
        GPU_REFLECTION_COMPOSITE("g-reflection-composite"),
        GPU_COPY("g-copy"),
    }

    private val logger = LoggerFactory.getLogger("lumina-profiler")
    private val cpuFrames = ProfileFrameWindow()
    private val gpuFrames = ProfileFrameWindow()
    private val wallIntervals = ArrayDeque<Long>()
    private var lastFrameNanos = 0L
    private val streamingScenario = java.lang.Boolean.getBoolean("lumina.profile.streamingScenario")
    private val jfrFrames = java.lang.Boolean.getBoolean("lumina.profile.jfr")
    private var frameEvent: CpuFrameEvent? = null
    @Volatile private var state: State? = null
    private var frame = 0L
    private var frameCpu: Profiler.Scope? = null
    private var worldCpu: Profiler.Scope? = null
    private var updateCpu: Profiler.Scope? = null
    private var extractCpu: Profiler.Scope? = null
    private var renderCpu: Profiler.Scope? = null
    private var frameGpu: Profiler.GpuSpan? = null
    private var worldGpu: Profiler.GpuSpan? = null
    private var pendingGpuSpans = 0L
    private var droppedGpuSpans = 0L
    private val capture = System.getProperty("lumina.profile.directory")?.let {
        PipelineCapture(java.nio.file.Path.of(it),
            Integer.getInteger("lumina.profile.frames", 600).coerceIn(1, 100_000),
            Integer.getInteger("lumina.profile.warmup", 120).coerceIn(0, 100_000))
    }

    fun install() {
        ClientLifecycleEvents.CLIENT_STOPPING.register {
            capture?.finish("Client stopped before capture completed")
        }
        VulkanContextListeners.onRegistered { context ->
            val previous = state
            state = null
            frameCpu = null
            worldCpu = null
            updateCpu = null
            extractCpu = null
            renderCpu = null
            frameGpu = null
            worldGpu = null
            pendingGpuSpans = 0L
            droppedGpuSpans = 0L
            cpuFrames.clear()
            gpuFrames.clear()
            wallIntervals.clear()
            lastFrameNanos = 0L
            cachedDebugLines = emptyList()
            lastDebugComputeNanos = 0L
            runCatching { previous?.profiler?.close() }
            runCatching {
                val profiler = Profiler.create(context, Profiler.Config(256))
                state = State(context, profiler, Zone.entries.associateWith { profiler.label(it.text) })
            }.onFailure { logger.warn("Frame profiler unavailable", it) }
        }
    }

    @JvmStatic
    fun beginFrame() {
        val now = System.nanoTime()
        ReferenceScenario.tick(now)
        if (streamingScenario && StreamingProfileScenario.tick(now)) {
            capture?.finish("Timed streaming verification finished")
            net.minecraft.client.Minecraft.getInstance().stop()
        }
        if (lastFrameNanos > 0L) {
            val delta = now - lastFrameNanos
            if (frame > 0L) capture?.recordFrameInterval(frame - 1L, delta)
            if (delta in 500_000L..2_000_000_000L) {
                wallIntervals.addLast(delta)
                while (wallIntervals.size > 180) wallIntervals.removeFirst()
            }
        }
        lastFrameNanos = now

        val active = state ?: return
        active.profiler.beginFrame(frame++)
        frameCpu = active.profiler.cpu(active.label(Zone.FRAME))
        if (jfrFrames) {
            frameEvent = CpuFrameEvent().also {
                it.frameId = frame - 1L
                it.begin()
                it.nanoTime = System.nanoTime()
            }
        }
        cpu(Zone.PROFILE_PROCESS).use {
            val snapshot = active.profiler.snapshot()
            pendingGpuSpans = snapshot.pendingGpuSpans().toLong()
            droppedGpuSpans = snapshot.droppedGpuSpans()
            recordFrames(snapshot.spans())
            capture?.accept(snapshot, active.profiler::gpuElapsedNanos)
            if (capture?.isFinished == true) {
                net.minecraft.client.Minecraft.getInstance().stop()
            }
        }
    }

    @JvmStatic
    fun beginGpuFrame() {
        val active = state ?: return
        if (frameGpu != null) return
        val commandBuffer = active.context.allocateRecordingCommandBuffer()
        frameGpu = active.profiler.gpuBegin(commandBuffer, active.label(Zone.GPU_FRAME))
        active.context.enqueueOnEngineEncoder(commandBuffer)
    }

    @JvmStatic
    fun endFrame() {
        frameCpu?.close()
        frameCpu = null
        frameEvent?.let {
            it.end()
            it.commit()
        }
        frameEvent = null
    }

    /** After the window blit/UI and immediately before the engine submits this frame. */
    @JvmStatic
    fun endGpuFrame() {
        val active = state ?: return
        val span = frameGpu ?: return
        val commandBuffer = active.context.allocateRecordingCommandBuffer()
        span.end(commandBuffer)
        active.context.enqueueOnEngineEncoder(commandBuffer)
        frameGpu = null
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
        if (frameGpu == null) beginGpuFrame()
        worldCpu = active.profiler.cpu(active.label(Zone.WORLD))
        val commandBuffer = active.context.allocateRecordingCommandBuffer()
        worldGpu = active.profiler.gpuBegin(commandBuffer, active.label(Zone.GPU_WORLD))
        active.context.enqueueOnEngineEncoder(commandBuffer)
    }

    @JvmStatic
    fun endWorld() {
        worldCpu?.close()
        worldCpu = null
        val active = state ?: return
        val span = worldGpu ?: return
        val commandBuffer = active.context.allocateRecordingCommandBuffer()
        span.end(commandBuffer)
        active.context.enqueueOnEngineEncoder(commandBuffer)
        worldGpu = null
    }

    @JvmStatic
    fun cpu(zone: Zone): Profiler.Scope = state?.let { it.profiler.cpu(it.label(zone)) } ?: Profiler.Scope {}

    internal fun currentFrameId(): Long = frame - 1
    internal fun isCapturing(): Boolean = capture?.isActive == true
    internal fun recordStreaming(value: StreamingFrameStats) = capture?.recordStreaming(currentFrameId(), value)

    internal fun finishCaptureOnWorldExit() = capture?.finishOnWorldExit()
    internal fun markTakerInstrumented(id: Long) { capture?.instrumented?.add(id) }
    internal fun isTakerInstrumented(): Boolean = capture?.instrumented?.contains(currentFrameId()) == true
    internal fun recordTaker(sample: TakerSample) { capture?.recordTaker(sample) }
    internal fun recordSettings(settings: GpuCaptureSettings) { capture?.recordSettings(currentFrameId(), settings) }

    private fun beginDebugLabel(commandBuffer: VkCommandBuffer, name: String) {
        if (commandBuffer.capabilitiesInstance.vkCmdBeginDebugUtilsLabelEXT != 0L) {
            MemoryStack.stackPush().use { stack ->
                val label = VkDebugUtilsLabelEXT.calloc(stack)
                label.sType(EXTDebugUtils.VK_STRUCTURE_TYPE_DEBUG_UTILS_LABEL_EXT)
                label.pLabelName(stack.UTF8(name))
                EXTDebugUtils.vkCmdBeginDebugUtilsLabelEXT(commandBuffer, label)
            }
        }
    }

    private fun endDebugLabel(commandBuffer: VkCommandBuffer) {
        if (commandBuffer.capabilitiesInstance.vkCmdEndDebugUtilsLabelEXT != 0L) {
            EXTDebugUtils.vkCmdEndDebugUtilsLabelEXT(commandBuffer)
        }
    }

    fun gpu(commandBuffer: VkCommandBuffer, zone: Zone): Profiler.Scope {
        beginDebugLabel(commandBuffer, zone.text)
        val scope = state?.let { it.profiler.gpu(commandBuffer, it.label(zone)) } ?: Profiler.Scope {}
        return Profiler.Scope {
            try {
                scope.close()
            } finally {
                endDebugLabel(commandBuffer)
            }
        }
    }

    fun gpu(commandBuffer: VkCommandBuffer, label: String): Profiler.Scope {
        beginDebugLabel(commandBuffer, label)
        val scope = state?.let { it.profiler.gpu(commandBuffer, it.profiler.label(label)) } ?: Profiler.Scope {}
        return Profiler.Scope {
            try {
                scope.close()
            } finally {
                endDebugLabel(commandBuffer)
            }
        }
    }

    /** Brackets frontend work on the same engine queue without submitting or waiting. */
    fun gpu(zone: Zone): Profiler.Scope {
        val active = state ?: return Profiler.Scope {}
        val begin = active.context.allocateRecordingCommandBuffer()
        val span = active.profiler.gpuBegin(begin, active.label(zone))
        active.context.enqueueOnEngineEncoder(begin)
        return Profiler.Scope {
            val end = active.context.allocateRecordingCommandBuffer()
            span.end(end)
            active.context.enqueueOnEngineEncoder(end)
        }
    }

    private var cachedDebugLines: List<String> = emptyList()
    private var lastDebugComputeNanos: Long = 0L

    fun debugLines(): List<String> {
        val now = System.nanoTime()
        if (now - lastDebugComputeNanos < 200_000_000L && cachedDebugLines.isNotEmpty()) {
            return cachedDebugLines
        }
        return cpu(Zone.PROFILE_HUD).use { refreshDebugLines(now) }
    }

    private fun refreshDebugLines(now: Long): List<String> {
        lastDebugComputeNanos = now
        trimCpuFrames(now)
        val cpuValuesList = cpuFrames.values().filter { Zone.FRAME.text in it }
        val cpu = summarizeValues(cpuValuesList)

        val latestGpuFrame = gpuFrames.latestFrameId()
        val gpuLag = latestGpuFrame?.let { (frame - 1 - it).coerceAtLeast(0) }
        val gpuValuesList = gpuFrames.values()
        val gpu = summarizeValues(gpuValuesList)
        val giFrames = gpuValuesList.filter { Zone.GPU_GI.text in it }
        val giGpu = summarizeValues(giFrames)

        val avgWallNanos = if (wallIntervals.isNotEmpty()) wallIntervals.average().toLong() else 0L
        val peakWallNanos = if (wallIntervals.isNotEmpty()) wallIntervals.maxOrNull() ?: 0L else 0L
        val realFps = runCatching { net.minecraft.client.Minecraft.getInstance().fps }.getOrDefault(0)

        val totalCpuMeanNanos = cpu[Zone.FRAME.text]?.meanNanos ?: 0L
        val totalCpuPeakNanos = cpu[Zone.FRAME.text]?.maxFrameNanos ?: 0L
        val luminaCpuMeanNanos = cpu[Zone.LUMINA.text]?.meanNanos ?: 0L
        val luminaCpuPeakNanos = cpu[Zone.LUMINA.text]?.maxFrameNanos ?: 0L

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
            displayFrameAvgMs > 0.0 -> String.format(Locale.ROOT, "%.1f FPS", 1000.0 / displayFrameAvgMs)
            else -> "- FPS"
        }

        val cpuPercent = if (totalCpuMeanNanos > 0L) ((luminaCpuMeanNanos.toDouble() / totalCpuMeanNanos) * 100.0).toInt().coerceIn(0, 100) else 0

        val totalGpuMeanNanos = if (giFrames.isNotEmpty()) giFrames.sumOf(::giGpuNanos) / giFrames.size else 0L
        val singleFrameGpuPeakNanos = giFrames.maxOfOrNull(::giGpuNanos) ?: 0L

        val update = cpu[Zone.UPDATE.text]
        val extract = cpu[Zone.EXTRACT.text]
        val tasks = cpu[Zone.TASKS.text]
        val world = cpu[Zone.WORLD.text]
        val worldFeatures = cpu[Zone.WORLD_FEATURES.text]
        val worldChunks = cpu[Zone.WORLD_CHUNKS.text]
        val worldGraph = cpu[Zone.WORLD_GRAPH.text]
        val gui = cpu[Zone.GUI.text]
        val submit = cpu[Zone.SUBMIT.text]
        val present = cpu[Zone.PRESENT.text]
        val limiter = cpu[Zone.LIMITER.text]
        val acquire = cpu[Zone.ACQUIRE.text]

        val mcMeanNanos = maxOf(0L, totalCpuMeanNanos - luminaCpuMeanNanos)
        val mcPeakNanos = cpuValuesList.maxOfOrNull {
            maxOf(0L, it.getLong(Zone.FRAME.text) - it.getLong(Zone.LUMINA.text))
        } ?: 0L

        val accel = cpu[Zone.ACCEL.text]
        val select = cpu[Zone.ACCEL_SELECT.text]
        val sync = cpu[Zone.ACCEL_SYNC.text]
        val accelPlan = cpu[Zone.ACCEL_PLAN.text]
        val accelLock = cpu[Zone.ACCEL_LOCK.text]
        val gi = cpu[Zone.GI.text]
        val bindings = cpu[Zone.GI_BINDINGS.text]
        val giCmd = cpu[Zone.GI_COMMAND.text]
        val sky = cpu[Zone.GI_SKY_CPU.text]
        val giSubmit = cpu[Zone.GI_SUBMIT.text]
        val composite = cpu[Zone.COMPOSITE.text]
        val blit = cpu[Zone.BLIT.text]

        val asMeanNanos = gpu[Zone.GPU_ACCEL.text]?.meanNanos ?: 0L
        val singleFrameAsPeakNanos = gpu[Zone.GPU_ACCEL.text]?.maxFrameNanos ?: 0L
        val cpuBlas = cpu[Zone.ACCEL_BLAS.text]
        val cpuTlas = cpu[Zone.ACCEL_TLAS.text]
        val hasAsBuild = singleFrameAsPeakNanos >= 50_000L || (cpuBlas != null && cpuBlas.maxFrameNanos >= 50_000L)

        val asBuildLine = if (hasAsBuild) {
            "    AS Build    : ${ms(asMeanNanos)} / ${ms(singleFrameAsPeakNanos)} ms  (BLAS ${ms(gpu[Zone.GPU_ACCEL_BLAS.text]?.meanNanos ?: 0L)}, TLAS ${ms(gpu[Zone.GPU_ACCEL_TLAS.text]?.meanNanos ?: 0L)})"
        } else {
            "    AS Build    : idle"
        }

        val hasWorldSub = (worldChunks?.maxFrameNanos ?: 0L) >= 50_000L ||
            (worldFeatures?.maxFrameNanos ?: 0L) >= 50_000L ||
            (worldGraph?.maxFrameNanos ?: 0L) >= 50_000L
        val worldSubLine = if (hasWorldSub) {
            "      World Sub : chunks ${ms(worldChunks?.meanNanos ?: 0L)}, entities ${ms(worldFeatures?.meanNanos ?: 0L)}, raster ${ms(worldGraph?.meanNanos ?: 0L)} ms"
        } else null

        val lockDetail = if (accelLock != null && accelLock.maxFrameNanos >= 50_000L) {
            ", lock ${ms(accelLock.meanNanos)}"
        } else ""
        val planDetail = if (accelPlan != null && accelPlan.maxFrameNanos >= 50_000L) {
            "plan ${ms(accelPlan.meanNanos)}, "
        } else ""
        val accelSubLine = "      Accel Sub : select ${ms(select?.meanNanos ?: 0L)}, sync ${ms(sync?.meanNanos ?: 0L)} (${planDetail}blas ${ms(cpuBlas?.meanNanos ?: 0L)}, tlas ${ms(cpuTlas?.meanNanos ?: 0L)})$lockDetail ms"

        val compositeCpu = if (composite != null && composite.maxFrameNanos >= 50_000L) ", comp ${ms(composite.meanNanos)}" else ""
        val luminaDetail = "  (accel ${ms(accel?.meanNanos ?: 0L)}, gi ${ms(gi?.meanNanos ?: 0L)}, blit ${ms(blit?.meanNanos ?: 0L)}$compositeCpu)"
        val mcDetail = "  (world ${ms(world?.meanNanos ?: 0L)}, gui ${ms(gui?.meanNanos ?: 0L)}, upd ${ms(update?.meanNanos ?: 0L)}, ext ${ms(extract?.meanNanos ?: 0L)}, tasks ${ms(tasks?.meanNanos ?: 0L)})"

        val hasEngineWait = (submit?.maxFrameNanos ?: 0L) >= 50_000L ||
            (present?.maxFrameNanos ?: 0L) >= 50_000L ||
            (acquire?.maxFrameNanos ?: 0L) >= 50_000L ||
            (limiter?.maxFrameNanos ?: 0L) >= 50_000L
        val engineWaitLine = if (hasEngineWait) {
            "    Engine/Wait : submit ${ms(submit?.meanNanos ?: 0L)}, present ${ms(present?.meanNanos ?: 0L)}, acquire ${ms(acquire?.meanNanos ?: 0L)}, limiter ${ms(limiter?.meanNanos ?: 0L)} ms"
        } else null

        val lines = mutableListOf<String>()
        lines.add(
            String.format(
                Locale.ROOT, "[Frame] %.1f / %.1f ms (%s) | Total CPU: %.1f / %.1f ms",
                displayFrameAvgMs, displayFramePeakMs, fpsText,
                totalCpuMeanNanos / 1_000_000.0, totalCpuPeakNanos / 1_000_000.0,
            )
        )
        lines.add(
            String.format(
                Locale.ROOT, "  Lumina Cost : CPU %.1f / %.1f ms (%d%%) | GPU %s ms",
                luminaCpuMeanNanos / 1_000_000.0, luminaCpuPeakNanos / 1_000_000.0,
                cpuPercent, cpuValue(gpu[Zone.GPU_LUMINA.text]),
            )
        )
        lines.add("  CPU work (3s avg / max ms)")
        lines.add("    Minecraft   : ${ms(mcMeanNanos)} / ${ms(mcPeakNanos)} ms$mcDetail")
        if (worldSubLine != null) lines.add(worldSubLine)
        lines.add("    Lumina RT   : ${cpuValue(cpu[Zone.LUMINA.text])} ms$luminaDetail")
        lines.add(accelSubLine)
        lines.add("    GI CPU      : bind ${cpuValue(bindings)}, cmd ${cpuValue(giCmd)}, submit ${cpuValue(giSubmit)}, sky ${cpuValue(sky)} ms | skips ${me.snowmii.lumina.engine.gi.HardwareGiverTakerGi.deferredFrames}")
        if (engineWaitLine != null) lines.add(engineWaitLine)
        lines.add("  GPU elapsed (3s avg / max ms; nested scopes overlap)")
        lines.add("    Samples ${gpuValuesList.size} | lag ${gpuLag ?: "-"} frames | pending $pendingGpuSpans | dropped $droppedGpuSpans")
        lines.add("    Whole frame : ${cpuValue(gpu[Zone.GPU_FRAME.text])} ms  (raster ${ms(gpu[Zone.GPU_WORLD.text]?.meanNanos ?: 0L)}, copy ${ms(gpu[Zone.GPU_BLIT.text]?.meanNanos ?: 0L)})")
        lines.add("    Total GI    : ${ms(totalGpuMeanNanos)} / ${ms(singleFrameGpuPeakNanos)} ms")
        lines.add("      Reflection: ${cpuValue(giGpu[Zone.GPU_REFLECTION.text])} ms")
        lines.add("      IndirectGI: ${cpuValue(giGpu[Zone.GPU_TAKER.text])} ms")
        lines.add("      Direct Sun: ${cpuValue(giGpu[Zone.GPU_GIVER.text])} ms")
        lines.add("      Resolve   : ${cpuValue(giGpu[Zone.GPU_RESOLVE.text])} ms")
        lines.add("      Misc GI   : sky ${ms(giGpu[Zone.GPU_SKY_CACHE.text]?.meanNanos ?: 0L)}, exp ${ms(giGpu[Zone.GPU_EXPOSURE.text]?.meanNanos ?: 0L)}, comp ${ms(giGpu[Zone.GPU_REFLECTION_COMPOSITE.text]?.meanNanos ?: 0L)}, copy ${ms(giGpu[Zone.GPU_COPY.text]?.meanNanos ?: 0L)} ms")
        lines.add(asBuildLine)

        val dlssTotal = gpu["g-dlss-total"]
        if (dlssTotal != null && dlssTotal.maxFrameNanos > 0L) {
            val dlssRr = gpu["g-dlss-rr"]
            val dlssSr = gpu["g-dlss-sr"]
            val evalDetail = when {
                dlssRr != null && dlssRr.maxFrameNanos > 0L -> "RR ${cpuValue(dlssRr)} ms"
                dlssSr != null && dlssSr.maxFrameNanos > 0L -> "SR ${cpuValue(dlssSr)} ms"
                else -> null
            }
            lines.add("    DLSS total  : ${cpuValue(dlssTotal)} ms" + if (evalDetail != null) "  ($evalDetail)" else "")
        }

        val compositeGpu = gpu[Zone.GPU_COMPOSITE.text]
        if (compositeGpu != null && compositeGpu.maxFrameNanos > 0L) {
            lines.add("    Composite   : ${cpuValue(compositeGpu)} ms")
        }

        cachedDebugLines = lines + listOfNotNull(capture?.let { "  Capture: ${it.status()}" })
        return cachedDebugLines
    }

    private fun recordFrames(spans: List<ProfileSpan>) {
        if (spans.isEmpty()) return
        val now = System.nanoTime()
        for (span in spans) {
            if (span.domain() == ProfileSpan.Domain.GPU && span.label().name() == Zone.GPU_ACCEL_TERRAIN.text) {
                me.snowmii.lumina.engine.accel.HardwareRayAcceleration.recordGpuBuild(span.frame(), span.durationNanos())
            }
            if (span.domain() == ProfileSpan.Domain.GPU) ReferenceScenario.recordGpu(span.label().name(), span.durationNanos())
            val target = if (span.domain() == ProfileSpan.Domain.CPU) cpuFrames else gpuFrames
            target.add(span, now)
        }
        trimFrames(now)
    }

    private fun trimCpuFrames(now: Long) = trimFrames(now)

    private fun trimFrames(now: Long) {
        cpuFrames.trim(now)
        gpuFrames.trim(now)
    }

    private fun cpuValue(summary: CpuZoneSummary?): String =
        summary?.let { "${ms(it.meanNanos)} / ${ms(it.maxFrameNanos)}" } ?: "- / -"

    private fun ms(nanos: Long): String = profilerMilliseconds(nanos)

    private data class State(
        val context: me.snowmii.vklib.api.VulkanContext,
        val profiler: Profiler,
        val labels: Map<Zone, ProfileLabel>,
    ) {
        fun label(zone: Zone): ProfileLabel = labels.getValue(zone)
    }

}

internal data class CpuZoneSummary(val meanNanos: Long, val maxFrameNanos: Long)

/** Fixed millisecond precision for nonnegative durations, without constructing a Formatter per HUD value. */
internal fun profilerMilliseconds(nanos: Long): String {
    val micros = nanos / 1_000L + if (nanos % 1_000L >= 500L) 1L else 0L
    return "${micros / 1_000L}.${(micros % 1_000L).toString().padStart(3, '0')}"
}

/** One entry per frame even when a poll interleaves IDs or delivers only part of a CPU frame. */
internal class ProfileFrameWindow {
    private class Entry(val timestampNanos: Long) {
        val spans = ArrayList<ProfileSpan>()
        val values = Object2LongOpenHashMap<String>()
    }
    private val frames = LinkedHashMap<Long, Entry>()

    fun add(span: ProfileSpan, now: Long) {
        val entry = frames.getOrPut(span.frame()) { Entry(now) }
        entry.spans.add(span)
        entry.values.addTo(span.label().name(), span.durationNanos())
    }

    fun spans(): List<List<ProfileSpan>> = frames.values.map { it.spans }
    // Render-thread views: each newly delivered span is aggregated once, including late children.
    fun values(): List<Object2LongMap<String>> = frames.values.map { it.values }
    fun latestFrameId(): Long? = frames.keys.maxOrNull()
    fun clear() = frames.clear()
    fun trim(now: Long) {
        // Insertion order is first-observed time, even when frame IDs arrive out of order.
        val entries = frames.entries.iterator()
        while (entries.hasNext()) {
            if (entries.next().value.timestampNanos >= now - 3_000_000_000L) break
            entries.remove()
        }
    }
}

internal fun giGpuNanos(frame: Map<String, Long>): Long = frame[LuminaFrameProfiler.Zone.GPU_GI.text] ?: 0L

private fun frameValues(frame: List<ProfileSpan>): Object2LongMap<String> {
    val map = Object2LongOpenHashMap<String>(frame.size)
    map.defaultReturnValue(0L)
    for (span in frame) {
        map.addTo(span.label().name(), span.durationNanos())
    }
    return map
}

private fun summarizeValues(values: List<Object2LongMap<String>>): Map<String, CpuZoneSummary> {
    if (values.isEmpty()) return emptyMap()
    val sums = Object2LongOpenHashMap<String>()
    val peaks = Object2LongOpenHashMap<String>()
    for (frame in values) {
        val entries = Object2LongMaps.fastIterator(frame)
        while (entries.hasNext()) {
            val entry = entries.next()
            val name = entry.key
            val nanos = entry.longValue
            sums.addTo(name, nanos)
            if (nanos > peaks.getLong(name)) peaks.put(name, nanos)
        }
    }
    val result = HashMap<String, CpuZoneSummary>(sums.size)
    for (entry in sums.object2LongEntrySet()) {
        // Optional scopes still include absent frames as zero in the denominator.
        result[entry.key] = CpuZoneSummary(entry.longValue / values.size, peaks.getLong(entry.key))
    }
    return result
}

private fun summarizeFrames(frames: List<List<ProfileSpan>>): Map<String, CpuZoneSummary> =
    summarizeValues(frames.map(::frameValues))

/** Average includes zero for optional scopes; max is true peak across the sliding window. */
internal fun summarizeCpuFrames(frames: List<List<ProfileSpan>>): Map<String, CpuZoneSummary> {
    val complete = frames.filter { frame -> frame.any { it.label().name() == LuminaFrameProfiler.Zone.FRAME.text } }
    return summarizeFrames(complete)
}

internal fun summarizeGpuFrames(frames: List<List<ProfileSpan>>): Map<String, CpuZoneSummary> =
    summarizeFrames(frames.filter(List<*>::isNotEmpty))
