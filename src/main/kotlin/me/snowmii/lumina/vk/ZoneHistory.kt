package me.snowmii.lumina.vk.debug

import me.snowmii.lumina.vk.debug.Profiler.ProfileSpan

/** Averages and worst frames over the last [WINDOW_NANOS], as the tree the spans themselves form. */
class ZoneHistory {
    class Stat(val label: String, val mean: Double, val max: Double, val children: List<Stat>)
    class Report(val interval: Stat, val cpuWork: Stat, val waits: Stat, val gpu: Stat, val allocMb: Stat) {
        val gpuBound: Boolean get() = gpu.mean > cpuWork.mean
    }

    private class Zone(val label: String, val parent: Zone? = null) {
        val children = LinkedHashMap<String, Zone>()
        val total = DoubleArray(BUCKETS)
        val peak = DoubleArray(BUCKETS)
        var inFrame = 0.0

        fun child(name: String) = children.getOrPut(name) { Zone(name, this) }

        fun endFrame(bucket: Int) {
            total[bucket] += inFrame; peak[bucket] = maxOf(peak[bucket], inFrame); inFrame = 0.0
            children.values.forEach { it.endFrame(bucket) }
        }

        fun clear(bucket: Int) {
            total[bucket] = 0.0; peak[bucket] = 0.0
            children.values.forEach { it.clear(bucket) }
        }

        fun stat(frames: Int): Stat = Stat(
            label, total.sum() / frames.coerceAtLeast(1), peak.max(),
            children.values.filter { it.peak.max() > 0.0 }.map { it.stat(frames) },
        )
    }

    private val interval = Zone("Frame")
    private val cpuWork = Zone("CPU")
    private val waits = Zone("Waiting")
    private val gpu = Zone("GPU")
    private val alloc = Zone("Allocated")
    private val perCpuFrame = listOf(interval, cpuWork, waits, alloc)
    private val cpuFrames = IntArray(BUCKETS)
    private val gpuFrames = IntArray(BUCKETS)
    private var bucket = 0
    private var bucketEnd = Long.MIN_VALUE

    var report: Report? = null; private set

    fun add(sample: FrameInstrumentation.FrameSample, now: Long) {
        interval.inFrame = sample.intervalMs
        alloc.inFrame = sample.allocMb
        val (gpuSpans, cpuSpans) = sample.spans.partition { it.domain == ProfileSpan.Domain.GPU }
        place(cpuSpans, cpuWork)
        perCpuFrame.forEach { it.endFrame(bucket) }
        cpuFrames[bucket]++
        gpuSpans.groupBy { it.frame }.values.forEach {
            place(it, gpu); gpu.endFrame(bucket); gpuFrames[bucket]++
        }
        if (now >= bucketEnd) roll(now)
    }

    private fun place(spans: List<ProfileSpan>, root: Zone) {
        val open = HashMap<Long, Zone>()
        for (span in spans.sortedBy { it.id }) {
            val name = span.label.name
            val ms = span.durationNanos * 1e-6
            val parent = open[span.parent]
            if (parent != null && span.domain == ProfileSpan.Domain.CPU && name in WAITS) {
                waits.inFrame += ms; waits.child(name).inFrame += ms
                generateSequence(parent, Zone::parent).forEach { it.inFrame -= ms }
                continue
            }
            val zone = parent?.child(name) ?: root.takeIf { span.parent == 0L && name == "frame" } ?: continue
            zone.inFrame += ms
            open[span.id] = zone
        }
    }

    private fun roll(now: Long) {
        val frames = cpuFrames.sum()
        report = Report(
            interval.stat(frames), cpuWork.stat(frames), waits.stat(frames), gpu.stat(gpuFrames.sum()), alloc.stat(frames),
        )
        bucketEnd = now + WINDOW_NANOS / BUCKETS
        bucket = (bucket + 1) % BUCKETS
        cpuFrames[bucket] = 0; gpuFrames[bucket] = 0
        (perCpuFrame + gpu).forEach { it.clear(bucket) }
    }

    private companion object {
        val WAITS = setOf("acquire", "submit-wait", "present", "limiter")
        const val WINDOW_NANOS = 3_000_000_000L
        const val BUCKETS = 15
    }
}
