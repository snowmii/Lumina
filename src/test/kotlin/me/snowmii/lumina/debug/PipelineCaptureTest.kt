package me.snowmii.lumina.debug

import com.google.gson.JsonParser
import me.snowmii.lumina.vk.Profiler.ProfileLabel
import me.snowmii.lumina.vk.Profiler.ProfileSnapshot
import me.snowmii.lumina.vk.Profiler.ProfileSpan
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PipelineCaptureTest {
    @Test
    fun leavingTheWorldSavesTheFramesRecordedSoFar() = withCaptureDirectory { directory ->
        val capture = PipelineCapture(directory, 3, 0, delayNanos = 0)
        capture.finishOnWorldExit()
        assertTrue(capture.isActive)
        capture.accept(snapshot(1, "g-world")) { begin, end -> end - begin }
        capture.finishOnWorldExit()
        requireNotNull(capture.finish("Client stopped")).join(10_000)
        val report = readCapture(directory)
        assertEquals(false, report["complete"].asBoolean)
        assertEquals(1, report["frames"].asJsonArray.size())
    }

    @Test
    fun reachingTheTargetSavesRecordedDataOffTheRenderThread() = withCaptureDirectory { directory ->
        val capture = PipelineCapture(directory, 2, 0, delayNanos = 0)
        val exportThread = AtomicReference<Thread>()
        val elapsed: (Long, Long) -> Long = { begin, end ->
            exportThread.set(Thread.currentThread())
            end - begin
        }
        capture.recordAccel(1, AccelCaptureStats(tlasMetadataBytes = 1024L))
        capture.recordTaker(TakerSample(1, 32, 32, listOf(TakerStage("query", 100, 1))))
        capture.accept(snapshot(1, "g-world"), elapsed)
        assertEquals(null, exportThread.get())
        capture.accept(snapshot(2, "g-world"), elapsed)
        val writer = requireNotNull(capture.finish())
        writer.join(10_000)
        assertEquals(writer, exportThread.get())
        val report = readCapture(directory)
        assertEquals(true, report["complete"].asBoolean)
        val frame = report["frames"].asJsonArray[0].asJsonObject
        assertEquals(1024L, frame["accel"].asJsonObject["tlasMetadataBytes"].asLong)
        assertEquals(1, report["taker"].asJsonArray.size())
    }

    @Test
    fun menuFramesAreNotRecorded() = withCaptureDirectory { directory ->
        val capture = PipelineCapture(directory, 2, 0, delayNanos = 0)
        capture.accept(snapshot(0, "g-frame")) { begin, end -> end - begin }
        capture.accept(snapshot(1, "g-frame", "g-world")) { begin, end -> end - begin }
        capture.accept(snapshot(2, "g-frame", "g-world", "g-gi")) { begin, end -> end - begin }
        requireNotNull(capture.finish()).join(10_000)
        val frames = readCapture(directory)["frames"].asJsonArray
        assertEquals(listOf(1L, 2L), frames.map { it.asJsonObject["id"].asLong })
    }

    private fun snapshot(frame: Long, vararg stages: String) = ProfileSnapshot(frame, 1.0,
        stages.mapIndexed { index, stage ->
            ProfileSpan(frame * 10 + index, frame, ProfileLabel(index, stage),
                ProfileSpan.Domain.GPU, 1, 0, 100, 1000)
        }, 0, 0)

    private fun readCapture(directory: Path) = Files.list(directory).use { files ->
        val json = files.filter { it.toString().endsWith(".json") }.toList()
        assertEquals(1, json.size)
        JsonParser.parseString(Files.readString(json.single())).asJsonObject
    }

    private fun withCaptureDirectory(action: (Path) -> Unit) {
        val directory = Files.createTempDirectory("lumina-capture-lifecycle")
        try {
            action(directory)
        } finally {
            Files.list(directory).use { files -> files.forEach { Files.delete(it) } }
            Files.delete(directory)
        }
    }
}
