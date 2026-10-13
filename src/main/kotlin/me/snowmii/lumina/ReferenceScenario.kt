package me.snowmii.lumina

import me.snowmii.lumina.engine.gi.HardwareGiverTakerGi
import net.minecraft.client.Minecraft
import org.slf4j.LoggerFactory
import java.awt.image.BufferedImage
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.math.pow

/**
 * Opt-in reference tool (`-Dlumina.reference.directory=...`, Gradle `runReference`). Per view: freeze the world,
 * average `frames` resolved-radiance frames (the RR input) into a converged reference, then for each config
 * (off, learned lights, learned lights + one ray per bounce) warm up and score `measure` frames against it: relMSE after normalizing
 * exposure (the testbed's metric), mean-brightness ratio (bias check), wall frame time and GPU GI time.
 * Writes reference/per-config PFM + PNG and `summary.csv`, then quits.
 */
internal object ReferenceScenario {
    private val logger = LoggerFactory.getLogger("lumina-reference")
    private val directory = System.getProperty("lumina.reference.directory")?.let { Path.of(it) }
    private val referenceFrames = Integer.getInteger("lumina.reference.frames", 1024)
    private val measureFrames = Integer.getInteger("lumina.reference.measure", 120)
    private val warmupFrames = Integer.getInteger("lumina.reference.warmup", 90)
    private val settleSeconds = Integer.getInteger("lumina.reference.settleSeconds", 20)
    private val dayTime = System.getProperty("lumina.reference.time")
    /** "x,y,z,yaw,pitch;..."; empty: the player's position when the world loads. */
    private val viewSpec = System.getProperty("lumina.reference.views").orEmpty()
    private val GPU_FRAME = LuminaFrameProfiler.Zone.GPU_FRAME.text
    private val GPU_GI = LuminaFrameProfiler.Zone.GPU_GI.text
    private val GPU_LIGHT_LEARN = LuminaFrameProfiler.Zone.GPU_LIGHT_LEARN.text
    /**
     * `-Dlumina.reference.configs=name:learned:oneRay:debugFlags[:bounces[:halfResBounces]];...` (flags: learned_lights_data.glsl LL_DEBUG_*),
     * default off / learned / learned + one ray. Index 0 is also the config the reference is rendered with.
     */
    private val configs = (System.getProperty("lumina.reference.configs") ?: "off:0:0:0;learned:1:0:0;learned-1ray:1:1:0")
        .split(';').filter { it.isNotBlank() }.map { spec ->
            val p = spec.split(':')
            p[0] to Config(p[1] == "1", p[2] == "1", p[3].toInt(), p.getOrNull(4)?.toIntOrNull(), p.getOrNull(5)?.let { it == "1" })
        }

    private data class Config(val learned: Boolean, val oneRay: Boolean, val debugFlags: Int, val bounces: Int?,
        val halfResBounces: Boolean? = null)

    /** Extra lightParams.x bits for cost experiments; 0 outside them. */
    @Volatile var lightDebugFlags = 0
        private set

    private val motion = System.getProperty("lumina.reference.motion", "true").toBoolean()
    private const val MOTION_SETTLE = 150
    private const val MOTION_FRAMES = 60
    private const val MOTION_STRAFE = 3.0
    private const val AFTER_FRAMES = 256
    private val GHOST_FRAMES = intArrayOf(1, 2, 4, 8, 16, 32, 64, 128)
    private const val FLICKER_FROM = 192
    private const val SETTLED_FROM = 224

    private enum class Phase { START, SETTLE, REFERENCE, WARMUP, MEASURE, MOTION_A, MOTION_MOVE, MOTION_AFTER, DONE }

    private var phase = Phase.START
    private var views = emptyList<DoubleArray>()
    private var view = 0
    private var config = 0
    private var phaseStart = 0L
    private var count = 0
    private var width = 0
    private var height = 0
    private var sum = DoubleArray(0)
    private var reference = FloatArray(0)
    private var exposure = 1.0
    private var last: FloatArray? = null
    private val errors = ArrayList<Double>()
    private val brightness = ArrayList<Double>()
    /** GPU zone durations (ms) while measuring; wall time would include this tool's own readback. */
    private val gpuMs = linkedMapOf(GPU_FRAME to ArrayList<Double>(), GPU_GI to ArrayList(), GPU_LIGHT_LEARN to ArrayList())
    private val rows = ArrayList<String>()
    /** Final (RR output, LDR) luma per captured frame after arrival, filled by async screenshot callbacks. */
    private val shots = java.util.concurrent.ConcurrentHashMap<Int, FloatArray>()
    private var motionColumns = ""
    @Volatile private var shotWidth = 0
    private val original = Config(LuminaConfig.learnedLightSampling, LuminaConfig.oneRayBounces, 0, LuminaConfig.takerMaxBounces,
        LuminaConfig.halfResolutionBounces)

    val active: Boolean get() = directory != null && phase != Phase.DONE

    @JvmStatic
    fun wantsRadiance(): Boolean = active && (phase == Phase.REFERENCE || phase == Phase.MEASURE)

    fun recordGpu(zone: String, nanos: Long) {
        if (phase == Phase.MEASURE) gpuMs[zone]?.add(nanos / 1e6)
    }

    /** Once per frame from the frame profiler. */
    fun tick(now: Long) {
        if (!active) return
        val mc = Minecraft.getInstance()
        val player = mc.player ?: return
        val server = mc.singleplayerServer ?: return
        mc.framerateLimitTracker.onInputReceived()
        when (phase) {
            Phase.START -> {
                views = viewSpec.split(';').filter { it.isNotBlank() }
                    .map { v -> v.split(',').map { it.trim().toDouble() }.toDoubleArray() }
                    .ifEmpty { listOf(doubleArrayOf(player.x, player.y, player.z, player.yRot.toDouble(), player.xRot.toDouble())) }
                mc.options.enableVsync().set(false)
                mc.options.framerateLimit().set(260)
                server.execute {
                    for (command in listOfNotNull("gamemode spectator @a", "gamerule advance_time false",
                        "gamerule advance_weather false", "weather clear", dayTime?.let { "time set $it" }, "tick freeze")) {
                        server.commands.performPrefixedCommand(server.createCommandSourceStack(), command)
                    }
                }
                setConfig(configs[0].second) // settle in the reference config (a taker profile captures this phase)
                startView(now)
            }
            Phase.SETTLE -> {
                hold(mc)
                if (now - phaseStart >= settleSeconds * 1_000_000_000L) {
                    setConfig(configs[0].second)
                    begin(Phase.REFERENCE, now)
                    HardwareGiverTakerGi.pollRadiance()
                }
            }
            Phase.REFERENCE -> {
                hold(mc)
                val frame = poll() ?: return
                for (i in frame.indices) sum[i] += frame[i]
                if (++count < referenceFrames) return
                reference = FloatArray(sum.size) { (sum[it] / count).toFloat() }
                exposure = 0.18 / reference.average().coerceAtLeast(1e-12)
                write("v${view}_reference", reference)
                config = 0
                startConfig(now)
            }
            Phase.WARMUP -> {
                hold(mc)
                if (++count >= warmupFrames) {
                    begin(Phase.MEASURE, now)
                    HardwareGiverTakerGi.pollRadiance()
                }
            }
            Phase.MEASURE -> {
                hold(mc)
                val frame = poll() ?: return
                errors += relMse(frame)
                brightness += frame.average() / reference.average().coerceAtLeast(1e-12)
                last = frame
                if (++count < measureFrames) return
                if (motion) begin(Phase.MOTION_A, now) else nextConfig(mc, now)
            }
            // Ray Reconstruction after a lateral strafe: settle at A, glide to the view pose B, then score the
            // final image's convergence to its own settled state (ghosting) and frame-to-frame change (boiling).
            Phase.MOTION_A -> {
                place(player, 0.0)
                if (++count >= MOTION_SETTLE) begin(Phase.MOTION_MOVE, now)
            }
            Phase.MOTION_MOVE -> {
                place(player, ++count / MOTION_FRAMES.toDouble())
                if (count >= MOTION_FRAMES) {
                    shots.clear()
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

    /** t = 0: MOTION_STRAFE blocks left of the view pose, t = 1: the view pose; client-side, no interpolation. */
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

    /**
     * ghost_k: mean |luma(k) - settled| / mean(settled) after arrival (settled: mean of the last 32 frames), each frame
     * scaled to the settled mean first so auto-exposure catching up is not counted; flicker: the same between
     * consecutive settled-phase frames. Frame 1 and the settled image are saved as PNG.
     */
    private fun scoreMotion(): String {
        val settledFrames = (SETTLED_FROM..AFTER_FRAMES).mapNotNull { shots[it] }
        if (settledFrames.isEmpty()) return GHOST_FRAMES.joinToString(",") { "NaN" } + ",NaN"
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
        val ghosts = GHOST_FRAMES.map { k -> shots[k]?.let { mae(it, settled) } ?: Double.NaN }
        val flicker = (FLICKER_FROM + 1..AFTER_FRAMES).mapNotNull { t ->
            val a = shots[t] ?: return@mapNotNull null
            val b = shots[t - 1] ?: return@mapNotNull null
            mae(a, b)
        }
        shots.clear()
        return (ghosts + (if (flicker.isEmpty()) Double.NaN else flicker.average())).joinToString(",")
    }

    private fun startView(now: Long) {
        val v = views[view]
        val server = Minecraft.getInstance().singleplayerServer ?: return
        server.execute {
            server.commands.performPrefixedCommand(server.createCommandSourceStack(),
                "tp @a ${v[0]} ${v[1]} ${v[2]} ${v[3]} ${v[4]}")
        }
        logger.info("Reference view {} at {}", view, v.joinToString())
        begin(Phase.SETTLE, now)
    }

    private fun startConfig(now: Long) {
        setConfig(configs[config].second)
        errors.clear(); brightness.clear(); gpuMs.values.forEach { it.clear() }
        begin(Phase.WARMUP, now)
    }

    private fun setConfig(config: Config) {
        LuminaConfig.learnedLightSampling = config.learned
        LuminaConfig.oneRayBounces = config.oneRay
        lightDebugFlags = config.debugFlags
        LuminaConfig.takerMaxBounces = config.bounces ?: original.bounces ?: LuminaConfig.takerMaxBounces
        LuminaConfig.halfResolutionBounces = config.halfResBounces ?: original.halfResBounces ?: LuminaConfig.halfResolutionBounces
        Lumina.luminaRenderer.requestHistoryReset()
    }

    private fun begin(next: Phase, now: Long) {
        phase = next
        phaseStart = now
        count = 0
        logger.info("Reference phase {} (view {}, config {})", next, view, configs.getOrNull(config)?.first)
    }

    // The camera must not drift between reference and measurement.
    private fun hold(mc: Minecraft) {
        val v = views[view]
        mc.player?.let { it.yRot = v[3].toFloat(); it.xRot = v[4].toFloat() }
    }

    private fun poll(): FloatArray? {
        val (frame, size) = HardwareGiverTakerGi.pollRadiance() ?: return null
        if (size.first != width || size.second != height) {
            check(phase == Phase.REFERENCE && count == 0) { "Resolution changed during the reference run" }
            width = size.first
            height = size.second
            sum = DoubleArray(frame.size)
        }
        return frame
    }

    /** Testbed metric: mean over pixels and channels of (x - r)^2 / (r^2 + 1e-2), both scaled so the reference mean is 0.18. */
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
        last?.let { write("v${view}_$name", it) }
        fun List<Double>.mean() = if (isEmpty()) Double.NaN else average()
        fun List<Double>.p95() = if (isEmpty()) Double.NaN else sorted()[((size - 1) * 0.95).toInt()]
        val frame = gpuMs.getValue(GPU_FRAME)
        val gi = gpuMs.getValue(GPU_GI)
        val row = listOf(view, name, errors.mean(), brightness.mean(), frame.mean(), frame.p95(), gi.mean(), gi.p95(),
            gpuMs.getValue(GPU_LIGHT_LEARN).mean().let { if (it.isNaN()) 0.0 else it }, errors.size, LuminaConfig.takerSamplesPerPixel, LuminaConfig.takerMaxBounces, width, height).joinToString(",") +
            (if (motion) ",$motionColumns" else "")
        rows += row
        logger.info("Reference result {}", row)
    }

    private fun finish(mc: Minecraft) {
        phase = Phase.DONE
        setConfig(original)
        val out = checkNotNull(directory)
        Files.writeString(out.resolve("summary.csv"), buildString {
            append("view,config,relmse,brightness_ratio,gpu_frame_ms,gpu_frame_ms_p95,gi_ms,gi_ms_p95,light_learn_ms,frames,spp,bounces,width,height")
            if (motion) append(GHOST_FRAMES.joinToString("") { ",ghost_$it" } + ",flicker")
            appendLine()
            rows.forEach(::appendLine)
        })
        logger.info("Reference run saved to {}", out.toAbsolutePath())
        mc.stop()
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

    /** PFM (linear, exact) and an exposure-normalized Reinhard PNG for viewing. */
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
