package me.snowmii.lumina.debug

internal class TimingNode(
    val id: String,
    val label: String,
    val meanNanos: Long = 0L,
    val maxNanos: Long? = null,
    val text: String? = null,
    val children: List<TimingNode> = emptyList(),
)

internal class TimingReport(
    val frameMeanNanos: Long,
    val frameMaxNanos: Long,
    val gpuBound: Boolean,
    val cpu: TimingNode,
    val sync: TimingNode,
    val gpu: TimingNode,
    val details: TimingNode,
) {
    val fps: Double get() = if (frameMeanNanos > 0L) NANOS_PER_SECOND / frameMeanNanos else 0.0

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000.0
    }
}
