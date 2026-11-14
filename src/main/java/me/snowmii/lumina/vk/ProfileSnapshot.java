package me.snowmii.lumina.vk;

import java.util.List;

public record ProfileSnapshot(
	long sequence,
	double gpuNanosPerTick,
	List<ProfileSpan> spans,
	int pendingGpuSpans,
	long droppedGpuSpans
) {
	public ProfileSnapshot {
		spans = List.copyOf(spans);
	}
}
