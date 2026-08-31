package me.snowmii.lumina

import me.snowmii.vklib.api.ProfileSpan

internal data class CpuZoneSummary(val meanNanos: Long, val maxFrameNanos: Long)

/** Average includes zero for frames where optional scope did not run; max values come from same slowest frame. */
internal fun summarizeCpuFrames(frames: List<List<ProfileSpan>>): Map<String, CpuZoneSummary> {
    val complete = frames.filter { frame -> frame.any { it.label().name() == "frame" } }
    if (complete.isEmpty()) return emptyMap()
    val slowest = complete.maxBy { frame -> frame.filter { it.label().name() == "frame" }.sumOf(ProfileSpan::durationNanos) }
    val names = complete.asSequence().flatten().map { it.label().name() }.toSet()
    return names.associateWith { name ->
        CpuZoneSummary(
            complete.sumOf { frame -> frame.filter { it.label().name() == name }.sumOf(ProfileSpan::durationNanos) } / complete.size,
            slowest.filter { it.label().name() == name }.sumOf(ProfileSpan::durationNanos),
        )
    }
}
