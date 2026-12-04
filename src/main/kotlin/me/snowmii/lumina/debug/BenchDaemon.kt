package me.snowmii.lumina.debug

import me.snowmii.lumina.setting.id
import me.snowmii.lumina.setting.enumById
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.mojang.blaze3d.pipeline.RenderTarget
import me.snowmii.lumina.Lumina
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.setting.ReflectionGuideMode
import me.snowmii.lumina.setting.SelfMode
import me.snowmii.lumina.engine.gi.HardwarePathTracer
import me.snowmii.lumina.engine.gi.PathTraceLayout
import me.snowmii.lumina.frame.DLSSIntegration
import me.snowmii.lumina.vk.device.GpuCompletionToken
import me.snowmii.lumina.vk.device.ImageBinding
import me.snowmii.lumina.vk.device.VulkanContext
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.minecraft.client.CameraType
import net.minecraft.client.Minecraft
import net.minecraft.server.MinecraftServer
import net.minecraft.world.entity.player.Player
import net.minecraft.world.level.gamerules.GameRules
import org.lwjgl.vulkan.VkCommandBuffer
import org.slf4j.LoggerFactory
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.cos
import kotlin.math.sin

internal object BenchDaemon {
    private val logger = LoggerFactory.getLogger("lumina-bench-daemon")
    private val gson = Gson()
    private val port: Int? = Integer.getInteger("lumina.bench.port")
    private val queue = ConcurrentLinkedQueue<Pending>()

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var readback: BenchReadback? = null
    @Volatile private var renderWidth = 0
    @Volatile private var renderHeight = 0
    @Volatile private var lastShaderDir = "classpath"
    @Volatile var measuringGpu = false
        private set

    private var active: Job? = null
    private var worldInitialized = false
    private var commandBlocksDisabledOn: MinecraftServer? = null
    private var savedVsync: Boolean? = null
    private var savedFramerateLimit: Int? = null
    private var savedPauseOnLostFocus: Boolean? = null
    private var originalKnobs: Map<String, String> = emptyMap()
    private var lastTickNanos = 0L
    private var pendingPostDlss: ((RenderTarget) -> Unit)? = null
    private var pendingRawAndGuides: RawRequest? = null
    private var pendingRawAccum: ((FloatArray, Int, Int) -> Unit)? = null

    val enabled: Boolean get() = port != null

    private class Pending(val request: JsonObject, val reply: CompletableFuture<JsonObject>)

    private class RawRequest(
        val outDir: Path,
        val prefix: String,
        val includeGuides: Boolean,
        val stats: BenchRawStats,
        val onRecorded: (List<BenchFrameMeta>) -> Unit,
    )

    private val knobs: Map<String, Pair<() -> Any, (String) -> Unit>> = mapOf(
        "self" to ({ LuminaConfig.selfMode.id } to { v -> LuminaConfig.selfMode = enumById<SelfMode>(v) }),
        "neeAt" to ({ LuminaConfig.neeAt } to { v -> LuminaConfig.neeAt = v.flag() }),
        "referenceMode" to ({ LuminaConfig.referenceMode } to { v -> LuminaConfig.referenceMode = v.flag() }),
        "referenceSamples" to ({ LuminaConfig.referenceSamples } to { v -> LuminaConfig.referenceSamples = v.toInt() }),
        "candidates" to ({ LuminaConfig.neeAtCandidates } to { v -> LuminaConfig.neeAtCandidates = v.toInt() }),
        "diffuse" to ({ LuminaConfig.diffuseMaxBounces } to { v -> LuminaConfig.diffuseMaxBounces = v.toInt() }),
        "bounces" to ({ LuminaConfig.takerMaxBounces } to { v -> LuminaConfig.takerMaxBounces = v.toInt() }),
        "spp" to ({ LuminaConfig.takerSamplesPerPixel } to { v -> LuminaConfig.takerSamplesPerPixel = v.toInt() }),
        "mipBias" to ({ LuminaConfig.mipBias } to { v -> LuminaConfig.mipBias = v.flag() }),
        "roulette" to ({ LuminaConfig.russianRoulette } to { v -> LuminaConfig.russianRoulette = v.flag() }),
        "reflguides" to ({ LuminaConfig.reflectionGuides.id } to { v -> LuminaConfig.reflectionGuides = enumById<ReflectionGuideMode>(v) }),
        "neeBounce" to ({ LuminaConfig.neeMaxBounce } to { v -> LuminaConfig.neeMaxBounce = v.toInt() }),
        "sharc" to ({ LuminaConfig.sharc } to { v -> LuminaConfig.sharc = v.flag() }),
        "subsurface" to ({ LuminaConfig.subsurface } to { v -> LuminaConfig.subsurface = v.flag() }),
        "autoExposure" to ({ LuminaConfig.autoExposure } to { v -> LuminaConfig.autoExposure = v.flag() }),
        "exposureComp" to ({ LuminaConfig.exposureCompensation } to { v -> LuminaConfig.exposureCompensation = v.toDouble() }),
        "shaderDir" to ({ lastShaderDir } to { v ->
            val target = v.takeUnless { it == "classpath" || it.isBlank() }?.let(Path::of)
            HardwarePathTracer.reloadShaders(target)
            lastShaderDir = target?.toAbsolutePath()?.toString() ?: "classpath"
        }),
    )

    private fun String.flag() = this == "1" || equals("true", ignoreCase = true)

    fun install() {
        val listenPort = port ?: return
        VulkanContext.onRegistered { ctx ->
            readback?.close()
            readback = BenchReadback(ctx)
        }
        ServerLifecycleEvents.SERVER_STOPPING.register { server ->
            if (commandBlocksDisabledOn === server) {
                server.gameRules.set(GameRules.COMMAND_BLOCKS_WORK, true, server)
                commandBlocksDisabledOn = null
            }
        }
        val socket = ServerSocket(listenPort, 16, InetAddress.getLoopbackAddress())
        serverSocket = socket
        Thread.ofPlatform().daemon(true).name("lumina-bench-rpc").start {
            logger.info("Lumina BenchDaemon listening on 127.0.0.1:{}", listenPort)
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                Thread.ofPlatform().daemon(true).name("lumina-bench-conn").start {
                    client.use { conn ->
                        val reader = BufferedReader(InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))
                        val writer = BufferedWriter(OutputStreamWriter(conn.getOutputStream(), StandardCharsets.UTF_8))
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isBlank()) continue
                            val response = handleRpcLine(line)
                            writer.write(gson.toJson(response))
                            writer.newLine()
                            writer.flush()
                        }
                    }
                }
            }
        }
    }

    fun close() {
        measuringGpu = false
        pendingPostDlss = null
        pendingRawAndGuides = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { readback?.close() }
        readback = null
    }

    fun rendered(width: Int, height: Int) {
        renderWidth = width
        renderHeight = height
    }

    @JvmStatic
    fun capturePreHudOutput(target: RenderTarget) {
        if (!enabled) return
        val callback = pendingPostDlss ?: return
        pendingPostDlss = null
        callback(target)
    }

    fun recordRawAndGuidesIfWanted(
        cmd: VkCommandBuffer,
        width: Int,
        height: Int,
        storageOutput: ImageBinding,
        storageGuides: Map<Int, ImageBinding>,
    ): ((GpuCompletionToken) -> Unit)? {
        if (!enabled) return null
        val rb = readback ?: return null
        val accumCb = pendingRawAccum
        if (accumCb != null) {
            val hook = rb.recordRawHdrCallback(cmd, width, height, storageOutput, accumCb)
            if (hook != null) pendingRawAccum = null
            return hook
        }
        val req = pendingRawAndGuides ?: return null
        val sources = ArrayList<Pair<String, ImageBinding>>(7)
        sources += "raw_hdr" to storageOutput
        if (req.includeGuides) {
            storageGuides[PathTraceLayout.NORMAL_OUTPUT_BINDING]?.let { sources += "normal_roughness" to it }
            storageGuides[PathTraceLayout.DIFFUSE_OUTPUT_BINDING]?.let { sources += "diffuse_albedo" to it }
            storageGuides[PathTraceLayout.SPECULAR_OUTPUT_BINDING]?.let { sources += "specular_albedo" to it }
            storageGuides[PathTraceLayout.DEPTH_OUTPUT_BINDING]?.let { sources += "depth" to it }
            storageGuides[PathTraceLayout.SPECULAR_MOTION_OUTPUT_BINDING]?.let { sources += "specular_motion" to it }
            storageGuides[PathTraceLayout.SPECULAR_HIT_DISTANCE_BINDING]?.let { sources += "specular_hit_distance" to it }
        }
        val submitHook = rb.recordRawAndGuides(cmd, width, height, sources, req.outDir, req.prefix, req.stats, req.onRecorded)
        if (submitHook != null) pendingRawAndGuides = null
        return submitHook
    }

    fun recordGpu(zone: String, nanos: Long) {
        (active as? PerfJob)?.recordGpu(zone, nanos)
    }

    fun tick(now: Long) {
        if (!enabled) return
        readback?.poll()
        val mc = Minecraft.getInstance()
        val deltaMs = if (lastTickNanos > 0L) (now - lastTickNanos) / 1e6 else 0.0
        lastTickNanos = now

        val player = mc.player
        val server = mc.singleplayerServer
        if (player != null && server != null && !worldInitialized) {
            initWorld(mc, server)
            worldInitialized = true
        }
        if (player != null) mc.framerateLimitTracker.onInputReceived()

        if (active == null) {
            val next = queue.poll() ?: return
            startCommand(next, mc, now)
        }
        val job = active ?: return
        val done = runCatching { job.step(mc, now, deltaMs) }.onFailure { err ->
            logger.error("BenchDaemon command failed", err)
            measuringGpu = false
            pendingPostDlss = null
            pendingRawAndGuides = null
            pendingRawAccum = null
            restoreKnobs()
            job.reply.complete(errorJson(err.message ?: err.javaClass.simpleName))
            active = null
        }.getOrDefault(false)
        if (done) {
            measuringGpu = false
            pendingPostDlss = null
            pendingRawAndGuides = null
            pendingRawAccum = null
            active = null
        }
    }

    private fun handleRpcLine(line: String): JsonObject {
        val req = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull()
            ?: return errorJson("Invalid JSON request")
        val cmd = req.get("cmd")?.asString ?: return errorJson("Missing 'cmd'")
        if (cmd == "ping") {
            val mc = Minecraft.getInstance()
            return JsonObject().apply {
                addProperty("ok", true)
                addProperty("ready", worldInitialized && mc.player != null && mc.singleplayerServer != null)
                addProperty("worldLoaded", mc.level != null)
                addProperty("renderWidth", renderWidth)
                addProperty("renderHeight", renderHeight)
                addProperty("dlssOutputWidth", if (Lumina.dlssLoaded) DLSSIntegration.upscalingOutputWidth() ?: 0 else 0)
                addProperty("shaderDir", lastShaderDir)
                addProperty("referenceSamples", HardwarePathTracer.referenceSamples())
                addProperty("activeJob", active?.debugStatus() ?: "idle")
            }
        }
        val future = CompletableFuture<JsonObject>()
        queue.add(Pending(req, future))
        return future.get()
    }

    private fun startCommand(pending: Pending, mc: Minecraft, now: Long) {
        val req = pending.request
        val cmd = req.get("cmd")?.asString.orEmpty()
        if (cmd == "shutdown") {
            restoreEnvironment(mc)
            pending.reply.complete(JsonObject().apply { addProperty("ok", true) })
            mc.stop()
            return
        }
        if (!worldInitialized || mc.player == null || mc.singleplayerServer == null) {
            pending.reply.complete(errorJson("World not loaded yet"))
            return
        }
        when (cmd) {
            "reload" -> {
                val t0 = System.nanoTime()
                val dir = req.get("shaderDir")?.takeIf { !it.isJsonNull }?.asString ?: "classpath"
                val target = dir.takeUnless { it == "classpath" || it.isBlank() }?.let(Path::of)
                HardwarePathTracer.reloadShaders(target)
                lastShaderDir = target?.toAbsolutePath()?.toString() ?: "classpath"
                Lumina.luminaRenderer.requestHistoryReset()
                val ms = (System.nanoTime() - t0) / 1e6
                pending.reply.complete(JsonObject().apply {
                    addProperty("ok", true)
                    addProperty("shaderDir", lastShaderDir)
                    addProperty("reloadMs", ms)
                })
            }
            "bake_reference" -> active = BakeReferenceJob(req, pending.reply, now)
            "bench_perf" -> active = PerfJob(req, pending.reply, now)
            "capture_quality" -> active = QualityJob(req, pending.reply, now)
            else -> pending.reply.complete(errorJson("Unknown command '$cmd'"))
        }
    }

    private fun initWorld(mc: Minecraft, server: MinecraftServer) {
        savedVsync = mc.options.enableVsync().get()
        savedFramerateLimit = mc.options.framerateLimit().get()
        savedPauseOnLostFocus = mc.options.pauseOnLostFocus
        mc.options.enableVsync().set(false)
        mc.options.framerateLimit().set(260)
        mc.options.pauseOnLostFocus = false
        mc.options.cameraType = CameraType.FIRST_PERSON
        snapshotOriginalKnobs()
        server.execute {
            if (server.gameRules.get(GameRules.COMMAND_BLOCKS_WORK)) {
                server.gameRules.set(GameRules.COMMAND_BLOCKS_WORK, false, server)
                commandBlocksDisabledOn = server
            }
            for (c in listOf("gamemode spectator @a", "gamerule advance_time false",
                "gamerule advance_weather false", "weather clear", "tick freeze")) {
                server.commands.performPrefixedCommand(server.createCommandSourceStack(), c)
            }
        }
        logger.info("BenchDaemon world initialized")
    }

    private fun restoreEnvironment(mc: Minecraft) {
        restoreKnobs()
        savedVsync?.let { mc.options.enableVsync().set(it) }
        savedFramerateLimit?.let { mc.options.framerateLimit().set(it) }
        savedPauseOnLostFocus?.let { mc.options.pauseOnLostFocus = it }
        mc.singleplayerServer?.let { server ->
            server.execute {
                if (commandBlocksDisabledOn === server) {
                    server.gameRules.set(GameRules.COMMAND_BLOCKS_WORK, true, server)
                    commandBlocksDisabledOn = null
                }
                for (c in listOf("gamerule advance_time true", "gamerule advance_weather true", "tick unfreeze")) {
                    server.commands.performPrefixedCommand(server.createCommandSourceStack(), c)
                }
            }
        }
    }

    private fun snapshotOriginalKnobs() {
        originalKnobs = knobs.mapValues { (_, k) ->
            k.first().let { if (it is Boolean) (if (it) "1" else "0") else it.toString() }
        }
    }

    private fun applyKnobs(overrides: Map<String, String>) {
        for ((k, pair) in knobs) {
            if (k == "shaderDir" && k !in overrides) continue
            val target = overrides[k] ?: originalKnobs[k] ?: continue
            pair.second(target)
        }
        Lumina.luminaRenderer.requestHistoryReset()
    }

    private fun restoreKnobs() {
        if (originalKnobs.isNotEmpty()) applyKnobs(emptyMap())
    }

    private fun parseKnobs(obj: JsonObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for ((k, v) in obj.entrySet()) {
            require(k in knobs) { "Unknown knob '$k' (known: ${knobs.keys})" }
            out[k] = v.asString
        }
        return out
    }

    private fun parsePose(arr: JsonArray): DoubleArray {
        require(arr.size() == 5) { "Pose must be [x, y, z, yaw, pitch]" }
        return DoubleArray(5) { arr[it].asDouble }
    }

    private fun setTime(server: MinecraftServer, dayTime: Int?) {
        if (dayTime == null) return
        server.execute {
            server.commands.performPrefixedCommand(server.createCommandSourceStack(), "time set $dayTime")
        }
    }

    private fun teleport(mc: Minecraft, pose: DoubleArray) {
        val server = mc.singleplayerServer ?: return
        server.execute {
            server.commands.performPrefixedCommand(
                server.createCommandSourceStack(),
                "tp @a ${pose[0]} ${pose[1]} ${pose[2]} ${pose[3]} ${pose[4]}",
            )
        }
        mc.player?.let { snapPlayer(it, pose[0], pose[1], pose[2], pose[3], pose[4]) }
    }

    private fun snapPlayer(player: Player, x: Double, y: Double, z: Double, yaw: Double, pitch: Double) {
        player.snapTo(x, y, z, yaw.toFloat(), pitch.toFloat())
        player.xo = x; player.yo = y; player.zo = z
        player.yRotO = yaw.toFloat(); player.xRotO = pitch.toFloat()
    }

    private fun poseAlongMotion(base: DoubleArray, type: String, distance: Double, angleDeg: Double, t: Double): DoubleArray {
        val yawRad = Math.toRadians(base[3])
        return when (type) {
            "pan" -> doubleArrayOf(base[0], base[1], base[2], base[3] - (1.0 - t) * angleDeg, base[4])
            else -> {
                val back = (1.0 - t) * distance
                doubleArrayOf(base[0] + cos(yawRad) * back, base[1], base[2] + sin(yawRad) * back, base[3], base[4])
            }
        }
    }

    private fun errorJson(msg: String): JsonObject = JsonObject().apply {
        addProperty("ok", false)
        addProperty("error", msg)
    }

    private interface Job {
        val reply: CompletableFuture<JsonObject>
        fun debugStatus(): String
        fun step(mc: Minecraft, now: Long, deltaMs: Double): Boolean
    }

    private class BakeReferenceJob(
        req: JsonObject,
        override val reply: CompletableFuture<JsonObject>,
        private val startNanos: Long,
    ) : Job {
        private val pose = parsePose(req.getAsJsonArray("pose"))
        private val dayTime = req.get("time")?.takeIf { !it.isJsonNull }?.asInt
        private val targetSpp = req.get("spp")?.asInt ?: 256
        private val sppPerFrame = targetSpp.coerceIn(1, 16)
        private val targetFrames = ((targetSpp + sppPerFrame - 1) / sppPerFrame).coerceAtLeast(1)
        private val settleFrames = req.get("settleFrames")?.asInt ?: 20
        private val outDir = Path.of(req.get("outDir").asString)
        private val extraKnobs = parseKnobs(req.getAsJsonObject("knobs"))
        private val metas = ArrayList<BenchFrameMeta>()
        private var sum = DoubleArray(0)
        private var hdrW = 0
        private var hdrH = 0
        private var accumFrames = 0
        private var requestedFrames = 0
        private var stage = 0
        private var count = 0
        private var postCaptured = false

        override fun debugStatus(): String =
            "bake(stage=$stage,accum=$accumFrames/$targetFrames,sppPerFrame=$sppPerFrame,post=$postCaptured)"

        override fun step(mc: Minecraft, now: Long, deltaMs: Double): Boolean {
            val player = mc.player ?: return false
            val server = mc.singleplayerServer ?: return false
            snapPlayer(player, pose[0], pose[1], pose[2], pose[3], pose[4])
            when (stage) {
                0 -> {
                    Files.createDirectories(outDir)
                    setTime(server, dayTime)
                    teleport(mc, pose)
                    val overrides = LinkedHashMap<String, String>().apply {
                        put("referenceMode", "0")
                        put("spp", sppPerFrame.toString())
                        put("neeAt", "0")
                        put("sharc", "0")
                        putAll(extraKnobs)
                    }
                    applyKnobs(overrides)
                    stage = 1
                    count = 0
                }
                1 -> {
                    if (++count >= settleFrames) {
                        stage = 2
                        count = 0
                    }
                }
                2 -> {
                    if (requestedFrames < targetFrames && pendingRawAccum == null) {
                        requestedFrames++
                        pendingRawAccum = { rgb, w, h ->
                            if (sum.size != rgb.size) {
                                sum = DoubleArray(rgb.size)
                                hdrW = w
                                hdrH = h
                            }
                            for (i in rgb.indices) {
                                val v = rgb[i]
                                if (v.isFinite() && v >= 0f) sum[i] += v.toDouble()
                            }
                            accumFrames++
                        }
                    }
                    if (accumFrames < targetFrames) return false
                    stage = 3
                }
                3 -> {
                    if (!postCaptured && pendingPostDlss == null) {
                        pendingPostDlss = { target ->
                            target.colorTextureView?.let { view ->
                                readback?.recordPostDlss(view, outDir.resolve("ref_post_srgb.bin")) { m ->
                                    synchronized(metas) { metas.add(m.copy(tag = "ref_post_srgb")) }
                                    postCaptured = true
                                }
                            }
                        }
                    }
                    if (!postCaptured || readback?.hasPendingGpu() == true) return false
                    val inv = 1.0 / accumFrames.coerceAtLeast(1)
                    val bb = java.nio.ByteBuffer.allocate(hdrW * hdrH * 8).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    val oneHalf = java.lang.Float.floatToFloat16(1f)
                    for (p in 0 until hdrW * hdrH) {
                        bb.putShort(java.lang.Float.floatToFloat16((sum[p * 3] * inv).toFloat()))
                        bb.putShort(java.lang.Float.floatToFloat16((sum[p * 3 + 1] * inv).toFloat()))
                        bb.putShort(java.lang.Float.floatToFloat16((sum[p * 3 + 2] * inv).toFloat()))
                        bb.putShort(oneHalf)
                    }
                    readback?.writeBytesAsync(outDir.resolve("ref_raw_hdr.bin"), bb.array())
                    synchronized(metas) {
                        metas.add(BenchFrameMeta("raw_hdr", 0, hdrW, hdrH, 97, 8, "ref_raw_hdr.bin"))
                    }
                    readback?.flushIo()
                    restoreKnobs()
                    val result = JsonObject().apply {
                        addProperty("ok", true)
                        addProperty("outDir", outDir.toAbsolutePath().toString())
                        addProperty("spp", accumFrames * sppPerFrame)
                        addProperty("elapsedMs", (System.nanoTime() - startNanos) / 1e6)
                        add("files", gson.toJsonTree(metas))
                    }
                    Files.writeString(outDir.resolve("ref_manifest.json"), gson.toJson(result))
                    reply.complete(result)
                    return true
                }
            }
            return false
        }
    }

    private class PerfJob(
        req: JsonObject,
        override val reply: CompletableFuture<JsonObject>,
        private val startNanos: Long,
    ) : Job {
        private data class Cfg(val name: String, val knobs: Map<String, String>)
        private class BlockData(val block: Int, val config: String) {
            val zones = LinkedHashMap<String, ArrayList<Double>>()
            val wallMs = ArrayList<Double>()
        }

        private val pose = parsePose(req.getAsJsonArray("pose"))
        private val dayTime = req.get("time")?.takeIf { !it.isJsonNull }?.asInt
        private val settleFrames = req.get("settleFrames")?.asInt ?: 15
        private val blocks = req.get("blocks")?.asInt ?: 6
        private val framesPerBlock = req.get("framesPerBlock")?.asInt ?: 32
        private val warmup = req.get("warmup")?.asInt ?: 12
        private val configs = req.getAsJsonArray("configs").map { el ->
            val o = el.asJsonObject
            Cfg(o.get("name").asString, parseKnobs(o.getAsJsonObject("knobs")))
        }
        private val recorded = ArrayList<BlockData>()
        private var currentBlock: BlockData? = null
        private var stage = 0
        private var blockIdx = 0
        private var cfgIdx = 0
        private var count = 0

        override fun debugStatus(): String = "perf(stage=$stage,block=$blockIdx/$blocks,cfg=$cfgIdx/${configs.size},count=$count)"

        fun recordGpu(zone: String, nanos: Long) {
            val cur = currentBlock ?: return
            if (stage == 3) cur.zones.getOrPut(zone) { ArrayList() }.add(nanos / 1e6)
        }

        override fun step(mc: Minecraft, now: Long, deltaMs: Double): Boolean {
            val player = mc.player ?: return false
            val server = mc.singleplayerServer ?: return false
            snapPlayer(player, pose[0], pose[1], pose[2], pose[3], pose[4])
            when (stage) {
                0 -> {
                    setTime(server, dayTime)
                    teleport(mc, pose)
                    measuringGpu = false
                    stage = 1
                    count = 0
                }
                1 -> {
                    if (++count >= settleFrames) {
                        beginNextConfig()
                    }
                }
                2 -> {
                    if (++count >= warmup) {
                        stage = 3
                        count = 0
                        measuringGpu = true
                    }
                }
                3 -> {
                    if (deltaMs > 0.0) currentBlock?.wallMs?.add(deltaMs)
                    if (++count >= framesPerBlock) {
                        measuringGpu = false
                        currentBlock?.let { recorded += it }
                        currentBlock = null
                        cfgIdx++
                        if (cfgIdx >= configs.size) {
                            cfgIdx = 0
                            blockIdx++
                        }
                        if (blockIdx >= blocks) {
                            restoreKnobs()
                            val arr = JsonArray()
                            for (b in recorded) {
                                arr.add(JsonObject().apply {
                                    addProperty("block", b.block)
                                    addProperty("config", b.config)
                                    add("zones", gson.toJsonTree(b.zones))
                                    add("wallMs", gson.toJsonTree(b.wallMs))
                                })
                            }
                            reply.complete(JsonObject().apply {
                                addProperty("ok", true)
                                addProperty("elapsedMs", (System.nanoTime() - startNanos) / 1e6)
                                add("blocks", arr)
                            })
                            return true
                        }
                        beginNextConfig()
                    }
                }
            }
            return false
        }

        private fun beginNextConfig() {
            val cfg = configs[cfgIdx]
            applyKnobs(cfg.knobs)
            currentBlock = BlockData(blockIdx, cfg.name)
            stage = 2
            count = 0
        }
    }

    private class QualityJob(
        req: JsonObject,
        override val reply: CompletableFuture<JsonObject>,
        private val startNanos: Long,
    ) : Job {
        private val pose = parsePose(req.getAsJsonArray("pose"))
        private val dayTime = req.get("time")?.takeIf { !it.isJsonNull }?.asInt
        private val outDir = Path.of(req.get("outDir").asString)
        private val cfgKnobs = parseKnobs(req.getAsJsonObject("knobs"))
        private val settleFrames = req.get("settleFrames")?.asInt ?: 15
        private val warmup = req.get("warmup")?.asInt ?: 30
        private val rawFrames = req.get("rawFrames")?.asInt ?: 16
        private val boilFrames = req.get("boilFrames")?.asInt ?: 64
        private val motionObj = req.getAsJsonObject("motion")
        private val motionEnabled = motionObj?.get("enabled")?.asBoolean ?: true
        private val motionType = motionObj?.get("type")?.asString ?: "strafe"
        private val motionDistance = motionObj?.get("distance")?.asDouble ?: 3.0
        private val motionAngleDeg = motionObj?.get("angleDeg")?.asDouble ?: 25.0
        private val motionFrames = (motionObj?.get("frames")?.asInt ?: 48).coerceAtLeast(4)
        private val motionSettle = motionObj?.get("settleFrames")?.asInt ?: 30
        private val motionSampleSet: Set<Int> = motionObj?.getAsJsonArray("sampleFrames")?.map { it.asInt }?.toSet()
            ?: setOf(motionFrames / 4, motionFrames / 2, (motionFrames * 3) / 4)
        private val postStopSet: Set<Int> = motionObj?.getAsJsonArray("postStopFrames")?.map { it.asInt }?.toSet()
            ?: setOf(1, 2, 4, 8, 16, 32)
        private val postStopMax = postStopSet.maxOrNull() ?: 32

        private val stats = BenchRawStats()
        private val rawMetas = ArrayList<BenchFrameMeta>()
        private val staticMetas = ArrayList<BenchFrameMeta>()
        private val motionMetas = ArrayList<BenchFrameMeta>()
        private val motionGuideMetas = ArrayList<BenchFrameMeta>()
        private val afterMetas = ArrayList<BenchFrameMeta>()

        private var stage = 0
        private var count = 0
        private var wallAccumMs = 0.0
        private var wallSamples = 0

        override fun debugStatus(): String = "quality(stage=$stage,count=$count)"

        override fun step(mc: Minecraft, now: Long, deltaMs: Double): Boolean {
            val player = mc.player ?: return false
            val server = mc.singleplayerServer ?: return false
            when (stage) {
                0 -> {
                    Files.createDirectories(outDir)
                    setTime(server, dayTime)
                    teleport(mc, pose)
                    applyKnobs(cfgKnobs)
                    stage = 1
                    count = 0
                }
                1 -> {
                    snapPlayer(player, pose[0], pose[1], pose[2], pose[3], pose[4])
                    if (++count >= settleFrames + warmup) {
                        stage = if (rawFrames > 0) 2 else 3
                        count = 0
                    }
                }
                2 -> {
                    snapPlayer(player, pose[0], pose[1], pose[2], pose[3], pose[4])
                    if (pendingRawAndGuides != null) return false
                    if (count < rawFrames) {
                        val idx = count++
                        val prefix = "raw_%03d".format(idx)
                        pendingRawAndGuides = RawRequest(outDir, prefix, idx == 0, stats) { files ->
                            synchronized(rawMetas) { rawMetas.addAll(files.map { it.copy(index = idx) }) }
                        }
                        return false
                    }
                    if (readback?.hasPendingGpu() == true) return false
                    stage = 3
                    count = 0
                }
                3 -> {
                    snapPlayer(player, pose[0], pose[1], pose[2], pose[3], pose[4])
                    if (count < boilFrames) {
                        if (deltaMs > 0.0) { wallAccumMs += deltaMs; wallSamples++ }
                        val idx = count++
                        val fname = "static_%03d.bin".format(idx)
                        pendingPostDlss = { target ->
                            target.colorTextureView?.let { v ->
                                readback?.recordPostDlss(v, outDir.resolve(fname)) { m ->
                                    synchronized(staticMetas) { staticMetas.add(m.copy(tag = "static", index = idx)) }
                                }
                            }
                        }
                        return false
                    }
                    if (readback?.hasPendingGpu() == true) return false
                    stage = if (motionEnabled) 4 else 7
                    count = 0
                }
                4 -> {
                    val p0 = poseAlongMotion(pose, motionType, motionDistance, motionAngleDeg, 0.0)
                    snapPlayer(player, p0[0], p0[1], p0[2], p0[3], p0[4])
                    if (++count >= motionSettle) {
                        stage = 5
                        count = 0
                    }
                }
                5 -> {
                    if (count < motionFrames) {
                        val idx = ++count
                        val p = poseAlongMotion(pose, motionType, motionDistance, motionAngleDeg, idx.toDouble() / motionFrames)
                        snapPlayer(player, p[0], p[1], p[2], p[3], p[4])
                        val fname = "motion_%03d.bin".format(idx)
                        pendingPostDlss = { target ->
                            target.colorTextureView?.let { v ->
                                readback?.recordPostDlss(v, outDir.resolve(fname)) { m ->
                                    synchronized(motionMetas) { motionMetas.add(m.copy(tag = "motion", index = idx)) }
                                }
                            }
                        }
                        if (idx in motionSampleSet) {
                            val prefix = "motion_g_%03d".format(idx)
                            pendingRawAndGuides = RawRequest(outDir, prefix, true, stats) { files ->
                                synchronized(motionGuideMetas) {
                                    motionGuideMetas.addAll(files.map { it.copy(index = idx) })
                                }
                            }
                        }
                        return false
                    }
                    stage = 6
                    count = 0
                }
                6 -> {
                    snapPlayer(player, pose[0], pose[1], pose[2], pose[3], pose[4])
                    if (count < postStopMax) {
                        val k = ++count
                        if (k in postStopSet) {
                            val fname = "after_%03d.bin".format(k)
                            pendingPostDlss = { target ->
                                target.colorTextureView?.let { v ->
                                    readback?.recordPostDlss(v, outDir.resolve(fname)) { m ->
                                        synchronized(afterMetas) { afterMetas.add(m.copy(tag = "after", index = k)) }
                                    }
                                }
                            }
                        }
                        return false
                    }
                    stage = 7
                }
                7 -> {
                    if (readback?.hasPendingGpu() == true) return false
                    readback?.flushIo()
                    restoreKnobs()
                    val avgFps = if (wallSamples > 0 && wallAccumMs > 0.0) 1000.0 / (wallAccumMs / wallSamples) else 60.0
                    val manifest = JsonObject().apply {
                        addProperty("ok", true)
                        addProperty("outDir", outDir.toAbsolutePath().toString())
                        addProperty("elapsedMs", (System.nanoTime() - startNanos) / 1e6)
                        addProperty("measuredFps", avgFps)
                        add("pose", gson.toJsonTree(pose))
                        add("rawStats", gson.toJsonTree(stats))
                        add("rawFrames", gson.toJsonTree(rawMetas.sortedBy { it.index }))
                        add("staticFrames", gson.toJsonTree(staticMetas.sortedBy { it.index }))
                        add("motionFrames", gson.toJsonTree(motionMetas.sortedBy { it.index }))
                        add("motionGuides", gson.toJsonTree(motionGuideMetas.sortedBy { it.index }))
                        add("afterFrames", gson.toJsonTree(afterMetas.sortedBy { it.index }))
                    }
                    Files.writeString(outDir.resolve("manifest.json"), gson.toJson(manifest))
                    reply.complete(manifest)
                    return true
                }
            }
            return false
        }
    }
}
