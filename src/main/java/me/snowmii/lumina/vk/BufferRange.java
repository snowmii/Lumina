package me.snowmii.lumina.vk;

import java.util.Objects;

/** Logical range inside one Vulkan buffer. */
public record BufferRange(DeviceBuffer buffer, long offset, long size) {
	public BufferRange {
		Objects.requireNonNull(buffer, "buffer");
		if (offset < 0L || size <= 0L || offset > buffer.size() - size) {
			throw new IllegalArgumentException("Range exceeds buffer");
		}
	}

	public static BufferRange entire(final DeviceBuffer buffer) {
		return new BufferRange(buffer, 0L, buffer.size());
	}
}
