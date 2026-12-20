package me.snowmii.lumina.debug

import com.mojang.blaze3d.platform.InputConstants
import com.sun.management.ThreadMXBean
import it.unimi.dsi.fastutil.objects.Object2LongMap
import it.unimi.dsi.fastutil.objects.Object2LongMaps
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap
import me.snowmii.lumina.engine.gi.PathWave
import me.snowmii.lumina.setting.ConfigPanel
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.debug.GpuBreadcrumbs
import me.snowmii.lumina.vk.debug.Profiler
import me.snowmii.lumina.vk.debug.Profiler.ProfileLabel
import me.snowmii.lumina.vk.debug.Profiler.ProfileSpan
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper
import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.ConnectScreen
import net.minecraft.client.gui.screens.TitleScreen
import net.minecraft.client.multiplayer.ServerList
import net.minecraft.client.multiplayer.ServerData
import net.minecraft.client.multiplayer.resolver.ServerAddress
import net.minecraft.network.chat.Component
import org.lwjgl.vulkan.VkCommandBuffer
import org.slf4j.LoggerFactory
import java.lang.management.ManagementFactory
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future

object LuminaFrameProfiler {
    enum class Zone(val text: String) {
        FRAME("frame"), ACQUIRE("swapchain-acquire"), UPDATE("update"), EXTRACT("extract"),
        EXTRACT_LEVEL("extract-level"), EXTRACT_GUI("extract-gui"), PROFILE_PROCESS("profile-process"),
        PROFILE_HUD("profile-hud"),
        CLIENT_TICK("client-tick"), TICK_PICK("tick-pick"), MEMORY_SNAPSHOT("memory-snapshot"),
        TASKS("tasks"), RENDER("render"),
        WORLD("world"), WORLD_FEATURES("world-features"), WORLD_PREPARE("world-prepare"),
        GUI("gui"), SWAPCHAIN_BLIT("swapchain-blit"),
        SUBMIT("submit"), SUBMIT_WAIT("submit-wait"), PRESENT("present"), LIMITER("frame-limiter"),
        SUBMIT_QUEUE("submit-queue"), SUBMIT_POOL_RESET("submit-pool-reset"),
        SUBMIT_RETIRE("submit-retire"), SUBMIT_TRANSIENT("submit-transient"),
        LUMINA("lumina"), UPLOAD("upload"),
        ACCEL("accel"), ACCEL_FEATURES("accel-features"), ACCEL_BLAS("accel-blas"),
        ACCEL_LAND("accel-land"), ACCEL_RECORD("accel-record"), ACCEL_TLAS("accel-tlas"), ACCEL_GROW("accel-grow"),
        BLOCK_ENTITY_CAPTURE("blockentity-capture"),
        ENTITY_CAPTURE("entity-capture"),
        PARTICLE_CAPTURE("particle-capture"),
        ACCEL_RECLAIM("accel-reclaim"), DLSS("dlss"),
        GI("gi"), GI_BINDINGS("gi-bindings"), GI_LIGHTS("gi-lights"), GI_COMMAND("gi-command"),
        GI_DISPATCH_RECORD("gi-dispatch-record"),
        GI_SUBMIT("gi-submit"), COMPOSITE("composite"),
        GPU_FRAME("g-frame"), GPU_WORLD("g-world"), GPU_GI("g-gi"),
        GPU_LUMINA("g-lumina"), GPU_BLIT("g-scene-copy"), GPU_ACCEL("g-accel"),
        GPU_INPUT("g-input-transitions"), GPU_OVERLAY_DEPTH("g-overlay-depth"), GPU_COMPOSITE("g-composite"),
        GPU_ACCEL_METADATA("g-accel-meta"), GPU_ACCEL_TLAS("g-accel-tlas"),
        GPU_SKY_CACHE("g-sky-cache"),
        GPU_GI_PREP("g-gi-prep"),
        GPU_PATHS("g-paths"), GPU_EXPOSURE("g-exposure"), GPU_NEE_AT("g-nee-at"),
        GPU_COPY("g-copy"),
    }

    private val logger = LoggerFactory.getLogger("lumina-profiler")
    private const val BYTES_PER_KIB = 1024L
    private const val BYTES_PER_MIB = 1024.0 * 1024.0
    private const val NANOS_PER_SECOND = 1_000_000_000L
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
    private var frameAccelStats: AccelCaptureStats? = null

    private class AllocSample(
        val timestampNanos: Long,
        val bytes: Long,
        val zoneBytes: LongArray,
        val stats: AccelCaptureStats?,
    )

    private val noopScope = Profiler.Scope {}

    private class AllocScope(val label: String, vararg val zones: Zone) : Profiler.Scope {
        private var delegate: Profiler.Scope? = null
        private var startAlloc = 0L
        var bytes = 0L
            private set

        fun enter(inner: Profiler.Scope): Profiler.Scope {
            if (delegate != null) return inner
            delegate = inner
            startAlloc = allocatedBytes()
            return this
        }

        override fun close() {
            val inner = delegate ?: return
            delegate = null
            try {
                inner.close()
            } finally {
                bytes += (allocatedBytes() - startAlloc).coerceAtLeast(0L)
            }
        }

        fun reset() {
            delegate = null
            bytes = 0L
        }
    }

    private val allocScopes = arrayOf(
        AllocScope("ext", Zone.EXTRACT_LEVEL), AllocScope("gui", Zone.EXTRACT_GUI, Zone.GUI),
        AllocScope("world", Zone.WORLD), AllocScope("be", Zone.BLOCK_ENTITY_CAPTURE),
        AllocScope("ent", Zone.ENTITY_CAPTURE), AllocScope("part", Zone.PARTICLE_CAPTURE),
        AllocScope("pack", Zone.ACCEL_FEATURES), AllocScope("blas", Zone.ACCEL_BLAS),
        AllocScope("gi", Zone.GI), AllocScope("sect", Zone.UPLOAD),
    )
    private val allocScopesByZone = arrayOfNulls<AllocScope>(Zone.entries.size).also { byZone ->
        for (scope in allocScopes) for (zone in scope.zones) byZone[zone.ordinal] = scope
    }
    private var lastFrameNanos = 0L
    private val streamingScenario = java.lang.Boolean.getBoolean("lumina.profile.streamingScenario")
    private val jfrFrames = java.lang.Boolean.getBoolean("lumina.profile.jfr")
    private var frameEvent: CpuFrameEvent? = null

    @Volatile
    private var state: State? = null
    private var frame = 0L
    private var frameCpu: Profiler.Scope? = null
    private var worldCpu: Profiler.Scope? = null
    private var updateCpu: Profiler.Scope? = null
    private var extractCpu: Profiler.Scope? = null
    private var renderCpu: Profiler.Scope? = null
    private var frameGpu: Profiler.GpuSpan? = null
    private var worldGpu: Profiler.GpuSpan? = null
    private val exitWhenCaptureFinishes = System.getProperty("lumina.profile.directory") != null

    /** `-Pprofile.server=a,b,a`: the capture splits its frames evenly over these joins, in order. */
    private val joinServers = System.getProperty("lumina.profile.servers")?.split(',')?.map(String::trim).orEmpty()

    @Volatile
    private var capture: PipelineCapture? = System.getProperty("lumina.profile.directory")?.let {
        PipelineCapture(
            java.nio.file.Path.of(it),
            Integer.getInteger("lumina.profile.frames", 600).coerceIn(1, MAX_CAPTURE_FRAMES),
            Integer.getInteger("lumina.profile.warmup", 120).coerceIn(0, MAX_CAPTURE_FRAMES),
            joinServers.size.coerceAtLeast(1),
        )
    }

    fun toggleCapture(): String {
        val running = capture?.takeIf { it.isActive }
        if (running != null) {
            running.finish("Stopped by user")
            capture = null
            return "Profile capture stopped, saving"
        }
        if (state == null) return "Profiler unavailable"
        val directory = Minecraft.getInstance().gameDirectory.toPath()
            .resolve("profiles")
            .resolve(java.time.LocalDateTime.now().format(CAPTURE_DIRECTORY_FORMAT))
        capture = PipelineCapture(directory, MAX_CAPTURE_FRAMES, warmup = 0, delayNanos = 0L)
        return "Profile capture started"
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
            if (exitWhenCaptureFinishes) {
                net.minecraft.client.Minecraft.getInstance().stop()
                return
            }
            capture = null
        }
        val activeHud = hud?.takeIf { it.isObserved(now) }
        hud = activeHud
        hudThisFrame = activeHud != null
        observingThisFrame = capture?.isActive == true || hudThisFrame
        measuringThisFrame = observingThisFrame || ReferenceScenario.active || jfrFrames
        val frameId = frame++
        if (!measuringThisFrame) return
        if (observingThisFrame) {
            for (scope in allocScopes) scope.reset()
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
            capture?.takeIf { it.rejoinRequested }?.let(::rejoin)
            if (exitWhenCaptureFinishes && capture?.isFinished == true) {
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
            val stats = frameAccelStats?.copy(
                rtAllocTotalBytes = totalAlloc,
                rtAllocExtractLevelBytes = zoneAllocation(Zone.EXTRACT_LEVEL),
                rtAllocGuiBytes = zoneAllocation(Zone.GUI),
                rtAllocWorldBytes = zoneAllocation(Zone.WORLD),
                rtAllocBeCaptureBytes = zoneAllocation(Zone.BLOCK_ENTITY_CAPTURE),
                rtAllocEntityCaptureBytes = zoneAllocation(Zone.ENTITY_CAPTURE),
                rtAllocParticleCaptureBytes = zoneAllocation(Zone.PARTICLE_CAPTURE),
                rtAllocFeaturePackBytes = zoneAllocation(Zone.ACCEL_FEATURES),
                rtAllocAccelBlasBytes = zoneAllocation(Zone.ACCEL_BLAS),
                rtAllocGiBytes = zoneAllocation(Zone.GI),
                rtAllocUploadBytes = zoneAllocation(Zone.UPLOAD),
            )
            if (stats == null) capture?.recordFrameAlloc(frameId, totalAlloc)
            else capture?.recordAccel(frameId, stats)
            val activeHud = hud
            if (hudThisFrame && activeHud != null) {
                activeHud.frameAllocation =
                    AllocSample(
                        timestampNanos = lastFrameNanos,
                        bytes = totalAlloc,
                        zoneBytes = LongArray(allocScopes.size) { allocScopes[it].bytes },
                        stats = stats,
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
        worldCpu = cpu(Zone.WORLD)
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
    fun cpu(zone: Zone): Profiler.Scope {
        if (!measuringThisFrame) return noopScope
        val scope = state?.let { it.profiler.cpu(it.label(zone)) } ?: noopScope
        if (!observingThisFrame || threadAllocBean == null) return scope
        return allocScopesByZone[zone.ordinal]?.enter(scope) ?: scope
    }

    private fun zoneAllocation(zone: Zone): Long = requireNotNull(allocScopesByZone[zone.ordinal]).bytes

    internal fun allocatedBytes(): Long {
        val bean = threadAllocBean ?: return 0L
        return bean.currentThreadAllocatedBytes.coerceAtLeast(0L)
    }

    internal fun currentFrameId(): Long = frame - 1
    internal fun isCapturing(): Boolean = capture?.isActive == true
    internal fun isObserving(): Boolean = observingThisFrame
    internal fun isRecordingCapture(): Boolean = capture?.isRecording == true

    @JvmStatic
    fun captureCpu(zone: Zone): Profiler.Scope =
        if (isCapturing()) cpu(zone) else noopScope

    internal fun finishCaptureOnWorldExit() = capture?.finishOnWorldExit()

    private var rejoining = false

    private fun rejoin(capture: PipelineCapture) {
        if (rejoining) return
        rejoining = true
        val minecraft = Minecraft.getInstance()
        val ip = joinServers[capture.joinsDone]
        val server = ServerList(minecraft).apply { load() }.get(ip) ?: ServerData(ip, ip, ServerData.Type.OTHER)
        minecraft.execute {
            ConnectScreen.startConnecting(TitleScreen(), minecraft, ServerAddress.parseString(ip), server, false, null)
            capture.rejoined()
            rejoining = false
        }
    }

    internal fun recordSettings(settings: GpuCaptureSettings) {
        capture?.recordSettings(currentFrameId(), settings)
    }

    internal fun recordAccel(stats: AccelCaptureStats) {
        frameAccelStats = stats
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
        if (isRecordingCapture() || GpuBreadcrumbs.enabled) gpu(commandBuffer, label).use { record() } else record()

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

    internal fun timingReport(): TimingReport? {
        if (state == null) return null
        val now = System.nanoTime()
        val active = hud ?: Hud().also { hud = it }
        active.observe(now, frame)
        return active.report(now, frame - 1L)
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

        @Volatile
        private var cachedReport: TimingReport? = null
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

        fun report(now: Long, frame: Long): TimingReport? {
            if (pending.isEmpty() || now - nextRefresh < 0L || refresh?.isDone == false) return cachedReport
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
                    cachedReport = buildTimingReport(this, frame, fps, batch.last.snapshot, captureStatus)
                }
            }
            return cachedReport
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

    private fun buildTimingReport(
        hud: Hud, frame: Long, realFps: Int, snapshot: Profiler.ProfileSnapshot, captureStatus: String?,
    ): TimingReport {
        val work = summarizeCpuWork(hud.cpuFrames.valuesByFrame())
        val cpu = work.zones
        val gpuByFrame = hud.gpuFrames.valuesByFrame()
        val (gpu, giGpu) = summarizeGpuValues(gpuByFrame.values)
        val gpuLag = hud.gpuFrames.latestFrameId()?.let { (frame - it).coerceAtLeast(0) }
        val wall = hud.wallSummary()
        val cpuFrame = cpu[Zone.FRAME.text]
        val frameMean = wall?.meanNanos?.takeIf { it > 0L }
            ?: if (realFps > 0) NANOS_PER_SECOND / realFps else cpuFrame?.meanNanos ?: 0L
        val frameMax = wall?.maxFrameNanos?.takeIf { it > 0L } ?: maxOf(frameMean, cpuFrame?.maxFrameNanos ?: 0L)
        val gpuFrame = gpu[Zone.GPU_FRAME.text]
        return TimingReport(
            frameMeanNanos = frameMean,
            frameMaxNanos = frameMax,
            gpuBound = (gpuFrame?.meanNanos ?: 0L) > work.cpuWork.meanNanos,
            cpu = cpuNode(work),
            sync = syncNode(work),
            gpu = gpuNode(gpu, giGpu, gpuFrame, findPeakGpuFrame(gpuByFrame)),
            details = detailsNode(hud, gpuByFrame.size, gpuLag, snapshot, captureStatus, frameMean),
        )
    }

    private fun zoneNode(id: String, label: String, summary: CpuZoneSummary?, vararg children: TimingNode?): TimingNode? =
        summary?.takeIf { it.maxFrameNanos > 0L }
            ?.let { TimingNode(id, label, it.meanNanos, it.maxFrameNanos, children = children.filterNotNull()) }

    private fun groupNode(id: String, label: String, vararg children: TimingNode?): TimingNode? {
        val present = children.filterNotNull()
        return if (present.isEmpty()) null else TimingNode(id, label, present.sumOf { it.meanNanos }, children = present)
    }

    private fun textNode(id: String, label: String, text: String, vararg children: TimingNode?) =
        TimingNode(id, label, text = text, children = children.filterNotNull())

    private fun cpuNode(work: CpuWorkSummary): TimingNode {
        val zones = work.zones
        fun zone(id: String, label: String, zone: Zone, vararg children: TimingNode?) =
            zoneNode(id, label, zones[zone.text], *children)

        val minecraft = zoneNode(
            "cpu-minecraft", "Minecraft", work.mcWork,
            zone(
                "cpu-extract", "Extract", Zone.EXTRACT,
                zone("cpu-extract-level", "Level", Zone.EXTRACT_LEVEL),
                zone("cpu-extract-gui", "GUI", Zone.EXTRACT_GUI),
            ),
            zone(
                "cpu-world", "World", Zone.WORLD,
                zone("cpu-world-features", "Features", Zone.WORLD_FEATURES),
                zone("cpu-world-prepare", "Prepare", Zone.WORLD_PREPARE),
            ),
            zone("cpu-gui", "GUI", Zone.GUI),
            zone("cpu-update", "Update", Zone.UPDATE),
            zone("cpu-tasks", "Tasks", Zone.TASKS),
        )
        val lumina = zone(
            "cpu-lumina", "Lumina RT", Zone.LUMINA,
            zone(
                "cpu-accel", "Acceleration structures", Zone.ACCEL,
                zone("cpu-accel-be", "Block entities", Zone.BLOCK_ENTITY_CAPTURE),
                zone("cpu-accel-ent", "Entities", Zone.ENTITY_CAPTURE),
                zone("cpu-accel-part", "Particles", Zone.PARTICLE_CAPTURE),
                zone("cpu-accel-pack", "Feature pack", Zone.ACCEL_FEATURES),
                zone("cpu-accel-blas", "BLAS", Zone.ACCEL_BLAS),
                zone("cpu-accel-land", "Section landing", Zone.ACCEL_LAND),
                zone("cpu-accel-record", "BLAS build record", Zone.ACCEL_RECORD),
                zone("cpu-accel-tlas", "TLAS", Zone.ACCEL_TLAS),
                zone("cpu-accel-grow", "Grow", Zone.ACCEL_GROW),
            ),
            zone(
                "cpu-gi", "Global illumination", Zone.GI,
                zone("cpu-gi-lights", "Lights", Zone.GI_LIGHTS),
                zone("cpu-gi-bind", "Bindings", Zone.GI_BINDINGS),
                zone("cpu-gi-cmd", "Command", Zone.GI_COMMAND),
                zone("cpu-gi-rec", "Record", Zone.GI_DISPATCH_RECORD),
                zone("cpu-gi-submit", "Submit", Zone.GI_SUBMIT),
            ),
            zone("cpu-dlss", "DLSS", Zone.DLSS),
            zone("cpu-sections", "Section upload", Zone.UPLOAD),
            zone("cpu-reclaim", "Reclaim", Zone.ACCEL_RECLAIM),
            zone("cpu-composite", "Composite", Zone.COMPOSITE),
        )
        val worst = work.peak?.let { peak ->
            fun metric(zone: Zone) = peak.metrics[zone.text] ?: 0L
            TimingNode(
                "cpu-worst", "Worst frame", peak.work.cpuWorkNanos,
                children = listOf(
                    TimingNode(
                        "cpu-worst-minecraft", "Minecraft", peak.work.mcWorkNanos,
                        children = listOf(TimingNode("cpu-worst-extract", "Extract", metric(Zone.EXTRACT))),
                    ),
                    TimingNode(
                        "cpu-worst-lumina", "Lumina RT", metric(Zone.LUMINA),
                        children = listOf(
                            TimingNode(
                                "cpu-worst-accel", "Acceleration structures", metric(Zone.ACCEL),
                                children = listOf(TimingNode("cpu-worst-blas", "BLAS", metric(Zone.ACCEL_BLAS))),
                            ),
                        ),
                    ),
                ),
            )
        }
        return TimingNode(
            "cpu", "CPU work", work.cpuWork.meanNanos, work.cpuWork.maxFrameNanos,
            children = listOfNotNull(minecraft, lumina, worst),
        )
    }

    private fun syncNode(work: CpuWorkSummary): TimingNode {
        val zones = work.zones
        return TimingNode(
            "sync", "Sync / wait", work.syncWait.meanNanos, work.syncWait.maxFrameNanos,
            children = listOfNotNull(
                zoneNode("sync-wait", "GPU wait", zones[Zone.SUBMIT_WAIT.text]),
                zoneNode("sync-submit", "Submit record", work.submitRec),
                zoneNode("sync-present", "Present", zones[Zone.PRESENT.text]),
                zoneNode("sync-acquire", "Acquire", zones[Zone.ACQUIRE.text]),
                zoneNode("sync-limiter", "Frame limiter", zones[Zone.LIMITER.text]),
            ),
        )
    }

    private fun gpuNode(
        gpu: Map<String, CpuZoneSummary>,
        giGpu: Map<String, CpuZoneSummary>,
        gpuFrame: CpuZoneSummary?,
        peak: PeakGpuFrame?,
    ): TimingNode {
        fun frame(id: String, label: String, key: String, vararg children: TimingNode?) =
            zoneNode(id, label, gpu[key], *children)

        fun gi(id: String, label: String, key: String, vararg children: TimingNode?) =
            zoneNode(id, label, giGpu[key], *children)

        val worldGrid = groupNode(
            "gpu-gi-world-grid", "World grid",
            gi("gpu-gi-world-grid-resize", "Resize", "g-world-grid-resize"),
            gi("gpu-gi-world-grid-resolve", "Resolve", "g-world-grid-resolve"),
        )
        val setup = groupNode(
            "gpu-gi-setup", "Setup and output",
            gi("gpu-gi-prep", "Prep", Zone.GPU_GI_PREP.text),
            gi("gpu-gi-depth", "Primary depth", "g-primary-depth"),
            gi("gpu-gi-sky", "Sky cache", Zone.GPU_SKY_CACHE.text),
            gi("gpu-gi-specular", "Specular motion", "g-specular-motion"),
            gi("gpu-gi-exposure", "Exposure", Zone.GPU_EXPOSURE.text),
            gi("gpu-gi-copy", "Copy", Zone.GPU_COPY.text),
        )
        val bounceHops = Array(PathWave.HOP_ZONES.size) { index ->
            val hop = index + 1
            gi("gpu-gi-paths-hop-$hop", "Hop $hop", PathWave.HOP_ZONES[index])
        }
        val globalIllumination = gi(
            "gpu-gi", "Global illumination", Zone.GPU_GI.text,
            gi("gpu-gi-camera", "Camera rays", "g-wave-camera"),
            gi(
                "gpu-gi-lights", "Light tables", Zone.GPU_NEE_AT.text,
                gi("gpu-gi-lights-sky", "Sky", "g-nee-environment"),
                gi("gpu-gi-lights-bake", "Bake", "g-nee-bake"),
            ),
            gi(
                "gpu-gi-paths", "Path tracing", Zone.GPU_PATHS.text,
                gi("gpu-gi-paths-primary", "Primary", "g-wave-primary"),
                gi("gpu-gi-paths-shadow-primary", "Primary shadows", "g-wave-shadow-primary"),
                gi("gpu-gi-paths-bounce", "Bounces", "g-wave-bounce", *bounceHops),
                gi("gpu-gi-paths-resolve", "Resolve", "g-wave-resolve"),
            ),
            worldGrid,
            setup,
        )
        val accel = frame(
            "gpu-as", "Acceleration build", Zone.GPU_ACCEL.text,
            frame("gpu-as-meta", "Metadata", Zone.GPU_ACCEL_METADATA.text),
            frame("gpu-as-tlas", "TLAS", Zone.GPU_ACCEL_TLAS.text),
        )
        val dlss = frame(
            "gpu-dlss", "DLSS", "g-dlss-total",
            frame("gpu-dlss-motion", "Motion", "g-dlss-motion"),
            frame("gpu-dlss-fg-start", "FG start", "g-dlss-fg-start"),
            frame("gpu-dlss-rr", "Ray reconstruction", "g-dlss-rr"),
            frame("gpu-dlss-sr", "Super resolution", "g-dlss-sr"),
            frame("gpu-dlss-output-copy", "Output copy", "g-dlss-output-copy"),
            frame("gpu-dlss-fg-end", "FG end", "g-dlss-fg-end"),
        )
        val worst = peak?.let {
            fun metric(key: String) = it.metrics[key] ?: 0L
            TimingNode(
                "gpu-worst", "Worst frame", it.frameNanos,
                children = listOf(
                    TimingNode("gpu-worst-gi", "Global illumination", metric(Zone.GPU_GI.text)),
                    TimingNode("gpu-worst-as", "Acceleration build", metric(Zone.GPU_ACCEL.text)),
                    TimingNode("gpu-worst-dlss", "DLSS", metric("g-dlss-total")),
                ),
            )
        }
        return TimingNode(
            "gpu", "GPU", gpuFrame?.meanNanos ?: 0L, gpuFrame?.maxFrameNanos,
            children = listOfNotNull(
                frame("gpu-raster", "Raster", Zone.GPU_WORLD.text),
                frame("gpu-blit", "Copy", Zone.GPU_BLIT.text),
                globalIllumination,
                accel,
                dlss,
                frame("gpu-composite", "Composite", Zone.GPU_COMPOSITE.text),
                worst,
            ),
        )
    }

    private fun detailsNode(
        hud: Hud,
        gpuSamples: Int,
        gpuLag: Long?,
        snapshot: Profiler.ProfileSnapshot,
        captureStatus: String?,
        frameMeanNanos: Long,
    ): TimingNode {
        val sampling = textNode(
            "details-gpu", "GPU samples", "$gpuSamples",
            textNode("details-gpu-lag", "Lag", "${gpuLag ?: "-"} frames"),
            textNode("details-gpu-pending", "Pending", "${snapshot.pendingGpuSpans}"),
            textNode("details-gpu-dropped", "Dropped", "${snapshot.droppedGpuSpans}"),
        )
        val features = hud.lastAccelStats?.let { stats ->
            textNode(
                "details-features", "Feature triangles",
                "${stats.worldFeatureTris} / ${stats.viewerFeatureTris}",
                textNode("details-features-world", "World", "${stats.worldFeatureTris}"),
                textNode("details-features-viewer", "Viewer", "${stats.viewerFeatureTris}"),
                textNode("details-features-textures", "Texture slots", "${stats.textureUsed} / ${stats.textureCapacity}"),
            )
        }
        return TimingNode(
            "details", "Details",
            children = listOfNotNull(
                sampling,
                allocationNode(hud.recentAllocs, frameMeanNanos),
                features,
                captureStatus?.let { textNode("details-capture", "Capture", it) },
            ),
        )
    }

    private fun allocationNode(recentAllocs: Collection<AllocSample>, frameMeanNanos: Long): TimingNode? {
        if (threadAllocBean == null || recentAllocs.isEmpty()) return null
        val count = recentAllocs.size
        var totalBytes = 0L
        val zoneBytes = LongArray(allocScopes.size)
        for (sample in recentAllocs) {
            totalBytes += sample.bytes
            for (index in zoneBytes.indices) zoneBytes[index] += sample.zoneBytes[index]
        }
        val meanFrameBytes = totalBytes / count
        val framesPerSecond = if (frameMeanNanos > 0L) NANOS_PER_SECOND.toDouble() / frameMeanNanos else 0.0
        fun kibPerFrame(bytes: Long) = bytes / count / BYTES_PER_KIB
        val zones = zoneBytes.indices.map { index ->
            textNode("details-alloc-$index", allocScopes[index].label, "${kibPerFrame(zoneBytes[index])} KB/f")
        }
        val other = textNode(
            "details-alloc-other", "other",
            "${kibPerFrame((totalBytes - zoneBytes.sum()).coerceAtLeast(0L))} KB/f",
        )
        return TimingNode(
            "details-alloc", "Thread allocation",
            text = String.format(Locale.ROOT, "%.1f MB/s", meanFrameBytes / BYTES_PER_MIB * framesPerSecond),
            children = zones + other,
        )
    }


    private data class State(
        val context: VulkanContext,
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
    val zones: Map<String, CpuZoneSummary>,
    val peak: PeakCpuFrame?,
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

internal fun summarizeCpuWork(frames: Map<Long, Object2LongMap<String>>): CpuWorkSummary {
    val totals = ZoneTotals()
    var peak: PeakCpuFrame? = null
    var cpuWorkSum = 0L
    var cpuWorkMax = 0L
    var mcWorkSum = 0L
    var mcWorkMax = 0L
    var syncWaitSum = 0L
    var syncWaitMax = 0L
    var submitRecSum = 0L
    var submitRecMax = 0L
    var count = 0
    for ((frameId, frame) in frames) {
        if (LuminaFrameProfiler.Zone.FRAME.text !in frame) continue
        totals.add(frame)
        count++
        val work = computeCpuFrameWork(
            frameNanos = frame.getLong(LuminaFrameProfiler.Zone.FRAME.text),
            luminaNanos = frame.getLong(LuminaFrameProfiler.Zone.LUMINA.text),
            submitNanos = frame.getLong(LuminaFrameProfiler.Zone.SUBMIT.text),
            submitWaitNanos = frame.getLong(LuminaFrameProfiler.Zone.SUBMIT_WAIT.text),
            presentNanos = frame.getLong(LuminaFrameProfiler.Zone.PRESENT.text),
            acquireNanos = frame.getLong(LuminaFrameProfiler.Zone.ACQUIRE.text),
            limiterNanos = frame.getLong(LuminaFrameProfiler.Zone.LIMITER.text),
        )
        cpuWorkSum += work.cpuWorkNanos
        if (peak == null || work.cpuWorkNanos > cpuWorkMax) {
            cpuWorkMax = work.cpuWorkNanos
            peak = PeakCpuFrame(frameId, work, frame)
        }
        mcWorkSum += work.mcWorkNanos
        if (work.mcWorkNanos > mcWorkMax) mcWorkMax = work.mcWorkNanos
        syncWaitSum += work.syncWaitNanos
        if (work.syncWaitNanos > syncWaitMax) syncWaitMax = work.syncWaitNanos
        submitRecSum += work.submitRecNanos
        if (work.submitRecNanos > submitRecMax) submitRecMax = work.submitRecNanos
    }
    val divisor = count.coerceAtLeast(1)
    return CpuWorkSummary(
        cpuWork = CpuZoneSummary(cpuWorkSum / divisor, cpuWorkMax),
        mcWork = CpuZoneSummary(mcWorkSum / divisor, mcWorkMax),
        syncWait = CpuZoneSummary(syncWaitSum / divisor, syncWaitMax),
        submitRec = CpuZoneSummary(submitRecSum / divisor, submitRecMax),
        zones = totals.summary(),
        peak = peak,
    )
}

internal class ProfileFrameWindow {
    private class Entry(val timestampNanos: Long) : Object2LongOpenHashMap<String>()

    private val frames = LinkedHashMap<Long, Entry>()

    fun add(span: ProfileSpan, now: Long) {
        val entry = frames.getOrPut(span.frame) { Entry(now) }
        entry.addTo(span.label.name, span.durationNanos)
    }

    fun valuesByFrame(): Map<Long, Object2LongMap<String>> = frames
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

internal object CaptureKey {
    private val key = KeyMapping(
        "key.lumina.capture", InputConstants.KEY_F8, ConfigPanel.KEY_CATEGORY,
    )

    fun install() {
        KeyMappingHelper.registerKeyMapping(key)
        ClientTickEvents.END_CLIENT_TICK.register { minecraft ->
            while (key.consumeClick()) {
                minecraft.player?.sendSystemMessage(Component.literal(LuminaFrameProfiler.toggleCapture()))
            }
        }
    }
}

internal class TimingNode(
    val id: String,
    val label: String,
    val meanNanos: Long = 0L,
    val maxNanos: Long? = null,
    val text: String? = null,
    val children: List<TimingNode> = emptyList(),
)

internal class TimingReport(
    val frameMeanNanos: Long,
    val frameMaxNanos: Long,
    val gpuBound: Boolean,
    val cpu: TimingNode,
    val sync: TimingNode,
    val gpu: TimingNode,
    val details: TimingNode,
) {
    val fps: Double get() = if (frameMeanNanos > 0L) NANOS_PER_SECOND / frameMeanNanos else 0.0

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000.0
    }
}
