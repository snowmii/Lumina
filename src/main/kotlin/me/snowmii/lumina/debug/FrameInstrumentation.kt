package me.snowmii.lumina.debug

import com.sun.management.ThreadMXBean
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.debug.GpuBreadcrumbs
import me.snowmii.lumina.vk.debug.Profiler
import me.snowmii.lumina.vk.debug.Profiler.ProfileLabel
import me.snowmii.lumina.vk.debug.Profiler.ProfileSpan
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents
import org.lwjgl.vulkan.VkCommandBuffer
import org.slf4j.LoggerFactory
import java.lang.management.ManagementFactory

object FrameInstrumentation {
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
        GPU_LUMINA("g-lumina"), GPU_ACCEL("g-accel"),
        GPU_INPUT("g-input-transitions"), GPU_OVERLAY_DEPTH("g-overlay-depth"), GPU_COMPOSITE("g-composite"),
        GPU_ACCEL_METADATA("g-accel-meta"), GPU_ACCEL_TLAS("g-accel-tlas"),
        GPU_SKY_CACHE("g-sky-cache"),
        GPU_GI_PREP("g-gi-prep"),
        GPU_PATHS("g-paths"), GPU_EXPOSURE("g-exposure"), GPU_NEE_AT("g-nee-at"),
        GPU_COPY("g-copy"),
    }

    private val logger = LoggerFactory.getLogger("lumina-profiler")
    private val threadAllocBean: ThreadMXBean? = (ManagementFactory.getThreadMXBean() as? ThreadMXBean)
        ?.takeIf { it.isThreadAllocatedMemorySupported && it.isThreadAllocatedMemoryEnabled }
    private val noopScope = Profiler.Scope {}

    internal class AllocSample(
        val timestampNanos: Long,
        val bytes: Long,
        val zoneBytes: LongArray,
        val stats: AccelCaptureStats?,
    )

    internal class AllocScope(val label: String, vararg val zones: Zone) : Profiler.Scope {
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

    internal val allocScopes = arrayOf(
        AllocScope("ext", Zone.EXTRACT_LEVEL), AllocScope("gui", Zone.EXTRACT_GUI, Zone.GUI),
        AllocScope("world", Zone.WORLD), AllocScope("be", Zone.BLOCK_ENTITY_CAPTURE),
        AllocScope("ent", Zone.ENTITY_CAPTURE), AllocScope("part", Zone.PARTICLE_CAPTURE),
        AllocScope("pack", Zone.ACCEL_FEATURES), AllocScope("blas", Zone.ACCEL_BLAS),
        AllocScope("gi", Zone.GI), AllocScope("sect", Zone.UPLOAD),
    )
    private val allocScopesByZone = arrayOfNulls<AllocScope>(Zone.entries.size).also { byZone ->
        for (scope in allocScopes) for (zone in scope.zones) byZone[zone.ordinal] = scope
    }
    internal val hasThreadAlloc: Boolean get() = threadAllocBean != null

    private val jfrFrames = java.lang.Boolean.getBoolean("lumina.profile.jfr")
    private var frameEvent: CpuFrameEvent? = null
    private var hud: TimingHud? = null
    private var measuringThisFrame = false
    private var hudThisFrame = false
    private var observingThisFrame = false
    private var frameAllocStart = 0L
    private var frameAccelStats: AccelCaptureStats? = null
    private var lastFrameNanos = 0L
    private var frame = 0L

    @Volatile
    private var state: State? = null
    private var frameCpu: Profiler.Scope? = null
    private var worldCpu: Profiler.Scope? = null
    private var updateCpu: Profiler.Scope? = null
    private var extractCpu: Profiler.Scope? = null
    private var renderCpu: Profiler.Scope? = null
    private var frameGpu: Profiler.GpuSpan? = null
    private var worldGpu: Profiler.GpuSpan? = null

    fun install() {
        ClientLifecycleEvents.CLIENT_STOPPING.register {
            CaptureController.finishOnStop()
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

    fun toggleCapture(): String = CaptureController.toggle(profilerAvailable = state != null)

    @JvmStatic
    fun beginFrame() {
        val now = System.nanoTime()
        BenchmarkRunner.tick(now)
        val interval = if (lastFrameNanos > 0L) now - lastFrameNanos else 0L
        if (interval > 0L && frame > 0L) CaptureController.recordFrameInterval(frame - 1L, interval)
        lastFrameNanos = now

        val active = state ?: return
        if (BenchmarkRunner.handleFinishedCapture()) return
        val activeHud = hud?.takeIf { it.isObserved(now) }
        hud = activeHud
        hudThisFrame = activeHud != null
        observingThisFrame = CaptureController.isActive || hudThisFrame
        measuringThisFrame = observingThisFrame || BenchmarkRunner.isMeasuring || jfrFrames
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
            BenchmarkRunner.recordGpuSnapshot(snapshot)
            activeHud?.record(now, frameId, interval, snapshot)
            CaptureController.accept(snapshot, active.gpuElapsedNanos)
            BenchmarkRunner.afterCaptureAccept()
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
            if (stats == null) CaptureController.recordFrameAlloc(frameId, totalAlloc)
            else CaptureController.recordAccel(frameId, stats)
            val activeHud = hud
            if (hudThisFrame && activeHud != null) {
                activeHud.frameAllocation = AllocSample(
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
    internal fun isCapturing(): Boolean = CaptureController.isActive
    internal fun isObserving(): Boolean = observingThisFrame
    internal fun isRecordingCapture(): Boolean = CaptureController.isRecording

    @JvmStatic
    fun captureCpu(zone: Zone): Profiler.Scope =
        if (isCapturing()) cpu(zone) else noopScope

    internal fun finishCaptureOnWorldExit() = CaptureController.finishOnWorldExit()

    internal fun recordSettings(settings: GpuCaptureSettings) = CaptureController.recordSettings(currentFrameId(), settings)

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
        val active = hud ?: TimingHud().also { hud = it }
        active.observe(now, frame)
        return active.report(now, frame - 1L)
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
