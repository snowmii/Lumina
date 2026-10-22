package me.snowmii.lumina.vk;

/** One completed CPU or GPU span. GPU start ticks use the device clock domain. */
public record ProfileSpan(
	long id,
	long frame,
	ProfileLabel label,
	Domain domain,
	long lane,
	long parent,
	long startTick,
	long durationNanos
) {
	public enum Domain { CPU, GPU }
}
