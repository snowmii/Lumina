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
 * (BSDF / NEE-AT by default) warm up and score `measure` frames against it: relMSE after normalizing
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
    /**
     * Named test views in ray-tracing-test-place ("x,y,z,yaw,pitch"); `-Preference.views=` takes names or coordinates.
     * The strafe test moves sideways from each, so these are also the RR ghosting scenarios.
     */
    private val namedViews = mapOf(
        "lantern" to "103.9469,-57.9375,-135.1685,-74.4355,7.2349",   // lantern-lit room (block light)
        "sunroom" to "23.5376,-59.0,23.7,122.534,1.005",              // sunlit room
        "wall" to "22.78,-59.0,33.897,-90.7,-0.4",                     // bounce-lit wall: black squares, blocky strips
        "corridor" to "18.859,-59.0,-6.355,0.5,3.1",                   // facing south down the corridor: RR ghosts when strafing
        "redstone" to "241.376,-56.0,-106.383,91.6,11.5",              // red-lit corridor, two redstone torches: RR boiling
        "softedge" to "250.141,-56.011,-113.493,-89.5,5.0",            // floating concrete blocks under glowstone/glass: soft block edges
    )
    private val GPU_FRAME = LuminaFrameProfiler.Zone.GPU_FRAME.text
    private val GPU_GI = LuminaFrameProfiler.Zone.GPU_GI.text
    private val GPU_NEE_AT = LuminaFrameProfiler.Zone.GPU_NEE_AT.text
    /** Settings a config can change, by name: getter and setter (Boolean knobs as 0/1). */
    private val knobs: Map<String, Pair<() -> Any, (String) -> Unit>> = mapOf(
        "neeAt" to ({ LuminaConfig.neeAt } to { v -> LuminaConfig.neeAt = v.flag() }),
        "referenceMode" to ({ LuminaConfig.referenceMode } to { v -> LuminaConfig.referenceMode = v.flag() }),
        "referenceSamples" to ({ LuminaConfig.referenceSamples } to { v -> LuminaConfig.referenceSamples = v.toInt() }),
        "candidates" to ({ LuminaConfig.neeAtCandidates } to { v -> LuminaConfig.neeAtCandidates = v.toInt() }),
        "localShare" to ({ LuminaConfig.neeAtLocalShare } to { v -> LuminaConfig.neeAtLocalShare = v.toInt() }),
        "globalFeedback" to ({ LuminaConfig.neeAtGlobalFeedback } to { v -> LuminaConfig.neeAtGlobalFeedback = v.toInt() }),
        "historyDropoff" to ({ LuminaConfig.neeAtHistoryDropoff } to { v -> LuminaConfig.neeAtHistoryDropoff = v.toDouble() }),
        "diffuse" to ({ LuminaConfig.diffuseMaxBounces } to { v -> LuminaConfig.diffuseMaxBounces = v.toInt() }),
        "rrStart" to ({ LuminaConfig.russianRouletteStart } to { v -> LuminaConfig.russianRouletteStart = v.toInt() }),
        "firefly" to ({ LuminaConfig.fireflyFilter } to { v -> LuminaConfig.fireflyFilter = v.toInt() }),
        "bounces" to ({ LuminaConfig.takerMaxBounces } to { v -> LuminaConfig.takerMaxBounces = v.toInt() }),
        "spp" to ({ LuminaConfig.takerSamplesPerPixel } to { v -> LuminaConfig.takerSamplesPerPixel = v.toInt() }),
        "mipBias" to ({ LuminaConfig.mipBias } to { v -> LuminaConfig.mipBias = v.flag() }),
        "roulette" to ({ LuminaConfig.russianRoulette } to { v -> LuminaConfig.russianRoulette = v.flag() }),
        "neeVertex" to ({ LuminaConfig.neeAtMaxVertex } to { v -> LuminaConfig.neeAtMaxVertex = v.toInt() }),
    )
    private fun String.flag() = this == "1" || this == "true"

    /**
     * `-Dlumina.reference.configs=name:knob=value,knob=value;...` with knobs from [knobs].
     * Unnamed knobs keep the player's settings. Default: BSDF / NEE-AT.
     * Index 0 is also the config the reference is rendered with.
     */
    private val configs = (System.getProperty("lumina.reference.configs") ?: "bsdf:neeAt=0;nee-at:neeAt=1")
        .split(';').filter { it.isNotBlank() }.map { spec ->
            val name = spec.substringBefore(':')
            name to spec.substringAfter(':', "").split(',').filter { it.isNotBlank() }.associate {
                val (key, value) = it.split('=', limit = 2)
                require(key in knobs) { "Unknown reference knob '$key' (known: ${knobs.keys})" }
                key to value
            }
        }

    private val motion = System.getProperty("lumina.reference.motion", "true").toBoolean()
    private const val MOTION_SETTLE = 150
    /** Strafe: `-Preference.strafe` blocks over `-Preference.strafeFrames` frames (default 3 over 60). */
    private val MOTION_FRAMES = Integer.getInteger("lumina.reference.strafeFrames", 60).coerceAtLeast(2)
    private val MOTION_STRAFE = System.getProperty("lumina.reference.strafe", "3").toDouble()
    private var saveMovingRaw = false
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
    private var renderWidth = 0
    private var renderHeight = 0
    private var sum = DoubleArray(0)
    private var reference = FloatArray(0)
    private var exposure = 1.0
    private var last: FloatArray? = null
    private val errors = ArrayList<Double>()
    private val brightness = ArrayList<Double>()
    /** Invalid (NaN/Inf) pixels seen by the RR input readback: color, normal, diffuse, specular; frames with any. */
    private val invalid = LongArray(4)
    private var invalidFrames = 0
    /** Per-pixel count of invalid RR color while measuring (saved as `*_invalid.png` when any). */
    private var invalidHits = IntArray(0)
    /** GPU zone durations (ms) while measuring; wall time would include this tool's own readback. */
    private val gpuMs = linkedMapOf(GPU_FRAME to ArrayList<Double>(), GPU_GI to ArrayList(), GPU_NEE_AT to ArrayList())
    /** Wall time between frame starts while measuring (includes this tool's readback). */
    private val wallMs = ArrayList<Double>()
    private var lastTick = 0L
    private val rows = ArrayList<String>()
    private val zoneRows = ArrayList<String>()
    /** Final (RR output, LDR) luma per captured frame after arrival, filled by async screenshot callbacks. */
    private val shots = java.util.concurrent.ConcurrentHashMap<Int, FloatArray>()
    private var motionColumns = ""
    @Volatile private var shotWidth = 0
    /** The player's settings, captured when the run starts and restored when it ends. */
    private var original: Map<String, String> = emptyMap()

    val active: Boolean get() = directory != null && phase != Phase.DONE

    /** `-Dlumina.reference.perf=true`: timing only. No reference, no radiance readback (it costs ~1 ms GPU and a lot of CPU). */
    private val perfOnly = java.lang.Boolean.getBoolean("lumina.reference.perf")

    @JvmStatic
    fun wantsRadiance(): Boolean = active && !perfOnly && phase != Phase.START && phase != Phase.SETTLE && phase != Phase.WARMUP &&
        !(LuminaConfig.referenceMode && phase == Phase.REFERENCE && HardwareGiverTakerGi.referenceSamples() < LuminaConfig.referenceSamples)

    fun rendered(width: Int, height: Int) {
        renderWidth = width
        renderHeight = height
    }

    fun recordGpu(zone: String, nanos: Long) {
        if (phase == Phase.MEASURE) gpuMs.getOrPut(zone) { ArrayList() }.add(nanos / 1e6)
    }

    /** Once per frame from the frame profiler. */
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
                    .ifEmpty { listOf(doubleArrayOf(player.x, player.y, player.z, player.yRot.toDouble(), player.xRot.toDouble())) }
                mc.options.enableVsync().set(false)
                mc.options.framerateLimit().set(260)
                server.execute {
                    for (command in listOfNotNull("gamemode spectator @a", "gamerule advance_time false",
                        "gamerule advance_weather false", "weather clear", dayTime?.let { "time set $it" }, "tick freeze")) {
                        server.commands.performPrefixedCommand(server.createCommandSourceStack(), command)
                    }
                }
                original = knobs.mapValues { (_, knob) ->
                    knob.first().let { if (it is Boolean) (if (it) "1" else "0") else it.toString() }
                }
                setConfig(configs[0].second) // settle in the reference config (a taker profile captures this phase)
                startView(now)
            }
            Phase.SETTLE -> {
                hold(mc)
                HardwareGiverTakerGi.discardRadiance()
                if (now - phaseStart >= settleSeconds * 1_000_000_000L) {
                    setConfig(configs[0].second)
                    if (perfOnly) { config = 0; startConfig(now); return }
                    begin(Phase.REFERENCE, now)
                    HardwareGiverTakerGi.discardRadiance()
                }
            }
            Phase.REFERENCE -> {
                hold(mc)
                if (LuminaConfig.referenceMode && HardwareGiverTakerGi.referenceSamples() < LuminaConfig.referenceSamples) {
                    HardwareGiverTakerGi.discardRadiance()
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
                if (LuminaConfig.referenceMode) logger.info("Saved reference at {} spp", HardwareGiverTakerGi.referenceSamples())
                config = 0
                startConfig(now)
            }
            Phase.WARMUP -> {
                hold(mc)
                HardwareGiverTakerGi.discardRadiance()
                if (++count >= warmupFrames) {
                    begin(Phase.MEASURE, now)
                    HardwareGiverTakerGi.discardRadiance()
                }
            }
            Phase.MEASURE -> {
                hold(mc)
                if (perfOnly) {
                    if (++count >= measureFrames) nextConfig(mc, now)
                    return
                }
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
                checkValidity()
                place(player, 0.0)
                if (++count >= MOTION_SETTLE) begin(Phase.MOTION_MOVE, now)
            }
            Phase.MOTION_MOVE -> {
                checkValidity()
                place(player, ++count / MOTION_FRAMES.toDouble())
                if (count == MOTION_FRAMES / 2) {
                    // Mid-strafe: the RR output and the next raw RR input, as images.
                    shoot(mc, -1)
                    saveMovingRaw = true
                }
                if (count >= MOTION_FRAMES) {
                    shots.clear()
                    begin(Phase.MOTION_AFTER, now)
                }
            }
            Phase.MOTION_AFTER -> {
                checkValidity()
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
        if (settledFrames.isEmpty()) return GHOST_FRAMES.joinToString(",") { "NaN" } + ",NaN,NaN"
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
        // Per-pixel flicker map: mean |change| between consecutive settled frames, in 8-bit display levels;
        // white = 4 levels or more. p99 = the flicker of the worst 1% of pixels, in display levels.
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
        shots.clear()
        return (ghosts + (if (flicker.isEmpty()) Double.NaN else flicker.average()) + p99.toDouble()).joinToString(",")
    }

    private fun startView(now: Long) {
        val v = views[view]
        val server = Minecraft.getInstance().singleplayerServer ?: return
        server.execute {
            server.commands.performPrefixedCommand(server.createCommandSourceStack(),
                "tp @a ${v[0]} ${v[1]} ${v[2]} ${v[3]} ${v[4]}")
        }
        // The strafe test moves the player client-side; snap there too or later views render from the old spot.
        Minecraft.getInstance().player?.let { place(it, 1.0) }
        logger.info("Reference view {} at {}", view, v.joinToString())
        begin(Phase.SETTLE, now)
    }

    private fun startConfig(now: Long) {
        setConfig(configs[config].second)
        errors.clear(); brightness.clear(); gpuMs.values.forEach { it.clear() }; wallMs.clear()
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
        sum.fill(0.0) // Each view averages its own frames; the sum used to carry over to the next view.
        logger.info("Reference phase {} (view {}, config {})", next, view, configs.getOrNull(config)?.first)
    }

    // The camera must not drift between reference and measurement.
    private fun hold(mc: Minecraft) {
        val v = views[view]
        mc.player?.let { it.yRot = v[3].toFloat(); it.xRot = v[4].toFloat() }
    }

    /** Motion phases: only the validity check, no image scoring. */
    private fun checkValidity() {
        HardwareGiverTakerGi.pollRadiance()?.let { (frame, _) ->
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
        val (readback, size) = HardwareGiverTakerGi.pollRadiance() ?: return null
        if (phase == Phase.MEASURE) {
            countInvalid(readback.nonFinite)
            if (invalidHits.size != readback.rgb.size / 3) invalidHits = IntArray(readback.rgb.size / 3)
            readback.invalidColor.stream().forEach { invalidHits[it]++ }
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
        val row = listOf(view, name, errors.mean(), brightness.mean(), frame.mean(), frame.p95(), gi.mean(), gi.p95(),
            gpuMs.getValue(GPU_NEE_AT).mean().let { if (it.isNaN()) 0.0 else it }, if (perfOnly) count else errors.size,
            if (LuminaConfig.referenceMode) 1 else LuminaConfig.takerSamplesPerPixel, LuminaConfig.takerMaxBounces,
            renderWidth, renderHeight).joinToString(",") +
            (if (motion) ",$motionColumns" else "") + ",$invalidFrames," + invalid.joinToString(",")
        rows += row
        logger.info("Reference result {}", row)
        if (LuminaConfig.referenceMode) logger.info("Reference accumulation {}/{} spp", HardwareGiverTakerGi.referenceSamples(), LuminaConfig.referenceSamples)
        // Every GPU zone (nested parents included: never sum them) plus wall time, for per-pass breakdowns.
        for ((zone, ms) in gpuMs + ("wall" to wallMs)) {
            if (ms.isNotEmpty()) zoneRows += "$view,$name,$zone,${ms.mean()},${ms.p95()},${ms.size}"
        }
    }

    private fun finish(mc: Minecraft) {
        phase = Phase.DONE
        setConfig(original)
        ReferenceWorld.release()
        // The freeze is saved with the world; put the game rules back to their defaults before it is saved.
        mc.singleplayerServer?.let { server ->
            server.execute {
                for (command in listOf("gamerule advance_time true", "gamerule advance_weather true", "tick unfreeze")) {
                    server.commands.performPrefixedCommand(server.createCommandSourceStack(), command)
                }
            }
        }
        val out = checkNotNull(directory)
        Files.createDirectories(out)
        Files.writeString(out.resolve("summary.csv"), buildString {
            append("view,config,relmse,brightness_ratio,gpu_frame_ms,gpu_frame_ms_p95,gi_ms,gi_ms_p95,nee_at_ms,frames,spp,bounces,width,height")
            if (motion) append(GHOST_FRAMES.joinToString("") { ",ghost_$it" } + ",flicker,flicker_p99_levels")
            append(",invalid_frames,invalid_color_px,invalid_normal_px,invalid_diffuse_px,invalid_specular_px")
            appendLine()
            rows.forEach(::appendLine)
        })
        Files.writeString(out.resolve("zones.csv"), "view,config,zone,mean_ms,p95_ms,samples\n" +
            zoneRows.joinToString("") { it + "\n" })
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
