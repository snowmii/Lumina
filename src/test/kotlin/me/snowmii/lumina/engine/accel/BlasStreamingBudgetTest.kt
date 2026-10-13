package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.accel.streaming.BlasStreamingBudget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BlasStreamingBudgetTest {
    @Test
    fun availableHeadroomIncreasesThroughputWithoutExceedingCeiling() {
        val budget = BlasStreamingBudget(120_000)
        repeat(20) { frame ->
            budget.recordCommit(frame.toLong(), budget.triangleAllowance, 300_000L)
            budget.recordGpu(frame.toLong(), 200_000L)
        }
        assertEquals(120_000, budget.triangleAllowance)
    }

    @Test
    fun costlyGpuSamplesReduceAdmissionAndUnmatchedSamplesAreIgnored() {
        val budget = BlasStreamingBudget(120_000)
        budget.recordGpu(10L, 100_000_000L)
        assertEquals(30_000, budget.triangleAllowance)
        repeat(3) { budget.recordCommit(it.toLong(), 30_000, 100_000_000L) }
        budget.recordCommit(10L, 30_000, 300_000L)
        budget.recordGpu(10L, 3_000_000L)
        assertTrue(budget.triangleAllowance <= 7_500)
        budget.clear()
        assertEquals(30_000, budget.triangleAllowance)
        budget.recordGpu(10L, 100_000_000L)
        assertEquals(30_000, budget.triangleAllowance)
    }

    @Test
    fun sparseBatchesAndColdDriverWorkDoNotCollapseCatchUpThroughput() {
        val budget = BlasStreamingBudget(120_000)
        repeat(3) { budget.recordCommit(it.toLong(), 30_000, 250_000_000L) }
        repeat(100) { frame ->
            budget.recordCommit((frame + 3).toLong(), 100, 600_000L)
            budget.recordGpu((frame + 3).toLong(), 300_000L)
        }
        assertEquals(30_000, budget.triangleAllowance)
        budget.recordCommit(103L, 30_000, 300_000L)
        assertTrue(budget.triangleAllowance > 30_000)
    }
}
