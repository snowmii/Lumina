package me.snowmii.lumina.vk;

import java.util.NavigableMap;
import java.util.TreeMap;

/** Validates non-overlapping live ranges inside one backing allocation. */
public final class AllocationRangeTracker {
	private final long size;
	private final NavigableMap<Long, Range> live = new TreeMap<>();

	public AllocationRangeTracker(final long size) {
		if (size <= 0L) throw new IllegalArgumentException("size must be positive");
		this.size = size;
	}

	public synchronized Range claim(final long offset, final long size, final long alignment) {
		if (offset < 0L || size <= 0L || offset > this.size - size) {
			throw new IllegalArgumentException("Range exceeds backing allocation");
		}
		if (alignment <= 0L || (alignment & (alignment - 1L)) != 0L || offset % alignment != 0L) {
			throw new IllegalArgumentException("Range offset does not satisfy alignment " + alignment);
		}
		final var lower = live.floorEntry(offset);
		if (lower != null && lower.getValue().end() > offset) throw overlap(offset, size);
		final var upper = live.ceilingEntry(offset);
		if (upper != null && offset + size > upper.getKey()) throw overlap(offset, size);
		final Range range = new Range(this, offset, size);
		live.put(offset, range);
		return range;
	}

	private IllegalStateException overlap(final long offset, final long size) {
		return new IllegalStateException("Range [" + offset + ", " + (offset + size) + ") overlaps live allocation");
	}

	public synchronized boolean hasLiveRanges() {
		return !live.isEmpty();
	}

	private synchronized void release(final Range range) {
		if (live.remove(range.offset, range)) range.released = true;
	}

	public static final class Range implements AutoCloseable {
		private final AllocationRangeTracker owner;
		private final long offset;
		private final long size;
		private boolean released;

		private Range(final AllocationRangeTracker owner, final long offset, final long size) {
			this.owner = owner;
			this.offset = offset;
			this.size = size;
		}

		public long offset() { return offset; }
		public long size() { return size; }
		public long end() { return offset + size; }
		public boolean isReleased() { return released; }

		/** Keeps range live until submission token completes. */
		public void retire(final VulkanContext context, final GpuCompletionToken token) {
			if (released) throw new IllegalStateException("Range is already released");
			context.retire(token, this::close);
		}

		@Override
		public void close() {
			owner.release(this);
		}
	}
}
