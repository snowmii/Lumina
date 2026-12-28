package me.snowmii.lumina.debug

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.mojang.blaze3d.platform.InputConstants
import com.mojang.blaze3d.platform.NativeImage
import me.snowmii.lumina.Lumina
import me.snowmii.lumina.gi.BounceStepTiming
import me.snowmii.lumina.gi.RadianceReadback
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.setting.LuminaUi
import me.snowmii.lumina.setting.PanelRow
import me.snowmii.lumina.vk.debug.FrameInstrumentation
import me.snowmii.lumina.vk.debug.FrameInstrumentation.FrameSample
import me.snowmii.lumina.vk.debug.Profiler.ProfileSpan
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper
import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft
import net.minecraft.client.Screenshot
import net.minecraft.network.chat.Component
import net.minecraft.util.Util
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

object Capture {
    private class Recording(val directory: Path, val stepsAtStart: BounceStepTiming.Totals?) {
        val samples = ArrayList<FrameSample>()
        var info: JsonObject? = null

        @Volatile
        var display: NativeImage? = null
        var images: List<RadianceReadback.Image>? = null
    }

    private val logger = LoggerFactory.getLogger("lumina-capture")
    private val key = KeyMapping("key.lumina.capture", InputConstants.KEY_F8, LuminaUi.KEY_CATEGORY)
    private val folderName = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    private var recording: Recording? = null

    val status: String?
        get() = recording?.let { if (it.info == null) "Recording ${it.samples.size} frames" else "Saving capture" }

    fun install() {
        KeyMappingHelper.registerKeyMapping(key)
        ClientTickEvents.END_CLIENT_TICK.register { minecraft -> while (key.consumeClick()) toggle(minecraft) }
        ClientLifecycleEvents.CLIENT_STOPPING.register { minecraft ->
            recording?.let {
                val info = it.info ?: describe(minecraft)
                finish()
                write(it, info)
            }
        }
    }

    private fun toggle(minecraft: Minecraft) {
        val active = recording
        when {
            active == null -> {
                val directory = minecraft.gameDirectory.toPath().resolve("profiles").resolve(LocalDateTime.now().format(folderName))
                recording = Recording(directory, Lumina.session.bounceStepTotals())
                FrameInstrumentation.recorder = ::accept
                announce(minecraft, "Capture started")
            }

            active.info == null -> {
                active.info = describe(minecraft)
                Screenshot.takeScreenshot(minecraft.gameRenderer.mainRenderTarget()) { active.display = it }
                if (LuminaConfig.captureImages) Lumina.session.requestRadiance() else active.images = emptyList()
            }
        }
    }

    private fun accept(sample: FrameSample) {
        val active = recording ?: return
        active.samples += sample
        val info = active.info ?: return
        if (active.images == null || active.display == null) {
            val traces = LuminaConfig.enabled && Minecraft.getInstance().level != null
            active.images = active.images ?: if (traces) Lumina.session.pollRadiance() else emptyList()
            return
        }
        finish()
        Util.ioPool().execute {
            write(active, info)
            val minecraft = Minecraft.getInstance()
            minecraft.execute { announce(minecraft, "Capture saved to ${active.directory}") }
        }
    }

    private fun finish() {
        FrameInstrumentation.recorder = null
        recording = null
    }

    private fun announce(minecraft: Minecraft, message: String) {
        logger.info(message)
        minecraft.player?.sendSystemMessage(Component.literal(message))
    }

    private fun describe(minecraft: Minecraft) = JsonObject().apply {
        add("settings", LuminaConfig.write())
        add("dlss", JsonObject().also { json ->
            for (row in Lumina.session.dlssRows()) when (row) {
                is PanelRow.Toggle -> json.addProperty(row.label.string, row.get())
                is PanelRow.Cycle -> json.addProperty(row.label.string, row.value())
                else -> Unit
            }
        })
        add("window", numbers(minecraft.window.width, minecraft.window.height))
        addProperty("referenceSamples", Lumina.session.referenceSamples())
        minecraft.level?.let {
            addProperty("dimension", it.dimension().identifier().toString())
            addProperty("gameTime", it.gameTime)
        }
        minecraft.player?.let { add("camera", numbers(it.x, it.y, it.z, it.yRot, it.xRot)) }
    }

    private fun numbers(vararg values: Number) = JsonArray().also { json -> values.forEach(json::add) }

    private fun write(active: Recording, info: JsonObject) = runCatching {
        val directory = Files.createDirectories(active.directory)
        active.display?.use { it.writeToFile(directory.resolve("display.png")) }
        writeFrames(directory.resolve("frames.csv"), active.samples)
        active.images.orEmpty().forEach { writeNpy(directory.resolve("${it.name}.npy"), it) }
        info.addProperty("frames", active.samples.size)
        active.images?.firstOrNull()?.let { info.add("render", numbers(it.width, it.height)) }
        writeBounceSteps(directory.resolve("bounce-steps.csv"), active.stepsAtStart, active.samples.size)
        Files.writeString(directory.resolve("info.json"), GsonBuilder().setPrettyPrinting().create().toJson(info))
        logger.info("Capture complete: {}", directory.toAbsolutePath())
    }.onFailure { logger.error("Could not save capture to {}", active.directory, it) }

    internal fun writeFrames(file: Path, samples: List<FrameSample>) {
        val first = samples.firstOrNull()?.frame ?: return
        Files.newBufferedWriter(file).use { out ->
            out.appendLine("frame,kind,zone,value")
            for (sample in samples) {
                out.appendLine("${sample.frame},stat,interval,${sample.intervalMs}")
                out.appendLine("${sample.frame},stat,alloc,${sample.allocMb}")
                for (span in sample.spans) if (span.frame >= first) {
                    val kind = if (span.domain == ProfileSpan.Domain.GPU) "gpu" else "cpu"
                    out.appendLine("${span.frame},$kind,${span.label.name},${span.durationNanos * 1e-6}")
                }
            }
        }
    }

    internal fun writeNpy(file: Path, image: RadianceReadback.Image) {
        val shape = "{'descr': '<f2', 'fortran_order': False, 'shape': (${image.height}, ${image.width}, 4), }"
        val padding = NPY_ALIGNMENT - (NPY_PREFIX_BYTES + shape.length + 1) % NPY_ALIGNMENT
        val header = (shape + " ".repeat(padding) + "\n").toByteArray(Charsets.US_ASCII)
        val prefix = ByteBuffer.allocate(NPY_PREFIX_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            .put(0x93.toByte()).put("NUMPY".toByteArray(Charsets.US_ASCII)).put(1).put(0).putShort(header.size.toShort())
        Files.newOutputStream(file).use { it.write(prefix.array()); it.write(header); it.write(image.halfFloats) }
    }

    private fun writeBounceSteps(file: Path, start: BounceStepTiming.Totals?, frames: Int) {
        val end = Lumina.session.bounceStepTotals() ?: return
        fun since(at: LongArray, before: LongArray?, step: Int) = at[step] - (before?.get(step) ?: 0L)
        val laneNanos = since(end.nanos, start?.nanos, 0)
        if (laneNanos <= 0L || frames == 0) return
        Files.newBufferedWriter(file).use { out ->
            out.appendLine("step,share,lanes_per_frame,ns_per_lane")
            for ((step, label) in BounceStepTiming.STEPS) {
                val nanos = since(end.nanos, start?.nanos, step)
                val lanes = since(end.lanes, start?.lanes, step)
                val perLane = if (lanes > 0L) nanos.toDouble() / lanes else 0.0
                out.appendLine("$label,${nanos.toDouble() / laneNanos},${lanes.toDouble() / frames},$perLane")
            }
        }
    }

    private const val NPY_PREFIX_BYTES = 10
    private const val NPY_ALIGNMENT = 64
}
