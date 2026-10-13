package me.snowmii.lumina.engine.accel.streaming

/** Match delayed GPU samples to the terrain work submitted in that exact frame. */
internal class BlasStreamingBudget(
    private val maximumTriangles: Int,
    private val cpuTargetNanos: Long = 1_500_000L,
    private val gpuTargetNanos: Long = 750_000L,
) {
    init { require(maximumTriangles > 0) }
    private val frames = LongArray(SAMPLE_RING) { Long.MIN_VALUE }
    private val triangles = IntArray(SAMPLE_RING)
    private var cpuNanosPerTriangle = 0.0
    private var gpuNanosPerTriangle = 0.0
    private var warmupCommits = 0
    var triangleAllowance = minOf(INITIAL_TRIANGLES, maximumTriangles)
        private set

    fun recordCommit(frame: Long, committedTriangles: Int, cpuNanos: Long) {
        if (committedTriangles <= 0) return
        // Sparse batches are dominated by fixed submission/table costs. Treating
        // them as a marginal triangle cost collapses catch-up throughput to the floor.
        // The first commits also include cold driver/JIT work, not steady build cost.
        if (warmupCommits++ < WARMUP_COMMITS || committedTriangles < triangleAllowance / 2) return
        val slot = (frame and (SAMPLE_RING - 1).toLong()).toInt()
        frames[slot] = frame
        triangles[slot] = committedTriangles
        val sample = cpuNanos.toDouble() / committedTriangles
        cpuNanosPerTriangle = smooth(cpuNanosPerTriangle, sample)
        adjust()
    }

    fun recordGpu(frame: Long, gpuNanos: Long) {
        val slot = (frame and (SAMPLE_RING - 1).toLong()).toInt()
        if (frames[slot] != frame || triangles[slot] <= 0 || gpuNanos <= 0L) return
        gpuNanosPerTriangle = smooth(gpuNanosPerTriangle, gpuNanos.toDouble() / triangles[slot])
        frames[slot] = Long.MIN_VALUE
        adjust()
    }

    private fun smooth(previous: Double, sample: Double): Double =
        if (previous == 0.0) sample else previous * (1.0 - SAMPLE_WEIGHT) + sample * SAMPLE_WEIGHT

    private fun adjust() {
        val cpuLimit = if (cpuNanosPerTriangle > 0.0) {
            (cpuTargetNanos / cpuNanosPerTriangle).toInt()
        } else maximumTriangles
        val gpuLimit = if (gpuNanosPerTriangle > 0.0) {
            (gpuTargetNanos / gpuNanosPerTriangle).toInt()
        } else maximumTriangles
        val desired = minOf(maximumTriangles, cpuLimit, gpuLimit)
            .coerceIn(minOf(MINIMUM_TRIANGLES, maximumTriangles), maximumTriangles)
        // Grow gradually, but reduce immediately when the measured work is too costly.
        triangleAllowance = minOf(desired, triangleAllowance + maxOf(MINIMUM_GROWTH, triangleAllowance / GROWTH_DIVISOR))
    }

    fun clear() {
        frames.fill(Long.MIN_VALUE)
        cpuNanosPerTriangle = 0.0
        gpuNanosPerTriangle = 0.0
        warmupCommits = 0
        triangleAllowance = minOf(INITIAL_TRIANGLES, maximumTriangles)
    }
    private companion object {
        const val WARMUP_COMMITS = 3
        const val SAMPLE_RING = 64
        const val INITIAL_TRIANGLES = 30_000
        const val MINIMUM_TRIANGLES = 4_000
        const val MINIMUM_GROWTH = 1_000
        const val GROWTH_DIVISOR = 4
        const val SAMPLE_WEIGHT = 0.2
    }
}
