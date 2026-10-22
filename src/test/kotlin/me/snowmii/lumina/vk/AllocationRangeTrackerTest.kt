package me.snowmii.lumina.vk

import me.snowmii.lumina.vk.AllocationRangeTracker
import me.snowmii.lumina.vk.VulkanContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AllocationRangeTrackerTest {
    @Test
    fun rejectsOverlappingLiveRanges() {
        val ranges = AllocationRangeTracker(1024)
        ranges.claim(0, 256, 64)

        assertFailsWith<IllegalStateException> { ranges.claim(128, 256, 64) }
        ranges.claim(256, 256, 64)
    }

    @Test
    fun rangeCannotBeReusedBeforeCompletion() {
        val callbacks = ArrayList<Runnable>()
        val context = VulkanContext.fromNativeHandles(
            1L, 2L, 3L, 4L, 0, 0, 0, 0,
            { null }, { }, { callbacks += it },
        )
        val ranges = AllocationRangeTracker(1024)
        val range = ranges.claim(0, 256, 64)
        val token = context.enqueueOnEngineEncoder(null)
        range.retire(context, token)

        assertFailsWith<IllegalStateException> { ranges.claim(0, 256, 64) }
        callbacks.forEach(Runnable::run)
        assertEquals(0L, ranges.claim(0, 256, 64).offset())
    }
}
