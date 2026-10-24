package me.snowmii.lumina.vk;

import java.util.ArrayDeque;
import java.util.ArrayList;

/** Contiguous ring ranges retained until their submission token completes. */
public final class TokenRingAllocator {
	private final long capacity;
	private final ArrayDeque<Segment> live = new ArrayDeque<>();
	private final ArrayList<Segment> pending = new ArrayList<>();
	private long head;
	private long batchStart;
	private GpuCompletionToken lastSealed;

	public TokenRingAllocator(final long capacity) {
		if (capacity <= 0L) throw new IllegalArgumentException("capacity must be positive");
		this.capacity = capacity;
	}

	public synchronized Range allocate(final long size, final long alignment) {
		if (size <= 0L || size > capacity) throw new IllegalArgumentException("invalid ring allocation size");
		if (alignment <= 0L || (alignment & (alignment - 1L)) != 0L) {
			throw new IllegalArgumentException("alignment must be a positive power of two");
		}
		if (pending.isEmpty()) batchStart = head;
		if (live.isEmpty()) head = 0L;
		final long tail = live.isEmpty() ? capacity : live.getFirst().offset;
		long offset = alignUp(head, alignment);
		if (head >= tail) {
			if (offset > capacity - size) {
				offset = 0L;
				if (!live.isEmpty() && size > tail) throw exhausted(size);
			}
		} else if (offset + size > tail) {
			throw exhausted(size);
		}
		final Segment segment = new Segment(offset, size);
		live.addLast(segment);
		pending.add(segment);
		head = offset + size;
		return new Range(offset, size);
	}

	public synchronized void seal(final GpuCompletionToken token) {
		if (pending.isEmpty()) throw new IllegalStateException("No pending ring allocations");
		if (lastSealed != null && token.compareTo(lastSealed) < 0) {
			throw new IllegalArgumentException("Completion tokens must be sealed in submission order");
		}
		for (final Segment segment : pending) segment.token = token;
		pending.clear();
		lastSealed = token;
	}

	public synchronized void reclaim(final GpuCompletionToken completed) {
		while (!live.isEmpty()) {
			final Segment first = live.getFirst();
			if (first.token == null || first.token.compareTo(completed) > 0) break;
			live.removeFirst();
		}
		if (live.isEmpty()) head = 0L;
	}

	public synchronized void abortPending() {
		if (pending.isEmpty()) return;
		for (int index = pending.size() - 1; index >= 0; index--) {
			if (live.removeLast() != pending.get(index)) throw new IllegalStateException("Ring pending order corrupted");
		}
		pending.clear();
		head = live.isEmpty() ? 0L : batchStart;
	}

	public long capacity() { return capacity; }
	public synchronized boolean isEmpty() { return live.isEmpty(); }
	public synchronized boolean hasPending() { return !pending.isEmpty(); }

	/** Bytes new allocations cannot use, including tail padding skipped by a wrap. */
	public synchronized long liveBytes() {
		if (live.isEmpty()) return 0L;
		final long tail = live.getFirst().offset;
		return head > tail ? head - tail : capacity - tail + head;
	}

	private IllegalStateException exhausted(final long size) {
		return new IllegalStateException("Ring exhausted for " + size + " bytes; wait for completion or grow arena");
	}

	private static long alignUp(final long value, final long alignment) {
		return (value + alignment - 1L) & -alignment;
	}

	public record Range(long offset, long size) { }

	private static final class Segment {
		private final long offset;
		private final long size;
		private GpuCompletionToken token;

		private Segment(final long offset, final long size) {
			this.offset = offset;
			this.size = size;
		}
	}
}
