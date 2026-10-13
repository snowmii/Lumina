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
    /** name to (learned light sampling, one ray per bounce) */
    private val configs = listOf("off" to (false to false), "learned" to (true to false), "learned-1ray" to (true to true))

    private enum class Phase { START, SETTLE, REFERENCE, WARMUP, MEASURE, DONE }

    private var phase = Phase.START
    private var views = emptyList<DoubleArray>()
    private var view = 0
    private var config = 0
    private var phaseStart = 0L
    private var count = 0
    private var lastFrame = 0L
    private var width = 0
    private var height = 0
    private var sum = DoubleArray(0)
    private var reference = FloatArray(0)
    private var exposure = 1.0
    private var last: FloatArray? = null
    private val errors = ArrayList<Double>()
    private val brightness = ArrayList<Double>()
    private val frameMs = ArrayList<Double>()
    private val giMs = ArrayList<Double>()
    private val rows = ArrayList<String>()
    private val original = LuminaConfig.learnedLightSampling to LuminaConfig.oneRayBounces

    val active: Boolean get() = directory != null && phase != Phase.DONE

    @JvmStatic
    fun wantsRadiance(): Boolean = active && (phase == Phase.REFERENCE || phase == Phase.MEASURE)

    fun recordGpuGi(nanos: Long) {
        if (phase == Phase.MEASURE) giMs += nanos / 1e6
    }

    /** Once per frame from the frame profiler. */
    fun tick(now: Long) {
        if (!active) return
        val mc = Minecraft.getInstance()
        val player = mc.player ?: return
        val server = mc.singleplayerServer ?: return
        mc.framerateLimitTracker.onInputReceived()
        val interval = if (lastFrame == 0L) 0L else now - lastFrame
        lastFrame = now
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
                startView(now)
            }
            Phase.SETTLE -> {
                hold(mc)
                if (now - phaseStart >= settleSeconds * 1_000_000_000L) {
                    setConfig(false to false)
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
                if (interval > 0L) frameMs += interval / 1e6
                val frame = poll() ?: return
                errors += relMse(frame)
                brightness += frame.average() / reference.average().coerceAtLeast(1e-12)
                last = frame
                if (++count < measureFrames) return
                finishConfig()
                if (++config < configs.size) startConfig(now)
                else if (++view < views.size) startView(now)
                else finish(mc)
            }
            Phase.DONE -> Unit
        }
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
        errors.clear(); brightness.clear(); frameMs.clear(); giMs.clear()
        begin(Phase.WARMUP, now)
    }

    private fun setConfig(config: Pair<Boolean, Boolean>) {
        LuminaConfig.learnedLightSampling = config.first
        LuminaConfig.oneRayBounces = config.second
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
        val row = listOf(view, name, errors.mean(), brightness.mean(), frameMs.mean(), frameMs.p95(), giMs.mean(), giMs.p95(),
            errors.size, LuminaConfig.takerSamplesPerPixel, LuminaConfig.takerMaxBounces, width, height).joinToString(",")
        rows += row
        logger.info("Reference result {}", row)
    }

    private fun finish(mc: Minecraft) {
        phase = Phase.DONE
        setConfig(original)
        val out = checkNotNull(directory)
        Files.writeString(out.resolve("summary.csv"), buildString {
            appendLine("view,config,relmse,brightness_ratio,frame_ms,frame_ms_p95,gi_ms,gi_ms_p95,frames,spp,bounces,width,height")
            rows.forEach(::appendLine)
        })
        logger.info("Reference run saved to {}", out.toAbsolutePath())
        mc.stop()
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
