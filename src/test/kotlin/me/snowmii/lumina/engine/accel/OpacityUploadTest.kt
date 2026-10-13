package me.snowmii.lumina.engine.accel

import java.nio.ByteOrder
import java.nio.IntBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OpacityUploadTest {
    @Test
    fun atlasLargerThanSharedRingUploadsEveryWordWithBoundedScratch() {
        // 128 MiB plus a partial chunk: larger than the 64 MiB shared ring.
        val words = IntArray(32 * 1024 * 1024 + 3) { it xor Int.MIN_VALUE }
        var nextOffset = 0L
        var chunks = 0
        writeOpacityChunks(words) { offset, host ->
            assertEquals(nextOffset, offset)
            assertEquals(ByteOrder.LITTLE_ENDIAN, host.order())
            assertTrue(host.remaining() <= 4 * 1024 * 1024)
            val first = (offset / Int.SIZE_BYTES).toInt()
            val count = host.remaining() / Int.SIZE_BYTES
            assertEquals(IntBuffer.wrap(words, first, count), host.asIntBuffer())
            nextOffset += host.remaining()
            chunks++
        }
        assertEquals(words.size.toLong() * Int.SIZE_BYTES, nextOffset)
        assertEquals(33, chunks)
    }

    @Test
    fun emptyAtlasDoesNotAllocateOrWrite() {
        writeOpacityChunks(IntArray(0)) { _, _ -> error("empty upload") }
    }
}
