package me.snowmii.lumina.debug

import me.snowmii.lumina.Lumina
import me.snowmii.lumina.engine.gi.BounceStepTiming
import me.snowmii.lumina.engine.gi.HardwarePathTracer
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.setting.ReflectionGuideMode
import me.snowmii.lumina.setting.SelfMode
import me.snowmii.lumina.setting.SubsurfaceMode
import me.snowmii.lumina.setting.TonemapOperator
import me.snowmii.lumina.setting.WaterNormalMode
import me.snowmii.lumina.setting.enumById
import me.snowmii.lumina.setting.id
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.minecraft.client.CameraType
import net.minecraft.client.Minecraft
import net.minecraft.server.MinecraftServer
import net.minecraft.world.level.gamerules.GameRules
import org.slf4j.LoggerFactory
import java.awt.image.BufferedImage
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.math.pow

internal object ReferenceScenario {
    private val logger = LoggerFactory.getLogger("lumina-reference")
    private val directory = System.getProperty("lumina.reference.directory")?.let { Path.of(it) }
    private val referenceFrames = Integer.getInteger("lumina.reference.frames", 1024)
    private val measureFrames = Integer.getInteger("lumina.reference.measure", 120)
    private val warmupFrames = Integer.getInteger("lumina.reference.warmup", 90)
    private val settleSeconds = Integer.getInteger("lumina.reference.settleSeconds", 10)
    private val saveMovingRawFlag = java.lang.Boolean.getBoolean("lumina.reference.saveMovingRaw")
    private val dayTime = System.getProperty("lumina.reference.time")
    private val freezeTicks = System.getProperty("lumina.reference.freeze", "true").toBoolean()
    private val advanceTime = java.lang.Boolean.getBoolean("lumina.reference.advanceTime")
    private val viewSpec = System.getProperty("lumina.reference.views").orEmpty()
    private val namedViews = mapOf(
        "lantern" to "103.9469,-57.9375,-135.1685,-74.4355,7.2349",
        "sunroom" to "23.5376,-59.0,23.7,122.534,1.005",
        "wall" to "22.78,-59.0,33.897,-90.7,-0.4",
        "corridor" to "18.859,-59.0,-6.355,0.5,3.1",
        "redstone" to "241.376,-56.0,-106.383,91.6,11.5",
        "softedge" to "250.141,-56.011,-113.493,-89.5,5.0",
        "prismarine" to "-34.011,-47.0,50.578,-3.7,0.8",
        "dim" to "21.298,-59.0,45.113,114.1,6.9",
    )
    private val GPU_FRAME = LuminaFrameProfiler.Zone.GPU_FRAME.text
    private val GPU_GI = LuminaFrameProfiler.Zone.GPU_GI.text
    private val GPU_NEE_AT = LuminaFrameProfiler.Zone.GPU_NEE_AT.text
    var worldFeaturesVisible = true
        private set
    private val knobs: Map<String, Pair<() -> Any, (String) -> Unit>> = mapOf(
        "features" to ({ worldFeaturesVisible } to { v -> worldFeaturesVisible = v.flag() }),
        "self" to ({ LuminaConfig.selfMode.id } to { v -> LuminaConfig.selfMode = enumById<SelfMode>(v) }),
        "neeAt" to ({ LuminaConfig.neeAt } to { v -> LuminaConfig.neeAt = v.flag() }),
        "referenceMode" to ({ LuminaConfig.referenceMode } to { v -> LuminaConfig.referenceMode = v.flag() }),
        "referenceSamples" to ({ LuminaConfig.referenceSamples } to { v -> LuminaConfig.referenceSamples = v.toInt() }),
        "diffuse" to ({ LuminaConfig.diffuseMaxBounces } to { v -> LuminaConfig.diffuseMaxBounces = v.toInt() }),
        "bounces" to ({ LuminaConfig.maxBounces } to { v -> LuminaConfig.maxBounces = v.toInt() }),
        "spp" to ({ LuminaConfig.samplesPerPixel } to { v -> LuminaConfig.samplesPerPixel = v.toInt() }),
        "mipBias" to ({ LuminaConfig.mipBias } to { v -> LuminaConfig.mipBias = v.flag() }),
        "roulette" to ({ LuminaConfig.russianRoulette } to { v -> LuminaConfig.russianRoulette = v.flag() }),
        "irradianceCache" to ({ LuminaConfig.irradianceCache } to { v -> LuminaConfig.irradianceCache = v.flag() }),
        "reflguides" to ({ LuminaConfig.reflectionGuides.id } to { v ->
            LuminaConfig.reflectionGuides = enumById<ReflectionGuideMode>(v)
        }),
        "neeBounce" to ({ LuminaConfig.neeMaxBounce } to { v -> LuminaConfig.neeMaxBounce = v.toInt() }),
        "shaderDir" to ({ "classpath" } to { v ->
            HardwarePathTracer.reloadShaders(v.takeUnless { it == "classpath" }?.let { Path.of(it) })
        }),
        "subsurface" to ({ LuminaConfig.subsurface.id } to { v -> LuminaConfig.subsurface = enumById<SubsurfaceMode>(v) }),
        "waterNormal" to ({ LuminaConfig.waterNormal.id } to { v -> LuminaConfig.waterNormal = enumById<WaterNormalMode>(v) }),
        "tonemap" to ({ LuminaConfig.tonemapOperator.id } to { v -> LuminaConfig.tonemapOperator = enumById<TonemapOperator>(v) }),
        "hdr" to ({ LuminaConfig.hdrEnabled } to { v -> LuminaConfig.hdrEnabled = v.flag() }),
    )
    private val retiredKnobs = setOf("tyndall", "lightLines", "tyndallDensity", "waterDensity", "sharc")
    private fun String.flag() = this == "1" || this == "true"

    private val configs = (System.getProperty("lumina.reference.configs") ?: "bsdf:neeAt=0;nee-at:neeAt=1")
        .split(';').filter { it.isNotBlank() }.map { spec ->
            val name = spec.substringBefore(':')
            name to spec.substringAfter(':', "").split(',').filter { it.isNotBlank() }.mapNotNull {
                val (key, value) = it.split('=', limit = 2)
                if (key in retiredKnobs) return@mapNotNull null
                require(key in knobs) { "Unknown reference knob '$key' (known: ${knobs.keys})" }
                key to value
            }.toMap()
        }

    private val capturesSelf = configs.any { "self" in it.second }
    private val motion = System.getProperty("lumina.reference.motion", "true").toBoolean()
    private const val MOTION_SETTLE = 150
    private val MOTION_FRAMES = Integer.getInteger("lumina.reference.strafeFrames", 60).coerceAtLeast(2)
    private val MOTION_STRAFE = System.getProperty("lumina.reference.strafe", "3").toDouble()
    private var saveMovingRaw = false
    private const val AFTER_FRAMES = 256
    private val GHOST_FRAMES = intArrayOf(1, 2, 4, 8, 16, 32, 64, 128)
    private const val FLICKER_FROM = 192
    private const val SETTLED_FROM = 224
    private const val FLASH_TILE = 32

    private enum class Phase { START, SETTLE, REFERENCE, WARMUP, MEASURE, MOTION_A, MOTION_MOVE, MOTION_AFTER, DONE }

    private var phase = Phase.START
    private var views = emptyList<DoubleArray>()
    private var view = 0
    private var config = 0
    private var phaseStart = 0L
    private var count = 0
    private var width = 0
    private var height = 0
    private var renderWidth = 0
    private var renderHeight = 0
    private var sum = DoubleArray(0)
    private var reference = FloatArray(0)
    private var exposure = 1.0
    private var last: FloatArray? = null
    private val errors = ArrayList<Double>()
    private val brightness = ArrayList<Double>()
    private val invalid = LongArray(4)
    private var invalidFrames = 0
    private var invalidHits = IntArray(0)
    private val gpuMs = linkedMapOf(GPU_FRAME to ArrayList<Double>(), GPU_GI to ArrayList(), GPU_NEE_AT to ArrayList())
    private val wallMs = ArrayList<Double>()
    private var lastTick = 0L
    private val rows = ArrayList<String>()
    private val zoneRows = ArrayList<String>()
    private val stepRows = ArrayList<String>()
    private var stepsAtMeasureStart: BounceStepTiming.Totals? = null
    private val shots = java.util.concurrent.ConcurrentHashMap<Int, FloatArray>()
    private var motionColumns = ""
    @Volatile
    private var shotWidth = 0
    private var original: Map<String, String> = emptyMap()

    private var savedVsync: Boolean? = null
    private var savedFramerateLimit: Int? = null
    private var savedPauseOnLostFocus: Boolean? = null
    private var commandBlocksDisabledOn: MinecraftServer? = null
    private var measureSum = DoubleArray(0)
    private var measureSamples = 0

    val active: Boolean get() = directory != null && phase != Phase.DONE

    private val perfOnly = java.lang.Boolean.getBoolean("lumina.reference.perf")

    init {
        if (directory != null && dayTime != null) ServerLifecycleEvents.SERVER_STOPPING.register(::restoreCommandBlocks)
    }

    @JvmStatic
    fun wantsRadiance(): Boolean = active && !perfOnly && (
        phase == Phase.MEASURE ||
            (phase == Phase.REFERENCE && !(LuminaConfig.referenceMode && HardwarePathTracer.referenceSamples() < LuminaConfig.referenceSamples)) ||
            (saveMovingRawFlag && phase == Phase.MOTION_MOVE && (count >= MOTION_FRAMES / 2 - 1 || saveMovingRaw))
        )

    fun rendered(width: Int, height: Int) {
        renderWidth = width
        renderHeight = height
    }

    fun recordGpu(zone: String, nanos: Long) {
        if (phase == Phase.MEASURE) gpuMs.getOrPut(zone) { ArrayList() }.add(nanos / 1e6)
    }

    fun tick(now: Long) {
        if (!active) return
        val mc = Minecraft.getInstance()
        val player = mc.player ?: return
        val server = mc.singleplayerServer ?: return
        mc.framerateLimitTracker.onInputReceived()
        if (phase == Phase.MEASURE && lastTick != 0L) wallMs += (now - lastTick) / 1e6
        lastTick = now
        when (phase) {
            Phase.START -> {
                views = viewSpec.split(';').map { it.trim() }.filter { it.isNotBlank() }
                    .flatMap { if (it == "all") namedViews.values.toList() else listOf(namedViews[it] ?: it) }
                    .map { v -> v.split(',').map { it.trim().toDouble() }.toDoubleArray() }
                    .ifEmpty {
                        listOf(
                            doubleArrayOf(
                                player.x,
                                player.y,
                                player.z,
                                player.yRot.toDouble(),
                                player.xRot.toDouble(),
                            ),
                        )
                    }
                savedVsync = mc.options.enableVsync().get()
                savedFramerateLimit = mc.options.framerateLimit().get()
                savedPauseOnLostFocus = mc.options.pauseOnLostFocus
                mc.options.enableVsync().set(false)
                mc.options.framerateLimit().set(260)
                mc.options.pauseOnLostFocus = false
                if (capturesSelf) mc.options.cameraType = CameraType.FIRST_PERSON
                server.execute {
                    if (dayTime != null && server.gameRules.get(GameRules.COMMAND_BLOCKS_WORK)) {
                        server.gameRules.set(GameRules.COMMAND_BLOCKS_WORK, false, server)
                        commandBlocksDisabledOn = server
                    }
                    val gameMode = if (capturesSelf) "creative" else "spectator"
                    for (command in listOfNotNull(
                        "gamemode $gameMode @a",
                        "gamerule advance_time $advanceTime",
                        "gamerule advance_weather false",
                        "weather clear",
                        dayTime?.let { "time set $it" },
                        "tick freeze".takeIf { freezeTicks },
                    )) {
                        server.commands.performPrefixedCommand(server.createCommandSourceStack(), command)
                    }
                }
                original = knobs.mapValues { (_, knob) ->
                    knob.first().let { if (it is Boolean) (if (it) "1" else "0") else it.toString() }
                }
                setConfig(configs[0].second)
                startView(now)
            }

            Phase.SETTLE -> {
                hold(mc)
                HardwarePathTracer.discardRadiance()
                if (now - phaseStart >= settleSeconds * 1_000_000_000L) {
                    setConfig(configs[0].second)
                    if (perfOnly) {
                        config = 0; startConfig(now); return
                    }
                    begin(Phase.REFERENCE, now)
                    HardwarePathTracer.discardRadiance()
                }
            }

            Phase.REFERENCE -> {
                hold(mc)
                if (LuminaConfig.referenceMode && HardwarePathTracer.referenceSamples() < LuminaConfig.referenceSamples) {
                    HardwarePathTracer.discardRadiance()
                    return
                }
                val frame = poll() ?: return
                if (referenceFrames == 1) reference = frame else {
                    for (i in frame.indices) sum[i] += frame[i]
                    if (++count < referenceFrames) return
                    reference = FloatArray(sum.size) { (sum[it] / count).toFloat() }
                }
                exposure = 0.18 / reference.average().coerceAtLeast(1e-12)
                write("v${view}_reference", reference)
                if (LuminaConfig.referenceMode) logger.info("Saved reference at {} spp", HardwarePathTracer.referenceSamples())
                config = 0
                startConfig(now)
            }

            Phase.WARMUP -> {
                hold(mc)
                HardwarePathTracer.discardRadiance()
                if (++count >= warmupFrames) {
                    begin(Phase.MEASURE, now)
                    HardwarePathTracer.discardRadiance()
                }
            }

            Phase.MEASURE -> {
                hold(mc)
                if (perfOnly) {
                    if (++count >= measureFrames) nextConfig(mc, now)
                    return
                }
                val frame = poll() ?: return
                if (measureSum.size != frame.size) measureSum = DoubleArray(frame.size)
                for (i in frame.indices) measureSum[i] += frame[i]
                measureSamples++
                if (++count < measureFrames) return
                saveDisplay(mc, "v${view}_${configs[config].first}_display")
                if (motion) begin(Phase.MOTION_A, now) else nextConfig(mc, now)
            }

            Phase.MOTION_A -> {
                place(player, 0.0)
                if (++count >= MOTION_SETTLE) begin(Phase.MOTION_MOVE, now)
            }

            Phase.MOTION_MOVE -> {
                if (saveMovingRawFlag) checkValidity()
                place(player, ++count / MOTION_FRAMES.toDouble())
                if (count == MOTION_FRAMES / 2) {
                    shoot(mc, -1)
                    if (saveMovingRawFlag) saveMovingRaw = true
                }
                if (count >= MOTION_FRAMES) {
                    val movingShot = shots[-1]
                    shots.clear()
                    if (movingShot != null) shots[-1] = movingShot
                    begin(Phase.MOTION_AFTER, now)
                }
            }

            Phase.MOTION_AFTER -> {
                place(player, 1.0)
                if (count < AFTER_FRAMES) {
                    val frame = ++count
                    if (frame in GHOST_FRAMES || frame >= FLICKER_FROM) shoot(mc, frame)
                    return
                }
                val expected = GHOST_FRAMES.size + (AFTER_FRAMES - FLICKER_FROM + 1)
                if (shots.size < expected && now - phaseStart < 60_000_000_000L) return
                motionColumns = scoreMotion()
                nextConfig(mc, now)
            }

            Phase.DONE -> Unit
        }
    }

    private fun nextConfig(mc: Minecraft, now: Long) {
        finishConfig()
        if (++config < configs.size) startConfig(now)
        else if (++view < views.size) startView(now)
        else finish(mc)
    }

    private fun place(player: net.minecraft.world.entity.player.Player, t: Double) {
        val v = views[view]
        val yaw = Math.toRadians(v[3])
        val back = (1.0 - t) * MOTION_STRAFE
        val x = v[0] + kotlin.math.cos(yaw) * back
        val z = v[2] + kotlin.math.sin(yaw) * back
        player.snapTo(x, v[1], z, v[3].toFloat(), v[4].toFloat())
        player.xo = x; player.yo = v[1]; player.zo = z
        player.yRotO = v[3].toFloat(); player.xRotO = v[4].toFloat()
    }


    private fun saveDisplay(mc: Minecraft, name: String) {
        val file = checkNotNull(directory).resolve("$name.png").toFile()
        net.minecraft.client.Screenshot.takeScreenshot(mc.gameRenderer.mainRenderTarget()) { image ->
            image.use { it.writeToFile(file) }
        }
    }

    private fun shoot(mc: Minecraft, frame: Int) {
        net.minecraft.client.Screenshot.takeScreenshot(mc.gameRenderer.mainRenderTarget()) { image ->
            image.use {
                shotWidth = it.width
                val luma = FloatArray(it.width * it.height)
                for (y in 0..<it.height) for (x in 0..<it.width) {
                    val argb = it.getPixel(x, y)
                    luma[y * it.width + x] = (0.2126f * ((argb shr 16) and 255) + 0.7152f * ((argb shr 8) and 255)
                        + 0.0722f * (argb and 255)) / 255f
                }
                shots[frame] = luma
            }
        }
    }

    private fun scoreMotion(): String {
        val settledFrames = (SETTLED_FROM..AFTER_FRAMES).mapNotNull { shots[it] }
        if (settledFrames.isEmpty()) return GHOST_FRAMES.joinToString(",") { "NaN" } + ",NaN,NaN,NaN"
        val settled = FloatArray(settledFrames[0].size)
        for (f in settledFrames) for (i in settled.indices) settled[i] += f[i] / settledFrames.size
        val settledMean = settled.average().coerceAtLeast(1e-6)
        fun mae(a: FloatArray, b: FloatArray): Double {
            val scale = settledMean / a.average().coerceAtLeast(1e-6)
            var total = 0.0
            for (i in a.indices) total += kotlin.math.abs(a[i] * scale - b[i])
            return total / a.size / settledMean
        }

        val name = configs[config].first
        writeLuma("v${view}_${name}_after1", shots[1])
        writeLuma("v${view}_${name}_settled", settled)
        writeLuma("v${view}_${name}_moving", shots[-1])
        val ghosts = GHOST_FRAMES.map { k -> shots[k]?.let { mae(it, settled) } ?: Double.NaN }
        val flicker = (FLICKER_FROM + 1..AFTER_FRAMES).mapNotNull { t ->
            val a = shots[t] ?: return@mapNotNull null
            val b = shots[t - 1] ?: return@mapNotNull null
            mae(a, b)
        }
        val perPixel = FloatArray(settled.size)
        var pairs = 0
        for (t in FLICKER_FROM + 1..AFTER_FRAMES) {
            val a = shots[t] ?: continue
            val b = shots[t - 1] ?: continue
            for (i in perPixel.indices) perPixel[i] += kotlin.math.abs(a[i] - b[i]) * 255f
            pairs++
        }
        if (pairs > 0) for (i in perPixel.indices) perPixel[i] /= pairs
        writeLuma("v${view}_${name}_flicker", FloatArray(perPixel.size) { perPixel[it] / 4f })
        val p99 = perPixel.sortedArray().let { it[((it.size - 1) * 0.99).toInt()] }
        val width = shotWidth
        val height = settled.size / width
        val tilesX = width / FLASH_TILE
        val tilesY = height / FLASH_TILE
        fun tiles(luma: FloatArray) = FloatArray(tilesX * tilesY) { t ->
            val x0 = t % tilesX * FLASH_TILE
            val y0 = t / tilesX * FLASH_TILE
            var sum = 0f
            for (y in y0..<y0 + FLASH_TILE) for (x in x0..<x0 + FLASH_TILE) sum += luma[y * width + x]
            sum * 255f / (FLASH_TILE * FLASH_TILE)
        }

        val flashes = ArrayList<Float>()
        var previous: FloatArray? = null
        for (t in FLICKER_FROM..AFTER_FRAMES) {
            val current = shots[t]?.let(::tiles)
            if (current != null && previous != null) for (i in current.indices) flashes += kotlin.math.abs(current[i] - previous[i])
            previous = current
        }
        val flashP99 = if (flashes.isEmpty()) Float.NaN else flashes.sorted()[((flashes.size - 1) * 0.99).toInt()]
        shots.clear()
        return (ghosts + (if (flicker.isEmpty()) Double.NaN else flicker.average()) + p99.toDouble() + flashP99.toDouble())
            .joinToString(",")
    }

    private fun startView(now: Long) {
        val v = views[view]
        val server = Minecraft.getInstance().singleplayerServer ?: return
        server.execute {
            server.commands.performPrefixedCommand(
                server.createCommandSourceStack(),
                "tp @a ${v[0]} ${v[1]} ${v[2]} ${v[3]} ${v[4]}",
            )
        }
        Minecraft.getInstance().player?.let { place(it, 1.0) }
        logger.info("Reference view {} at {}", view, v.joinToString())
        begin(Phase.SETTLE, now)
    }

    private fun startConfig(now: Long) {
        setConfig(configs[config].second)
        errors.clear(); brightness.clear(); gpuMs.values.forEach { it.clear() }; wallMs.clear()
        measureSum.fill(0.0); measureSamples = 0; last = null
        invalid.fill(0L); invalidFrames = 0; invalidHits.fill(0)
        begin(Phase.WARMUP, now)
    }

    private fun setConfig(config: Map<String, String>) {
        for ((key, knob) in knobs) knob.second(config[key] ?: original.getValue(key))
        Lumina.luminaRenderer.requestHistoryReset()
    }

    private fun begin(next: Phase, now: Long) {
        phase = next
        phaseStart = now
        count = 0
        sum.fill(0.0)
        if (next == Phase.MEASURE) stepsAtMeasureStart = HardwarePathTracer.bounceStepTotals()
        logger.info("Reference phase {} (view {}, config {})", next, view, configs.getOrNull(config)?.first)
    }

    private fun hold(mc: Minecraft) {
        val v = views[view]
        mc.player?.let { it.yRot = v[3].toFloat(); it.xRot = v[4].toFloat() }
    }

    private fun checkValidity() {
        HardwarePathTracer.pollRadiance()?.let { (frame, _) ->
            countInvalid(frame.nonFinite)
            if (saveMovingRaw && frame.rgb.size == width * height * 3) {
                saveMovingRaw = false
                write("v${view}_${configs[config].first}_moving_raw", frame.rgb)
            }
        }
    }

    private fun countInvalid(nonFinite: IntArray) {
        if (nonFinite.any { it > 0 }) invalidFrames++
        for (i in nonFinite.indices.take(invalid.size)) invalid[i] += nonFinite[i].toLong()
    }

    private fun poll(): FloatArray? {
        val (readback, size) = HardwarePathTracer.pollRadiance() ?: return null
        if (phase == Phase.MEASURE) {
            countInvalid(readback.nonFinite)
            if (invalidHits.size != readback.rgb.size / 3) invalidHits = IntArray(readback.rgb.size / 3)
            var bit = readback.invalidColor.nextSetBit(0)
            while (bit >= 0) {
                invalidHits[bit]++
                bit = readback.invalidColor.nextSetBit(bit + 1)
            }
        }
        val frame = readback.rgb
        if (size.first != width || size.second != height) {
            check(phase == Phase.REFERENCE && count == 0) { "Resolution changed during the reference run" }
            width = size.first
            height = size.second
            sum = if (referenceFrames > 1) DoubleArray(frame.size) else DoubleArray(0)
        }
        return frame
    }

    private fun relMse(frame: FloatArray): Double {
        var total = 0.0
        for (i in frame.indices) {
            val x = frame[i] * exposure
            val r = reference[i] * exposure
            total += (x - r) * (x - r) / (r * r + 1e-2)
        }
        return total / frame.size
    }

    private fun finishConfig() {
        val name = configs[config].first
        if (!perfOnly && measureSamples > 0) {
            val meanFrame = FloatArray(measureSum.size) { (measureSum[it] / measureSamples).toFloat() }
            errors += relMse(meanFrame)
            brightness += meanFrame.average() / reference.average().coerceAtLeast(1e-12)
            last = meanFrame
        }
        last?.let { write("v${view}_${if (name == "reference") "reference_sample" else name}", it) }
        if (invalidHits.any { it > 0 }) {
            val image = BufferedImage(width, height, BufferedImage.TYPE_BYTE_GRAY)
            for (y in 0..<height) for (x in 0..<width) {
                image.raster.setSample(x, y, 0, if (invalidHits[y * width + x] > 0) 255 else 0)
            }
            ImageIO.write(image, "png", checkNotNull(directory).resolve("v${view}_${name}_invalid.png").toFile())
        }
        fun List<Double>.mean() = if (isEmpty()) Double.NaN else average()
        fun List<Double>.p95() = if (isEmpty()) Double.NaN else sorted()[((size - 1) * 0.95).toInt()]
        val frame = gpuMs.getValue(GPU_FRAME)
        val gi = gpuMs.getValue(GPU_GI)
        val row = listOf(
            view, name, errors.mean(), brightness.mean(), frame.mean(), frame.p95(), gi.mean(), gi.p95(),
            gpuMs.getValue(GPU_NEE_AT).mean().let { if (it.isNaN()) 0.0 else it }, if (perfOnly) count else measureSamples,
            if (LuminaConfig.referenceMode) 1 else LuminaConfig.samplesPerPixel, LuminaConfig.maxBounces,
            renderWidth, renderHeight,
        ).joinToString(",") +
            (if (motion) ",$motionColumns" else "") + ",$invalidFrames," + invalid.joinToString(",")
        rows += row
        logger.info("Reference result {}", row)
        if (LuminaConfig.referenceMode) logger.info(
            "Reference accumulation {}/{} spp",
            HardwarePathTracer.referenceSamples(),
            LuminaConfig.referenceSamples,
        )
        for ((zone, ms) in gpuMs + ("wall" to wallMs)) {
            if (ms.isNotEmpty()) zoneRows += "$view,$name,$zone,${ms.mean()},${ms.p95()},${ms.size}"
        }
        recordBounceSteps(view, name, gpuMs.getValue(GPU_FRAME).size)
    }

    /** Each bounce step's share of lane time, and the path counters, over the measured frames. */
    private fun recordBounceSteps(view: Int, name: String, frames: Int) {
        val start = stepsAtMeasureStart ?: return
        val end = HardwarePathTracer.bounceStepTotals() ?: return
        val laneNanos = end.nanos[0] - start.nanos[0]
        if (laneNanos <= 0L || frames == 0) return
        for ((step, label) in BounceStepTiming.STEPS) {
            val nanos = end.nanos[step] - start.nanos[step]
            val lanes = end.lanes[step] - start.lanes[step]
            val share = nanos.toDouble() / laneNanos
            stepRows += "$view,$name,$label,$share,${lanes.toDouble() / frames}," +
                "${if (lanes > 0L) nanos.toDouble() / lanes else 0.0}"
        }
    }

    private fun finish(mc: Minecraft) {
        phase = Phase.DONE
        setConfig(original)
        savedVsync?.let { mc.options.enableVsync().set(it) }
        savedFramerateLimit?.let { mc.options.framerateLimit().set(it) }
        savedPauseOnLostFocus?.let { mc.options.pauseOnLostFocus = it }
        mc.singleplayerServer?.let { server ->
            server.execute {
                restoreCommandBlocks(server)
                for (command in listOf("gamerule advance_time true", "gamerule advance_weather true", "tick unfreeze")) {
                    server.commands.performPrefixedCommand(server.createCommandSourceStack(), command)
                }
            }
        }
        val out = checkNotNull(directory)
        Files.createDirectories(out)
        Files.writeString(
            out.resolve("summary.csv"),
            buildString {
                append("view,config,relmse,brightness_ratio,gpu_frame_ms,gpu_frame_ms_p95,gi_ms,gi_ms_p95,nee_at_ms,frames,spp,bounces,width,height")
                if (motion) append(GHOST_FRAMES.joinToString("") { ",ghost_$it" } + ",flicker,flicker_p99_levels,flash_p99_levels")
                append(",invalid_frames,invalid_color_px,invalid_normal_px,invalid_diffuse_px,invalid_specular_px")
                appendLine()
                rows.forEach(::appendLine)
            },
        )
        Files.writeString(
            out.resolve("zones.csv"),
            "view,config,zone,mean_ms,p95_ms,samples\n" +
                zoneRows.joinToString("") { it + "\n" },
        )
        if (stepRows.isNotEmpty()) Files.writeString(
            out.resolve("bounce-steps.csv"),
            "view,config,step,share,lanes_per_frame,ns_per_lane\n" + stepRows.joinToString("") { it + "\n" },
        )
        logger.info("Reference run saved to {}", out.toAbsolutePath())
        mc.stop()
    }

    private fun restoreCommandBlocks(server: MinecraftServer) {
        if (commandBlocksDisabledOn !== server) return
        server.gameRules.set(GameRules.COMMAND_BLOCKS_WORK, true, server)
        commandBlocksDisabledOn = null
    }

    private fun writeLuma(name: String, luma: FloatArray?) {
        val w = shotWidth
        if (luma == null || w <= 0) return
        val h = luma.size / w
        val image = BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY)
        for (y in 0..<h) for (x in 0..<w) {
            val v = (luma[y * w + x].coerceIn(0f, 1f) * 255 + 0.5f).toInt()
            image.raster.setSample(x, y, 0, v)
        }
        ImageIO.write(image, "png", checkNotNull(directory).resolve("$name.png").toFile())
    }

    private fun write(name: String, rgb: FloatArray) {
        val out = checkNotNull(directory)
        Files.createDirectories(out)
        val header = "PF\n$width $height\n-1.0\n".toByteArray()
        val body = ByteBuffer.allocate(rgb.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (y in height - 1 downTo 0) for (x in 0..<width * 3) body.putFloat(rgb[y * width * 3 + x]) // PFM rows: bottom-up
        Files.write(out.resolve("$name.pfm"), header + body.array())
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        for (y in 0..<height) for (x in 0..<width) {
            var packed = 0
            for (c in 0..2) {
                val v = rgb[(y * width + x) * 3 + c] * exposure * 2.0
                packed = (packed shl 8) or ((v / (1.0 + v)).coerceIn(0.0, 1.0).pow(1 / 2.2) * 255 + 0.5).toInt()
            }
            image.setRGB(x, y, packed)
        }
        ImageIO.write(image, "png", out.resolve("$name.png").toFile())
    }
}
