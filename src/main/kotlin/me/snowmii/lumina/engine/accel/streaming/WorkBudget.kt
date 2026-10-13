package me.snowmii.lumina.engine.accel.streaming

/** Work units include the fixed dispatch cost, triangle work, and staging transfer work. */
internal fun estimatedBuildWork(triangles: Int, stagingBytes: Long): Long =
    200L + triangles + stagingBytes / 100L

/** Oversized commits borrow from future frames; selecting a deferred lease incurs no debt. */
internal class WorkBudget(private val target: Long) {
    init { require(target > 0L) }

    var debt: Long = 0L
        private set
    private var committedWork = 0L

    fun beginFrame(frameDeficitNanos: Long): Long {
        debt = maxOf(0L, debt + committedWork - target)
        committedWork = 0L
        val pacingAllowance = if (frameDeficitNanos > 0L) maxOf(2_000L, target / 2L) else target
        return maxOf(2_000L, pacingAllowance - minOf(debt, pacingAllowance))
    }

    fun committed(work: Long) { committedWork += work }

    fun clear() {
        debt = 0L
        committedWork = 0L
    }
}
