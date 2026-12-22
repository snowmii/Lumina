package me.snowmii.lumina.debug

import me.snowmii.lumina.gi.RadianceReadback
import me.snowmii.lumina.vk.debug.FrameInstrumentation.FrameSample
import me.snowmii.lumina.vk.debug.Profiler.ProfileLabel
import me.snowmii.lumina.vk.debug.Profiler.ProfileSpan
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CaptureTest {
    @Test
    fun gpuSpansKeepTheirOwnFrameAndFramesBeforeTheRecordingAreLeftOut() {
        fun gpu(frame: Long) =
            ProfileSpan(frame, frame, ProfileLabel(0, "lumina"), ProfileSpan.Domain.GPU, 0, 0, 0, 2_000_000)

        val file = Files.createTempFile("frames", ".csv")
        Capture.writeFrames(
            file, listOf(FrameSample(10, 5.0, 0.5, listOf(gpu(8))), FrameSample(11, 6.0, 0.5, listOf(gpu(10)))),
        )
        val gpuRows = Files.readAllLines(file).filter { ",gpu," in it }
        assertEquals(listOf("10,gpu,lumina,2.0"), gpuRows)
    }

    @Test
    fun rawImageHeaderIsAlignedAndPixelsFollowUntouched() {
        val pixels = ByteArray(3 * 2 * 8) { it.toByte() }
        val file = Files.createTempFile("radiance", ".npy")
        Capture.writeNpy(file, RadianceReadback.Image("radiance", 3, 2, pixels))
        val bytes = Files.readAllBytes(file)
        val headerBytes = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getShort(8).toInt()
        val dataStart = 10 + headerBytes
        assertEquals(0, dataStart % 64)
        assertTrue("'shape': (2, 3, 4)" in String(bytes, 10, headerBytes))
        assertEquals('\n'.code.toByte(), bytes[dataStart - 1])
        assertContentEquals(pixels, bytes.copyOfRange(dataStart, bytes.size))
    }
}
