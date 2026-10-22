package me.snowmii.lumina.vk;

import java.util.List;

/** Immutable, renderer-neutral profiling data for text, graphs, or timeline adapters. */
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
