package me.snowmii.lumina.vk.device

import me.snowmii.lumina.vk.CompletionQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GpuCompletionTokenTest {
    @Test
    fun completionAdvancesOnlyWhenEngineCallbackRuns() {
        val callbacks = ArrayList<Runnable>()
        val queue = CompletionQueue(1L)

        val first = queue.issueToken().also { token -> callbacks += Runnable { queue.complete(token.value) } }
        val second = queue.issueToken().also { token -> callbacks += Runnable { queue.complete(token.value) } }

        assertTrue(first < second)
        assertFalse(queue.isComplete(first))
        callbacks.removeFirst().run()
        assertTrue(queue.isComplete(first))
        assertFalse(queue.isComplete(second))
        callbacks.removeFirst().run()
        assertEquals(second, queue.completedToken())
    }

    @Test
    fun deviceIdleCompletionFlushesTokenRetirements() {
        val queue = CompletionQueue(2L)
        val token = queue.issueToken()
        var retired = false
        queue.retire(token) { retired = true }

        queue.completeAll()

        assertTrue(retired)
        assertTrue(queue.isComplete(token))
    }

    @Test
    fun unissuedTokenIsRejected() {
        val queue = CompletionQueue(3L)
        val foreign = CompletionQueue(4L).issueToken()

        assertFailsWith<IllegalArgumentException> { queue.isComplete(foreign) }
        assertEquals(0L, queue.lastSubmittedToken().value)
    }

    @Test
    fun tokensFromDifferentContextsCannotMix() {
        val left = CompletionQueue(5L).lastSubmittedToken()
        val rightQueue = CompletionQueue(6L)
        val right = rightQueue.lastSubmittedToken()

        assertFailsWith<IllegalArgumentException> { left.compareTo(right) }
        assertFailsWith<IllegalArgumentException> { rightQueue.isComplete(left) }
    }
}
