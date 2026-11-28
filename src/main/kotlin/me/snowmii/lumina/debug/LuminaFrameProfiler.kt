package me.snowmii.lumina.debug

import com.sun.management.ThreadMXBean
import it.unimi.dsi.fastutil.objects.Object2LongMap
import it.unimi.dsi.fastutil.objects.Object2LongMaps
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap
import me.snowmii.lumina.vk.GpuBreadcrumbs
import me.snowmii.lumina.vk.Profiler
import me.snowmii.lumina.vk.Profiler.ProfileLabel
import me.snowmii.lumina.vk.Profiler.ProfileSpan
import me.snowmii.lumina.vk.VulkanContext
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents
import org.lwjgl.vulkan.VkCommandBuffer
import org.slf4j.LoggerFactory
import java.lang.management.ManagementFactory
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future
import me.snowmii.lumina.Lumina

object LuminaFrameProfiler {
    enum class Zone(val text: String) {
        FRAME("frame"), ACQUIRE("swapchain-acquire"), UPDATE("update"), EXTRACT("extract"),
        EXTRACT_LEVEL("extract-level"), EXTRACT_GUI("extract-gui"), PROFILE_PROCESS("profile-process"),
        PROFILE_HUD("profile-hud"),
        CLIENT_TICK("client-tick"), TICK_PICK("tick-pick"), MEMORY_SNAPSHOT("memory-snapshot"),
        TASKS("tasks"), RENDER("render"),
        WORLD("world"), WORLD_FEATURES("world-features"), WORLD_CHUNKS("world-chunks"), WORLD_GRAPH("world-graph"),
        WORLD_GRAPH_SETUP("world-graph-setup"),
        WORLD_PREPARE("world-prepare"), FEATURE_PREPARE("feature-prepare"),
        GUI("gui"), SWAPCHAIN_BLIT("swapchain-blit"),
        SUBMIT("submit"), SUBMIT_WAIT("submit-wait"), PRESENT("present"), LIMITER("frame-limiter"),
        SUBMIT_QUEUE("submit-queue"), SUBMIT_POOL_RESET("submit-pool-reset"),
        SUBMIT_RETIRE("submit-retire"), SUBMIT_TRANSIENT("submit-transient"),
        LUMINA("lumina"), BLIT("blit"), UPLOAD("upload"),
        ACCEL("accel"), ACCEL_FEATURES("accel-features"), ACCEL_BLAS("accel-blas"), ACCEL_TLAS("accel-tlas"), ACCEL_GROW("accel-grow"),
        BLOCK_ENTITY_CAPTURE("blockentity-capture"),
        ENTITY_CAPTURE("entity-capture"),
        PARTICLE_CAPTURE("particle-capture"),
        ACCEL_RECLAIM("accel-reclaim"), DLSS("dlss"),
        GI("gi"), GI_BINDINGS("gi-bindings"), GI_COMMAND("gi-command"),
        GI_DISPATCH_RECORD("gi-dispatch-record"), TAKER_READBACK("taker-readback"), TAKER_DECODE("taker-decode"),
        GI_SUBMIT("gi-submit"), COMPOSITE("composite"),
        GPU_FRAME("g-frame"), GPU_WORLD("g-world"), GPU_GI("g-gi"),
        GPU_LUMINA("g-lumina"), GPU_BLIT("g-scene-copy"), GPU_ACCEL("g-accel"),
        GPU_INPUT("g-input-transitions"), GPU_COMPOSITE("g-composite"),
        GPU_ACCEL_BLAS("g-accel-blas"), GPU_ACCEL_METADATA("g-accel-meta"), GPU_ACCEL_TLAS("g-accel-tlas"),
        GPU_ACCEL_UPLOAD("g-accel-upload"),
        GPU_SKY_CACHE("g-sky-cache"),
        GPU_GI_PREP("g-gi-prep"),
        GPU_TAKER("g-taker"), GPU_TAKER_NEE("g-taker-nee"), GPU_EXPOSURE("g-exposure"), GPU_NEE_AT("g-nee-at"),
        GPU_COPY("g-copy"),
    }

    private val logger = LoggerFactory.getLogger("lumina-profiler")
    private const val BYTES_PER_KIB = 1024L
    private const val HUD_REFRESH_NANOS = 200_000_000L
    private const val HUD_OBSERVATION_NANOS = 1_000_000_000L
    private const val HUD_HISTORY_NANOS = 3_000_000_000L
    private val hudWorker = Executors.newSingleThreadExecutor { work ->
        Thread.ofPlatform().daemon().name("Lumina profiler HUD").unstarted(work)
    }
    private val threadAllocBean: ThreadMXBean? = (ManagementFactory.getThreadMXBean() as? ThreadMXBean)
        ?.takeIf { it.isThreadAllocatedMemorySupported && it.isThreadAllocatedMemoryEnabled }
    private var hud: Hud? = null
    private var measuringThisFrame = false
    private var hudThisFrame = false
    private var observingThisFrame = false
    private var frameAllocStart = 0L
    private var worldAllocStart = -1L
    private var frameAllocExtractLevel = 0L
    private var frameAllocBeCapture = 0L
    private var frameAllocEntityCapture = 0L
    private var frameAllocParticleCapture = 0L
    private var frameAllocFeaturePack = 0L
    private var frameAllocAccelBlas = 0L
    private var frameAllocGui = 0L
    private var frameAllocGi = 0L
    private var frameAllocUpload = 0L
    private var frameAllocWorld = 0L
    private var frameAccelStats: AccelCaptureStats? = null
    private class AllocSample(
        val timestampNanos: Long,
        val frameId: Long,
        val bytes: Long,
        val extBytes: Long,
        val guiBytes: Long,
        val worldBytes: Long,
        val beBytes: Long,
        val entBytes: Long,
        val partBytes: Long,
        val packBytes: Long,
        val blasBytes: Long,
        val giBytes: Long,
        val sectBytes: Long,
        val stats: AccelCaptureStats?,
    )
    private val noopScope = Profiler.Scope {}

    private class AllocScope(private val slot: Int) : Profiler.Scope {
        private var delegate: Profiler.Scope = noopScope
        private var startAlloc = 0L

        fun enter(inner: Profiler.Scope): Profiler.Scope {
            delegate = inner
            startAlloc = allocatedBytes()
            return this
        }

        override fun close() {
            val inner = delegate
            delegate = noopScope
            try {
                inner.close()
            } finally {
                val delta = (allocatedBytes() - startAlloc).coerceAtLeast(0L)
                when (slot) {
                    0 -> frameAllocExtractLevel += delta
                    1 -> frameAllocBeCapture += delta
                    2 -> frameAllocEntityCapture += delta
                    3 -> frameAllocParticleCapture += delta
                    4 -> frameAllocFeaturePack += delta
                    5 -> frameAllocAccelBlas += delta
                    6 -> frameAllocGui += delta
                    7 -> frameAllocGi += delta
                    8 -> frameAllocUpload += delta
                }
            }
        }
    }

    private val allocScopes = Array(9) { AllocScope(it) }
    private var lastFrameNanos = 0L
    private val streamingScenario = java.lang.Boolean.getBoolean("lumina.profile.streamingScenario")
    private val jfrFrames = java.lang.Boolean.getBoolean("lumina.profile.jfr")
    private val featureOwnerProfiling = java.lang.Boolean.getBoolean("lumina.profile.featureOwners")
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
    private val capture = System.getProperty("lumina.profile.directory")?.let {
        PipelineCapture(java.nio.file.Path.of(it),
            Integer.getInteger("lumina.profile.frames", 600).coerceIn(1, 100_000),
            Integer.getInteger("lumina.profile.warmup", 120).coerceIn(0, 100_000))
    }

    fun install() {
        ClientLifecycleEvents.CLIENT_STOPPING.register {
            capture?.finish("Client stopped before capture completed")
        }
        VulkanContext.onRegistered { context ->
            close()
            runCatching {
                val profiler = Profiler.create(context, Profiler.Config(1024))
                state = State(context, profiler, Zone.entries.associateWith { profiler.label(it.text) })
            }.onFailure { logger.warn("Frame profiler unavailable", it) }
        }
    }

    fun close() {
        val previous = state
        state = null
        frameCpu = null
        worldCpu = null
        updateCpu = null
        extractCpu = null
        renderCpu = null
        frameGpu = null
        worldGpu = null
        hud = null
        frameAccelStats = null
        worldAllocStart = -1L
        measuringThisFrame = false
        hudThisFrame = false
        observingThisFrame = false
        lastFrameNanos = 0L
        runCatching { previous?.profiler?.close() }
    }

    @JvmStatic
    fun beginFrame() {
        val now = System.nanoTime()
        ReferenceScenario.tick(now)
        if (streamingScenario && StreamingProfileScenario.tick(now)) {
            capture?.finish("Timed streaming verification finished")
            net.minecraft.client.Minecraft.getInstance().stop()
        }
        val interval = if (lastFrameNanos > 0L) now - lastFrameNanos else 0L
        if (interval > 0L && frame > 0L) capture?.recordFrameInterval(frame - 1L, interval)
        lastFrameNanos = now

        val active = state ?: return
        if (capture?.isFinished == true) {
            net.minecraft.client.Minecraft.getInstance().stop()
            return
        }
        val activeHud = hud?.takeIf { it.isObserved(now) }
        hud = activeHud
        hudThisFrame = activeHud != null
        observingThisFrame = capture?.isActive == true || hudThisFrame
        measuringThisFrame = observingThisFrame || ReferenceScenario.active || jfrFrames
        val frameId = frame++
        if (!measuringThisFrame) return
        if (observingThisFrame) {
            frameAllocExtractLevel = 0L
            frameAllocBeCapture = 0L
            frameAllocEntityCapture = 0L
            frameAllocParticleCapture = 0L
            frameAllocFeaturePack = 0L
            frameAllocAccelBlas = 0L
            frameAllocGui = 0L
            frameAllocGi = 0L
            frameAllocUpload = 0L
            frameAllocWorld = 0L
            worldAllocStart = -1L
            frameAccelStats = null
            frameAllocStart = allocatedBytes()
        }
        active.profiler.advanceFrame(frameId)
        frameCpu = active.profiler.cpu(active.label(Zone.FRAME))
        if (jfrFrames) {
            frameEvent = CpuFrameEvent().also {
                it.frameId = frame - 1L
                it.begin()
                it.nanoTime = System.nanoTime()
            }
        }
        cpu(Zone.PROFILE_PROCESS).use {
            val snapshot = active.profiler.collect()
            if (ReferenceScenario.active) {
                for (span in snapshot.spans) {
                    if (span.domain == ProfileSpan.Domain.GPU) ReferenceScenario.recordGpu(span.label.name, span.durationNanos)
                }
            }
            activeHud?.record(now, frameId, interval, snapshot)
            capture?.accept(snapshot, active.gpuElapsedNanos)
            if (capture?.isFinished == true) {
                net.minecraft.client.Minecraft.getInstance().stop()
            }
        }
    }

    @JvmStatic
    fun beginGpuFrame() {
        if (!measuringThisFrame) return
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
        if (observingThisFrame && frame > 0L) {
            val frameId = currentFrameId()
            val totalAlloc = (allocatedBytes() - frameAllocStart).coerceAtLeast(0L)
            capture?.recordFrameAlloc(frameId, totalAlloc)
            val activeHud = hud
            if (hudThisFrame && activeHud != null) {
                activeHud.frameAllocation =
                    AllocSample(
                        timestampNanos = lastFrameNanos,
                        frameId = frameId,
                        bytes = totalAlloc,
                        extBytes = frameAllocExtractLevel,
                        guiBytes = frameAllocGui,
                        worldBytes = frameAllocWorld,
                        beBytes = frameAllocBeCapture,
                        entBytes = frameAllocEntityCapture,
                        partBytes = frameAllocParticleCapture,
                        packBytes = frameAllocFeaturePack,
                        blasBytes = frameAllocAccelBlas,
                        giBytes = frameAllocGi,
                        sectBytes = frameAllocUpload,
                        stats = frameAccelStats,
                    )
            }
        }
        frameEvent?.let {
            it.end()
            it.commit()
        }
        frameEvent = null
    }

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
        if (!measuringThisFrame) return
        val active = state ?: return
        if (frameGpu == null) beginGpuFrame()
        if (observingThisFrame && threadAllocBean != null) worldAllocStart = allocatedBytes()
        worldCpu = active.profiler.cpu(active.label(Zone.WORLD))
        val commandBuffer = active.context.allocateRecordingCommandBuffer()
        worldGpu = active.profiler.gpuBegin(commandBuffer, active.label(Zone.GPU_WORLD))
        active.context.enqueueOnEngineEncoder(commandBuffer)
    }

    @JvmStatic
    fun endWorld() {
        if (observingThisFrame && threadAllocBean != null && worldAllocStart >= 0L) {
            frameAllocWorld += (allocatedBytes() - worldAllocStart).coerceAtLeast(0L)
        }
        worldAllocStart = -1L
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
    fun cpu(zone: Zone): Profiler.Scope {
        if (!measuringThisFrame) return noopScope
        val scope = state?.let { it.profiler.cpu(it.label(zone)) } ?: noopScope
        if (!observingThisFrame || threadAllocBean == null) return scope
        val slot = when (zone) {
            Zone.EXTRACT_LEVEL -> 0
            Zone.BLOCK_ENTITY_CAPTURE -> 1
            Zone.ENTITY_CAPTURE -> 2
            Zone.PARTICLE_CAPTURE -> 3
            Zone.ACCEL_FEATURES -> 4
            Zone.ACCEL_BLAS -> 5
            Zone.EXTRACT_GUI, Zone.GUI -> 6
            Zone.GI -> 7
            Zone.UPLOAD -> 8
            else -> return scope
        }
        return allocScopes[slot].enter(scope)
    }

    internal fun allocatedBytes(): Long {
        val bean = threadAllocBean ?: return 0L
        return bean.currentThreadAllocatedBytes.coerceAtLeast(0L)
    }

    internal fun currentFrameId(): Long = frame - 1
    internal fun isCapturing(): Boolean = capture?.isActive == true
    internal fun isObserving(): Boolean = observingThisFrame
    internal fun isRecordingCapture(): Boolean = capture?.isRecording == true
    internal fun isProfilingFeatureOwners(): Boolean = featureOwnerProfiling && isRecordingCapture()

    @JvmStatic
    fun captureCpu(zone: Zone): Profiler.Scope =
        if (isCapturing()) cpu(zone) else noopScope

    internal fun finishCaptureOnWorldExit() = capture?.finishOnWorldExit()
    internal fun markTakerInstrumented(id: Long) { capture?.instrumented?.add(id) }
    internal fun recordTaker(sample: TakerSample) { capture?.recordTaker(sample) }
    internal fun recordSettings(settings: GpuCaptureSettings) { capture?.recordSettings(currentFrameId(), settings) }
    internal fun recordAccel(stats: AccelCaptureStats) {
        val enriched = stats.copy(
            rtAllocExtractLevelBytes = frameAllocExtractLevel,
            rtAllocBeCaptureBytes = frameAllocBeCapture,
            rtAllocEntityCaptureBytes = frameAllocEntityCapture,
            rtAllocParticleCaptureBytes = frameAllocParticleCapture,
            rtAllocFeaturePackBytes = frameAllocFeaturePack,
            rtAllocAccelBlasBytes = frameAllocAccelBlas,
        )
        frameAccelStats = enriched
        capture?.recordAccel(currentFrameId(), enriched)
    }
    internal fun recordFeatureOwner(
        type: String, captured: Boolean, changed: Boolean, settled: Boolean, unsettleable: Boolean,
        captureNanos: Long, allocBytes: Long,
    ) {
        capture?.recordFeatureOwner(type, captured, changed, settled, unsettleable, captureNanos, allocBytes)
    }

    fun gpu(commandBuffer: VkCommandBuffer, zone: Zone): Profiler.Scope =
        gpuScope(commandBuffer, zone.text) { it.profiler.gpu(commandBuffer, it.label(zone)) }

    fun gpu(commandBuffer: VkCommandBuffer, label: String): Profiler.Scope =
        gpuScope(commandBuffer, label) { it.profiler.gpu(commandBuffer, it.profiler.label(label)) }

    private inline fun gpuScope(
        commandBuffer: VkCommandBuffer, label: String, measure: (State) -> Profiler.Scope,
    ): Profiler.Scope {
        val active = if (measuringThisFrame) state else null
        if (!GpuBreadcrumbs.enabled) return active?.let(measure) ?: noopScope
        GpuBreadcrumbs.begin(commandBuffer, label)
        val scope = active?.let(measure)
        return Profiler.Scope {
            try {
                scope?.close()
            } finally {
                GpuBreadcrumbs.end(commandBuffer, label)
            }
        }
    }

    internal inline fun <T> captureGpu(commandBuffer: VkCommandBuffer, label: String, record: () -> T): T =
        if (isRecordingCapture()) gpu(commandBuffer, label).use { record() } else record()

    fun gpu(zone: Zone): Profiler.Scope {
        if (!measuringThisFrame) return noopScope
        val active = state ?: return noopScope
        val begin = active.context.allocateRecordingCommandBuffer()
        val span = active.profiler.gpuBegin(begin, active.label(zone))
        active.context.enqueueOnEngineEncoder(begin)
        return Profiler.Scope {
            val end = active.context.allocateRecordingCommandBuffer()
            span.end(end)
            active.context.enqueueOnEngineEncoder(end)
        }
    }

    fun debugLines(): List<String> {
        if (state == null) return emptyList()
        val now = System.nanoTime()
        val active = hud ?: Hud().also { hud = it }
        active.observe(now, frame)
        return active.lines(now, frame - 1L)
    }

    private class Hud {
        private class WallInterval(val timestampNanos: Long, val durationNanos: Long)

        private class Sample(
            val now: Long,
            val interval: Long,
            val snapshot: Profiler.ProfileSnapshot,
            val alloc: AllocSample?,
        )

        private var observedUntil = 0L
        private var firstFrame = 0L
        private var pending = ArrayDeque<Sample>()
        private var refresh: Future<*>? = null
        private var nextRefresh = 0L
        @Volatile private var cachedLines: List<String> = emptyList()
        var frameAllocation: AllocSample? = null

        val cpuFrames = ProfileFrameWindow()
        val gpuFrames = ProfileFrameWindow()
        val recentAllocs = ArrayDeque<AllocSample>()
        private val wallIntervals = ArrayDeque<WallInterval>()
        var lastAccelStats: AccelCaptureStats? = null
            private set

        fun isObserved(now: Long): Boolean = observedUntil != 0L && now - observedUntil <= 0L

        fun observe(now: Long, frame: Long) {
            if (observedUntil == 0L) firstFrame = frame
            observedUntil = now + HUD_OBSERVATION_NANOS
        }

        fun record(now: Long, frame: Long, interval: Long, snapshot: Profiler.ProfileSnapshot) {
            pending.addLast(Sample(now, if (frame > firstFrame) interval else 0L, snapshot, frameAllocation))
            frameAllocation = null
            while (now - pending.first.now > HUD_HISTORY_NANOS) pending.removeFirst()
        }

        fun lines(now: Long, frame: Long): List<String> {
            if (pending.isEmpty() || now - nextRefresh < 0L || refresh?.isDone == false) return cachedLines
            cpu(Zone.PROFILE_HUD).use {
                val batch = pending
                pending = ArrayDeque()
                nextRefresh = now + HUD_REFRESH_NANOS
                val fps = net.minecraft.client.Minecraft.getInstance().fps
                val captureStatus = capture?.status()
                refresh = hudWorker.submit {
                    for (sample in batch) ingest(sample)
                    cpuFrames.trim(now)
                    gpuFrames.trim(now)
                    while (wallIntervals.isNotEmpty() && now - wallIntervals.first.timestampNanos > HUD_HISTORY_NANOS) {
                        wallIntervals.removeFirst()
                    }
                    while (recentAllocs.isNotEmpty() && now - recentAllocs.first.timestampNanos > HUD_HISTORY_NANOS) {
                        recentAllocs.removeFirst()
                    }
                    cachedLines = refreshDebugLines(this, frame, fps, batch.last.snapshot, captureStatus)
                }
            }
            return cachedLines
        }

        private fun ingest(sample: Sample) {
            for (span in sample.snapshot.spans) {
                if (span.frame < firstFrame) continue
                val target = if (span.domain == ProfileSpan.Domain.CPU) cpuFrames else gpuFrames
                target.add(span, sample.now)
            }
            if (sample.interval in 500_000L..2_000_000_000L) {
                wallIntervals.addLast(WallInterval(sample.now, sample.interval))
            }
            sample.alloc?.let {
                recentAllocs.addLast(it)
                if (it.stats != null) lastAccelStats = it.stats
            }
        }

        fun wallSummary(): CpuZoneSummary? {
            if (wallIntervals.isEmpty()) return null
            var sum = 0L
            var peak = 0L
            for (sample in wallIntervals) {
                sum += sample.durationNanos
                peak = maxOf(peak, sample.durationNanos)
            }
            return CpuZoneSummary(sum / wallIntervals.size, peak)
        }
    }

    private fun refreshDebugLines(
        hud: Hud, frame: Long, realFps: Int, snapshot: Profiler.ProfileSnapshot, captureStatus: String?,
    ): List<String> {
        val cpuByFrame = hud.cpuFrames.valuesByFrame()
        val cpuValuesList = cpuByFrame.values.filter { Zone.FRAME.text in it }
        val cpu = summarizeValues(cpuValuesList)
        val work = summarizeCpuWork(cpuValuesList)
        val peakCpu = findPeakCpuFrame(cpuByFrame)

        val latestGpuFrame = hud.gpuFrames.latestFrameId()
        val gpuLag = latestGpuFrame?.let { (frame - it).coerceAtLeast(0) }
        val gpuByFrame = hud.gpuFrames.valuesByFrame()
        val (gpu, giGpu) = summarizeGpuValues(gpuByFrame.values)
        val peakGpu = findPeakGpuFrame(gpuByFrame)

        val wall = hud.wallSummary()
        val avgWallNanos = wall?.meanNanos ?: 0L
        val peakWallNanos = wall?.maxFrameNanos ?: 0L

        val totalCpuMeanNanos = cpu[Zone.FRAME.text]?.meanNanos ?: 0L
        val totalCpuPeakNanos = cpu[Zone.FRAME.text]?.maxFrameNanos ?: 0L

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

        val gpuFrame = gpu[Zone.GPU_FRAME.text]
        val bottleneck = if ((gpuFrame?.meanNanos ?: 0L) > work.cpuWork.meanNanos) "GPU-bound" else "CPU-bound"

        val lines = mutableListOf<String>()
        lines.add(
            String.format(
                Locale.ROOT, "[Frame] %.1f / %.1f ms (%s) | CPU Work %.1f / %.1f ms | GPU %s ms | %s",
                displayFrameAvgMs, displayFramePeakMs, fpsText,
                work.cpuWork.meanNanos / 1_000_000.0, work.cpuWork.maxFrameNanos / 1_000_000.0,
                cpuValue(gpuFrame), bottleneck,
            )
        )
        appendCpuBlock(lines, cpu, work, peakCpu, displayFrameAvgMs, hud)
        appendSyncBlock(lines, cpu, work)
        appendGpuBlock(lines, cpu, gpu, giGpu, gpuByFrame.size, gpuLag, gpuFrame, peakGpu, snapshot)

        if (captureStatus != null) lines.add("  Capture: $captureStatus")
        return lines
    }

    private fun appendCpuBlock(
        lines: MutableList<String>,
        cpu: Map<String, CpuZoneSummary>,
        work: CpuWorkSummary,
        peakCpu: PeakCpuFrame?,
        displayFrameAvgMs: Double,
        hud: Hud,
    ) {
        val update = cpu[Zone.UPDATE.text]
        val extract = cpu[Zone.EXTRACT.text]
        val extractLevel = cpu[Zone.EXTRACT_LEVEL.text]
        val extractGui = cpu[Zone.EXTRACT_GUI.text]
        val tasks = cpu[Zone.TASKS.text]
        val world = cpu[Zone.WORLD.text]
        val worldFeatures = cpu[Zone.WORLD_FEATURES.text]
        val worldChunks = cpu[Zone.WORLD_CHUNKS.text]
        val worldPrepare = cpu[Zone.WORLD_PREPARE.text]
        val worldGraph = cpu[Zone.WORLD_GRAPH.text]
        val gui = cpu[Zone.GUI.text]

        val accel = cpu[Zone.ACCEL.text]
        val sections = cpu[Zone.UPLOAD.text]
        val reclaim = cpu[Zone.ACCEL_RECLAIM.text]
        val beCapture = cpu[Zone.BLOCK_ENTITY_CAPTURE.text]
        val entCapture = cpu[Zone.ENTITY_CAPTURE.text]
        val partCapture = cpu[Zone.PARTICLE_CAPTURE.text]
        val featPack = cpu[Zone.ACCEL_FEATURES.text]
        val cpuBlas = cpu[Zone.ACCEL_BLAS.text]
        val cpuTlas = cpu[Zone.ACCEL_TLAS.text]
        val accelGrow = cpu[Zone.ACCEL_GROW.text]
        val gi = cpu[Zone.GI.text]
        val bindings = cpu[Zone.GI_BINDINGS.text]
        val giCmd = cpu[Zone.GI_COMMAND.text]
        val giRecord = cpu[Zone.GI_DISPATCH_RECORD.text]
        val giSubmit = cpu[Zone.GI_SUBMIT.text]
        val dlssCpu = cpu[Zone.DLSS.text]
        val composite = cpu[Zone.COMPOSITE.text]

        val luminaMeanNanos = cpu[Zone.LUMINA.text]?.meanNanos ?: 0L
        val luminaPercent = if (work.cpuWork.meanNanos > 0L) {
            ((luminaMeanNanos.toDouble() / work.cpuWork.meanNanos) * 100.0).toInt().coerceIn(0, 100)
        } else 0

        val extDetail = if (extractLevel != null || extractGui != null) {
            " [lvl ${ms(extractLevel?.meanNanos ?: 0L)}, gui ${ms(extractGui?.meanNanos ?: 0L)}]"
        } else ""
        val mcDetail = "  (ext ${ms(extract?.meanNanos ?: 0L)}$extDetail, world ${ms(world?.meanNanos ?: 0L)}, gui ${ms(gui?.meanNanos ?: 0L)}, upd ${ms(update?.meanNanos ?: 0L)}, tasks ${ms(tasks?.meanNanos ?: 0L)})"

        val hasWorldSub = (worldChunks?.maxFrameNanos ?: 0L) >= 50_000L ||
            (worldFeatures?.maxFrameNanos ?: 0L) >= 50_000L ||
            (worldPrepare?.maxFrameNanos ?: 0L) >= 50_000L ||
            (worldGraph?.maxFrameNanos ?: 0L) >= 50_000L

        val dlssPart = if (dlssCpu != null && dlssCpu.maxFrameNanos >= 50_000L) ", dlss ${ms(dlssCpu.meanNanos)}" else ""
        val compositePart = if (composite != null && composite.maxFrameNanos >= 50_000L) ", comp ${ms(composite.meanNanos)}" else ""
        val luminaDetail = "  (accel ${ms(accel?.meanNanos ?: 0L)}, gi ${ms(gi?.meanNanos ?: 0L)}$dlssPart, sect ${ms(sections?.meanNanos ?: 0L)}, recl ${ms(reclaim?.meanNanos ?: 0L)}$compositePart)"

        val growPart = if (accelGrow != null && accelGrow.maxFrameNanos >= 50_000L) ", grow ${ms(accelGrow.meanNanos)}" else ""
        val accelSubLine = "      Accel Sub : be ${ms(beCapture?.meanNanos ?: 0L)}, ent ${ms(entCapture?.meanNanos ?: 0L)}, part ${ms(partCapture?.meanNanos ?: 0L)}, " +
            "pack ${ms(featPack?.meanNanos ?: 0L)}, blas ${ms(cpuBlas?.meanNanos ?: 0L)}, tlas ${ms(cpuTlas?.meanNanos ?: 0L)}$growPart ms"

        lines.add("  CPU Work (excl. wait, 3s avg / max ms)")
        lines.add("    Minecraft   : ${ms(work.mcWork.meanNanos)} / ${ms(work.mcWork.maxFrameNanos)} ms$mcDetail")
        if (hasWorldSub) {
            lines.add("      World Sub : chunks ${ms(worldChunks?.meanNanos ?: 0L)}, feat ${ms(worldFeatures?.meanNanos ?: 0L)}, prep ${ms(worldPrepare?.meanNanos ?: 0L)}, raster ${ms(worldGraph?.meanNanos ?: 0L)} ms")
        }
        lines.add("    Lumina RT   : ${cpuValue(cpu[Zone.LUMINA.text])} ms ($luminaPercent%)$luminaDetail")
        lines.add(accelSubLine)
        hud.lastAccelStats?.let { s ->
            lines.add(
                "      Features  : BE ${s.beCaptured}/${s.beVisible}/${s.beTracked} (${s.beStatic} st, ${s.beUnsettleable} uns), " +
                    "Ent ${s.entCaptured}/${s.entExtracted} (${s.entStatic} st, ${s.entUnsettleable} uns) | " +
                    "Tris S:${s.staticFeatureTris} C:${s.changingFeatureTris} P:${s.particleTris} | Tex ${s.textureUsed}/${s.textureCapacity}"
            )
        }
        formatAllocLine(hud.recentAllocs, displayFrameAvgMs)?.let(lines::add)
        lines.add("      GI CPU    : bind ${ms(bindings?.meanNanos ?: 0L)}, cmd ${ms(giCmd?.meanNanos ?: 0L)}, rec ${ms(giRecord?.meanNanos ?: 0L)}, submit ${ms(giSubmit?.meanNanos ?: 0L)} ms")
        peakCpu?.let { peak ->
            val stats = hud.recentAllocs.firstOrNull { it.frameId == peak.frameId }?.stats
            lines.add(formatPeakCpuLine(peak, stats))
        }
    }

    private fun formatAllocLine(recentAllocs: Collection<AllocSample>, displayFrameAvgMs: Double): String? {
        if (threadAllocBean == null || recentAllocs.isEmpty()) return null
        val count = recentAllocs.size
        var totalBytes = 0L
        var extBytes = 0L
        var guiBytes = 0L
        var worldBytes = 0L
        var beBytes = 0L
        var entBytes = 0L
        var partBytes = 0L
        var packBytes = 0L
        var blasBytes = 0L
        var giBytes = 0L
        var sectBytes = 0L
        for (sample in recentAllocs) {
            totalBytes += sample.bytes
            extBytes += sample.extBytes
            guiBytes += sample.guiBytes
            worldBytes += sample.worldBytes
            beBytes += sample.beBytes
            entBytes += sample.entBytes
            partBytes += sample.partBytes
            packBytes += sample.packBytes
            blasBytes += sample.blasBytes
            giBytes += sample.giBytes
            sectBytes += sample.sectBytes
        }
        val meanFrameBytes = totalBytes / count
        val mbPerSec = if (displayFrameAvgMs > 0.0) (meanFrameBytes / (1024.0 * 1024.0)) * (1000.0 / displayFrameAvgMs) else 0.0
        val trackedBytes = extBytes + guiBytes + worldBytes + beBytes + entBytes + partBytes + packBytes +
            blasBytes + giBytes + sectBytes
        fun kibPerFrame(bytes: Long) = bytes / count / BYTES_PER_KIB
        val detail = " (ext ${kibPerFrame(extBytes)}, gui ${kibPerFrame(guiBytes)}, " +
            "world ${kibPerFrame(worldBytes)}, be ${kibPerFrame(beBytes)}, ent ${kibPerFrame(entBytes)}, " +
            "part ${kibPerFrame(partBytes)}, " +
            "pack ${kibPerFrame(packBytes)}, blas ${kibPerFrame(blasBytes)}, gi ${kibPerFrame(giBytes)}, " +
            "sect ${kibPerFrame(sectBytes)}, other ${kibPerFrame((totalBytes - trackedBytes).coerceAtLeast(0L))} KB/f)"
        return String.format(Locale.ROOT, "      Thread Alloc: %.1f MB/s (%d KB/f)%s", mbPerSec,
            meanFrameBytes / BYTES_PER_KIB, detail)
    }

    private fun appendSyncBlock(
        lines: MutableList<String>,
        cpu: Map<String, CpuZoneSummary>,
        work: CpuWorkSummary,
    ) {
        val submitWait = cpu[Zone.SUBMIT_WAIT.text]
        val present = cpu[Zone.PRESENT.text]
        val acquire = cpu[Zone.ACQUIRE.text]
        val limiter = cpu[Zone.LIMITER.text]
        lines.add("  Sync / Wait")
        lines.add(
            "    Wait        : ${ms(work.syncWait.meanNanos)} / ${ms(work.syncWait.maxFrameNanos)} ms  " +
                "(wait ${ms(submitWait?.meanNanos ?: 0L)}, submit-rec ${ms(work.submitRec.meanNanos)}, " +
                "present ${ms(present?.meanNanos ?: 0L)}, acquire ${ms(acquire?.meanNanos ?: 0L)}, limiter ${ms(limiter?.meanNanos ?: 0L)})"
        )
    }

    private fun appendGpuBlock(
        lines: MutableList<String>,
        cpu: Map<String, CpuZoneSummary>,
        gpu: Map<String, CpuZoneSummary>,
        giGpu: Map<String, CpuZoneSummary>,
        sampleCount: Int,
        gpuLag: Long?,
        gpuFrame: CpuZoneSummary?,
        peakGpu: PeakGpuFrame?,
        snapshot: Profiler.ProfileSnapshot,
    ) {
        val totalGi = giGpu[Zone.GPU_GI.text]
        val asMeanNanos = gpu[Zone.GPU_ACCEL.text]?.meanNanos ?: 0L
        val singleFrameAsPeakNanos = gpu[Zone.GPU_ACCEL.text]?.maxFrameNanos ?: 0L
        val cpuBlas = cpu[Zone.ACCEL_BLAS.text]
        val hasAsBuild = singleFrameAsPeakNanos >= 50_000L || (cpuBlas != null && cpuBlas.maxFrameNanos >= 50_000L)

        lines.add("  GPU Elapsed (3s avg / max ms)")
        lines.add("    Samples $sampleCount | lag ${gpuLag ?: "-"} frames | pending ${snapshot.pendingGpuSpans} | dropped ${snapshot.droppedGpuSpans}")
        lines.add("    Whole frame : ${cpuValue(gpuFrame)} ms  (raster ${ms(gpu[Zone.GPU_WORLD.text]?.meanNanos ?: 0L)}, copy ${ms(gpu[Zone.GPU_BLIT.text]?.meanNanos ?: 0L)})")
        lines.add("    Total GI    : ${ms(totalGi?.meanNanos ?: 0L)} / ${ms(totalGi?.maxFrameNanos ?: 0L)} ms")
        lines.add("      NEE-AT    : ${cpuValue(giGpu[Zone.GPU_NEE_AT.text])} ms")
        lines.add("      Path rays : ${cpuValue(giGpu[Zone.GPU_TAKER.text])} ms")

        val waveCam = giGpu["g-wave-camera"]
        val wavePri = giGpu["g-wave-primary"]
        if (waveCam != null || wavePri != null) {
            val waveWalk = giGpu["g-wave-walk"]
            val walkPart = if (waveWalk != null && waveWalk.maxFrameNanos >= 10_000L) ", walk ${ms(waveWalk.meanNanos)}" else ""
            lines.add(
                "      Wave      : cam ${ms(waveCam?.meanNanos ?: 0L)}, pri ${ms(wavePri?.meanNanos ?: 0L)}$walkPart, " +
                    "refl ${ms(giGpu["g-wave-reflection"]?.meanNanos ?: 0L)}, ind ${ms(giGpu["g-wave-indirect"]?.meanNanos ?: 0L)}, " +
                    "res ${ms(giGpu["g-wave-resolve"]?.meanNanos ?: 0L)} ms"
            )
        }

        val sharcGpu = giGpu["g-sharc-resolve"]
        val sharcPart = if (sharcGpu != null && sharcGpu.maxFrameNanos >= 10_000L) ", sharc ${ms(sharcGpu.meanNanos)}" else ""
        lines.add(
            "      Misc GI   : prep ${ms(giGpu[Zone.GPU_GI_PREP.text]?.meanNanos ?: 0L)}, depth ${ms(giGpu["g-primary-depth"]?.meanNanos ?: 0L)}, sky ${ms(giGpu[Zone.GPU_SKY_CACHE.text]?.meanNanos ?: 0L)}, " +
                "spec ${ms(giGpu["g-specular-motion"]?.meanNanos ?: 0L)}, exp ${ms(giGpu[Zone.GPU_EXPOSURE.text]?.meanNanos ?: 0L)}, " +
                "copy ${ms(giGpu[Zone.GPU_COPY.text]?.meanNanos ?: 0L)}$sharcPart ms"
        )
        lines.add(
            if (hasAsBuild) {
                "    AS Build    : ${ms(asMeanNanos)} / ${ms(singleFrameAsPeakNanos)} ms  (up ${ms(gpu[Zone.GPU_ACCEL_UPLOAD.text]?.meanNanos ?: 0L)}, BLAS ${ms(gpu[Zone.GPU_ACCEL_BLAS.text]?.meanNanos ?: 0L)}, meta ${ms(gpu[Zone.GPU_ACCEL_METADATA.text]?.meanNanos ?: 0L)}, TLAS ${ms(gpu[Zone.GPU_ACCEL_TLAS.text]?.meanNanos ?: 0L)})"
            } else {
                "    AS Build    : idle"
            }
        )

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
        peakGpu?.let { lines.add(formatPeakGpuLine(it)) }
    }

    private fun cpuValue(summary: CpuZoneSummary?): String =
        summary?.let { "${ms(it.meanNanos)} / ${ms(it.maxFrameNanos)}" } ?: "- / -"

    private fun ms(nanos: Long): String = profilerMilliseconds(nanos)

    private data class State(
        val context: me.snowmii.lumina.vk.VulkanContext,
        val profiler: Profiler,
        val labels: Map<Zone, ProfileLabel>,
    ) {
        val gpuElapsedNanos = profiler::gpuElapsedNanos
        fun label(zone: Zone): ProfileLabel = labels.getValue(zone)
    }

}

internal data class CpuZoneSummary(val meanNanos: Long, val maxFrameNanos: Long)

internal data class CpuFrameWork(
    val syncWaitNanos: Long,
    val cpuWorkNanos: Long,
    val mcWorkNanos: Long,
    val submitRecNanos: Long,
)

internal data class CpuWorkSummary(
    val cpuWork: CpuZoneSummary,
    val mcWork: CpuZoneSummary,
    val syncWait: CpuZoneSummary,
    val submitRec: CpuZoneSummary,
)

internal fun computeCpuFrameWork(
    frameNanos: Long,
    luminaNanos: Long,
    submitNanos: Long,
    submitWaitNanos: Long,
    presentNanos: Long,
    acquireNanos: Long,
    limiterNanos: Long,
): CpuFrameWork {
    val syncWaitNanos = submitWaitNanos + presentNanos + acquireNanos + limiterNanos
    val cpuWorkNanos = maxOf(0L, frameNanos - syncWaitNanos)
    val mcWorkNanos = maxOf(0L, cpuWorkNanos - luminaNanos)
    val submitRecNanos = maxOf(0L, submitNanos - submitWaitNanos)
    return CpuFrameWork(syncWaitNanos, cpuWorkNanos, mcWorkNanos, submitRecNanos)
}

internal data class PeakCpuFrame(
    val frameId: Long,
    val work: CpuFrameWork,
    val metrics: Map<String, Long>,
)

internal data class PeakGpuFrame(
    val frameId: Long,
    val frameNanos: Long,
    val metrics: Map<String, Long>,
)

internal fun findPeakCpuFrame(frames: Map<Long, Map<String, Long>>): PeakCpuFrame? {
    var best: PeakCpuFrame? = null
    for ((frameId, frame) in frames) {
        if (LuminaFrameProfiler.Zone.FRAME.text !in frame) continue
        val work = computeCpuFrameWork(
            frameNanos = frame[LuminaFrameProfiler.Zone.FRAME.text] ?: 0L,
            luminaNanos = frame[LuminaFrameProfiler.Zone.LUMINA.text] ?: 0L,
            submitNanos = frame[LuminaFrameProfiler.Zone.SUBMIT.text] ?: 0L,
            submitWaitNanos = frame[LuminaFrameProfiler.Zone.SUBMIT_WAIT.text] ?: 0L,
            presentNanos = frame[LuminaFrameProfiler.Zone.PRESENT.text] ?: 0L,
            acquireNanos = frame[LuminaFrameProfiler.Zone.ACQUIRE.text] ?: 0L,
            limiterNanos = frame[LuminaFrameProfiler.Zone.LIMITER.text] ?: 0L,
        )
        if (best == null || work.cpuWorkNanos > best.work.cpuWorkNanos) {
            best = PeakCpuFrame(frameId, work, frame)
        }
    }
    return best
}

internal fun findPeakGpuFrame(frames: Map<Long, Map<String, Long>>): PeakGpuFrame? {
    var best: PeakGpuFrame? = null
    for ((frameId, frame) in frames) {
        val frameNanos = frame[LuminaFrameProfiler.Zone.GPU_FRAME.text] ?: continue
        if (best == null || frameNanos > best.frameNanos) {
            best = PeakGpuFrame(frameId, frameNanos, frame)
        }
    }
    return best
}

internal fun formatPeakCpuLine(peak: PeakCpuFrame, stats: AccelCaptureStats?): String {
    val m = peak.metrics
    val tags = buildList {
        if (stats != null) {
            if (stats.staticFeatureRebuilt) add("static-blas")
            if (stats.terrainBlases > 0) add("terrain:${stats.terrainBlases}")
            if (stats.grownBytes > 0L) add("grow:${stats.grownBytes / 1024L}KB")
        }
    }
    val tagSuffix = if (tags.isNotEmpty()) " [${tags.joinToString(", ")}]" else ""
    return "    Peak CPU    : ${profilerMilliseconds(peak.work.cpuWorkNanos)} ms  " +
        "(mc ${profilerMilliseconds(peak.work.mcWorkNanos)} [ext ${profilerMilliseconds(m[LuminaFrameProfiler.Zone.EXTRACT.text] ?: 0L)}], " +
        "rt ${profilerMilliseconds(m[LuminaFrameProfiler.Zone.LUMINA.text] ?: 0L)} " +
        "[accel ${profilerMilliseconds(m[LuminaFrameProfiler.Zone.ACCEL.text] ?: 0L)}: " +
        "be ${profilerMilliseconds(m[LuminaFrameProfiler.Zone.BLOCK_ENTITY_CAPTURE.text] ?: 0L)}/" +
        "ent ${profilerMilliseconds(m[LuminaFrameProfiler.Zone.ENTITY_CAPTURE.text] ?: 0L)}/" +
        "part ${profilerMilliseconds(m[LuminaFrameProfiler.Zone.PARTICLE_CAPTURE.text] ?: 0L)}/" +
        "blas ${profilerMilliseconds(m[LuminaFrameProfiler.Zone.ACCEL_BLAS.text] ?: 0L)}])$tagSuffix"
}

internal fun formatPeakGpuLine(peak: PeakGpuFrame): String {
    val m = peak.metrics
    return "    Peak GPU    : ${profilerMilliseconds(peak.frameNanos)} ms  " +
        "(gi ${profilerMilliseconds(m[LuminaFrameProfiler.Zone.GPU_GI.text] ?: 0L)} " +
        "[prep ${profilerMilliseconds(m[LuminaFrameProfiler.Zone.GPU_GI_PREP.text] ?: 0L)}, " +
        "nee ${profilerMilliseconds(m[LuminaFrameProfiler.Zone.GPU_NEE_AT.text] ?: 0L)}, " +
        "cam ${profilerMilliseconds(m["g-wave-camera"] ?: 0L)}, " +
        "pri ${profilerMilliseconds(m["g-wave-primary"] ?: 0L)}, " +
        "ind ${profilerMilliseconds(m["g-wave-indirect"] ?: 0L)}], " +
        "as ${profilerMilliseconds(m[LuminaFrameProfiler.Zone.GPU_ACCEL.text] ?: 0L)}, " +
        "dlss ${profilerMilliseconds(m["g-dlss-total"] ?: 0L)})"
}

internal fun summarizeCpuWork(frames: List<Map<String, Long>>): CpuWorkSummary {
    if (frames.isEmpty()) {
        val zero = CpuZoneSummary(0L, 0L)
        return CpuWorkSummary(zero, zero, zero, zero)
    }
    var cpuWorkSum = 0L
    var cpuWorkMax = 0L
    var mcWorkSum = 0L
    var mcWorkMax = 0L
    var syncWaitSum = 0L
    var syncWaitMax = 0L
    var submitRecSum = 0L
    var submitRecMax = 0L
    for (frame in frames) {
        val work = computeCpuFrameWork(
            frameNanos = frame[LuminaFrameProfiler.Zone.FRAME.text] ?: 0L,
            luminaNanos = frame[LuminaFrameProfiler.Zone.LUMINA.text] ?: 0L,
            submitNanos = frame[LuminaFrameProfiler.Zone.SUBMIT.text] ?: 0L,
            submitWaitNanos = frame[LuminaFrameProfiler.Zone.SUBMIT_WAIT.text] ?: 0L,
            presentNanos = frame[LuminaFrameProfiler.Zone.PRESENT.text] ?: 0L,
            acquireNanos = frame[LuminaFrameProfiler.Zone.ACQUIRE.text] ?: 0L,
            limiterNanos = frame[LuminaFrameProfiler.Zone.LIMITER.text] ?: 0L,
        )
        cpuWorkSum += work.cpuWorkNanos
        if (work.cpuWorkNanos > cpuWorkMax) cpuWorkMax = work.cpuWorkNanos
        mcWorkSum += work.mcWorkNanos
        if (work.mcWorkNanos > mcWorkMax) mcWorkMax = work.mcWorkNanos
        syncWaitSum += work.syncWaitNanos
        if (work.syncWaitNanos > syncWaitMax) syncWaitMax = work.syncWaitNanos
        submitRecSum += work.submitRecNanos
        if (work.submitRecNanos > submitRecMax) submitRecMax = work.submitRecNanos
    }
    val count = frames.size
    return CpuWorkSummary(
        cpuWork = CpuZoneSummary(cpuWorkSum / count, cpuWorkMax),
        mcWork = CpuZoneSummary(mcWorkSum / count, mcWorkMax),
        syncWait = CpuZoneSummary(syncWaitSum / count, syncWaitMax),
        submitRec = CpuZoneSummary(submitRecSum / count, submitRecMax),
    )
}

internal fun profilerMilliseconds(nanos: Long): String {
    val micros = nanos / 1_000L + if (nanos % 1_000L >= 500L) 1L else 0L
    return "${micros / 1_000L}.${(micros % 1_000L).toString().padStart(3, '0')}"
}

internal class ProfileFrameWindow {
    private class Entry(val timestampNanos: Long) {
        val values = Object2LongOpenHashMap<String>()
    }
    private val frames = LinkedHashMap<Long, Entry>()

    fun add(span: ProfileSpan, now: Long) {
        val entry = frames.getOrPut(span.frame) { Entry(now) }
        entry.values.addTo(span.label.name, span.durationNanos)
    }

    fun values(): List<Object2LongMap<String>> = frames.values.map { it.values }
    fun valuesByFrame(): Map<Long, Object2LongMap<String>> {
        val map = LinkedHashMap<Long, Object2LongMap<String>>(frames.size)
        for ((id, entry) in frames) map[id] = entry.values
        return map
    }
    fun latestFrameId(): Long? = frames.keys.maxOrNull()
    fun clear() = frames.clear()
    fun trim(now: Long) {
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
        map.addTo(span.label.name, span.durationNanos)
    }
    return map
}

private class ZoneTotals {
    private val sums = Object2LongOpenHashMap<String>()
    private val peaks = Object2LongOpenHashMap<String>()
    private var frameCount = 0

    fun add(frame: Object2LongMap<String>) {
        frameCount++
        val entries = Object2LongMaps.fastIterator(frame)
        while (entries.hasNext()) {
            val entry = entries.next()
            record(entry.key, entry.longValue, entry.longValue)
        }
    }

    fun add(other: ZoneTotals) {
        frameCount += other.frameCount
        val entries = Object2LongMaps.fastIterator(other.sums)
        while (entries.hasNext()) {
            val entry = entries.next()
            record(entry.key, entry.longValue, other.peaks.getLong(entry.key))
        }
    }

    private fun record(name: String, total: Long, peak: Long) {
        sums.addTo(name, total)
        if (peak > peaks.getLong(name)) peaks.put(name, peak)
    }

    fun summary(): Map<String, CpuZoneSummary> {
        if (frameCount == 0) return emptyMap()
        val result = HashMap<String, CpuZoneSummary>(sums.size)
        for (entry in sums.object2LongEntrySet()) {
            result[entry.key] = CpuZoneSummary(entry.longValue / frameCount, peaks.getLong(entry.key))
        }
        return result
    }
}

private fun summarizeValues(values: List<Object2LongMap<String>>): Map<String, CpuZoneSummary> {
    val totals = ZoneTotals()
    for (frame in values) totals.add(frame)
    return totals.summary()
}

internal fun summarizeGpuValues(
    values: Collection<Object2LongMap<String>>,
): Pair<Map<String, CpuZoneSummary>, Map<String, CpuZoneSummary>> {
    val gi = ZoneTotals()
    val whole = ZoneTotals()
    for (frame in values) {
        if (LuminaFrameProfiler.Zone.GPU_GI.text in frame) gi.add(frame) else whole.add(frame)
    }
    whole.add(gi)
    return whole.summary() to gi.summary()
}

private fun summarizeFrames(frames: List<List<ProfileSpan>>): Map<String, CpuZoneSummary> =
    summarizeValues(frames.map(::frameValues))

internal fun summarizeCpuFrames(frames: List<List<ProfileSpan>>): Map<String, CpuZoneSummary> {
    val complete = frames.filter { frame -> frame.any { it.label.name == LuminaFrameProfiler.Zone.FRAME.text } }
    return summarizeFrames(complete)
}

internal fun summarizeGpuFrames(frames: List<List<ProfileSpan>>): Map<String, CpuZoneSummary> =
    summarizeFrames(frames.filter(List<*>::isNotEmpty))
