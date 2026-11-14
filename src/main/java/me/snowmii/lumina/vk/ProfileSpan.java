package me.snowmii.lumina.vk;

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
