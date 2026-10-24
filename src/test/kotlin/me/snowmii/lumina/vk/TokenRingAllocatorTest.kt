package me.snowmii.lumina.vk

import me.snowmii.lumina.vk.GpuCompletionToken
import me.snowmii.lumina.vk.TokenRingAllocator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TokenRingAllocatorTest {
    @Test
    fun wrapsOnlyAfterOldSubmissionCompletes() {
        val ring = TokenRingAllocator(256)
        val first = ring.allocate(128, 16)
        ring.seal(GpuCompletionToken(1, 1))
        val second = ring.allocate(128, 16)
        ring.seal(GpuCompletionToken(1, 2))

        assertEquals(0, first.offset())
        assertEquals(128, second.offset())
        assertFailsWith<IllegalStateException> { ring.allocate(16, 16) }
        assertEquals(256, ring.liveBytes())

        ring.reclaim(GpuCompletionToken(1, 1))
        assertEquals(128, ring.liveBytes())
        assertEquals(0, ring.allocate(64, 16).offset())
        // The wrapped batch also holds the skipped tail beyond the second range.
        assertEquals(192, ring.liveBytes())
        ring.abortPending()
        ring.reclaim(GpuCompletionToken(1, 2))
        assertEquals(0, ring.liveBytes())
    }

    @Test
    fun abortReleasesWholeUnsubmittedBatch() {
        val ring = TokenRingAllocator(256)
        ring.allocate(64, 16)
        ring.allocate(64, 16)
        ring.abortPending()

        assertEquals(0, ring.allocate(256, 16).offset())
    }

    @Test
    fun sealRequiresMonotonicTokens() {
        val ring = TokenRingAllocator(256)
        ring.allocate(16, 8)
        ring.seal(GpuCompletionToken(1, 2))
        ring.allocate(16, 8)

        assertFailsWith<IllegalArgumentException> { ring.seal(GpuCompletionToken(1, 1)) }
    }
}
