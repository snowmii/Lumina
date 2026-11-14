package me.snowmii.lumina.vk;

import java.util.Objects;

public record BufferRange(DeviceBuffer buffer, long offset, long size) {
	public BufferRange {
		Objects.requireNonNull(buffer, "buffer");
		if (offset < 0L || size <= 0L || offset > buffer.size() - size) {
			throw new IllegalArgumentException("Range exceeds buffer");
		}
	}
}
