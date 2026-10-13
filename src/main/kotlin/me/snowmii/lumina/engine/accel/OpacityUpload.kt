package me.snowmii.lumina.engine.accel

import org.lwjgl.system.MemoryUtil
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val OPACITY_STAGING_CHUNK_BYTES = 4 * 1024 * 1024

/** Fill dedicated atlas staging without allocating another atlas-sized CPU buffer. */
internal fun writeOpacityChunks(words: IntArray, write: (Long, ByteBuffer) -> Unit) {
    if (words.isEmpty()) return
    val chunkWords = minOf(words.size, OPACITY_STAGING_CHUNK_BYTES / Int.SIZE_BYTES)
    val host = MemoryUtil.memAlloc(chunkWords * Int.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    try {
        var wordOffset = 0
        while (wordOffset < words.size) {
            val count = minOf(chunkWords, words.size - wordOffset)
            host.clear().limit(count * Int.SIZE_BYTES)
            host.asIntBuffer().put(words, wordOffset, count)
            write(wordOffset.toLong() * Int.SIZE_BYTES, host)
            wordOffset += count
        }
    } finally {
        MemoryUtil.memFree(host)
    }
}
