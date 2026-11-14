package me.snowmii.lumina.vk;

import org.lwjgl.vulkan.VkDevice;

import java.util.Objects;

public final class GpuRingArena implements AutoCloseable {
	private final VulkanContext context;
	private final VkDevice device;
	private final DeviceBuffer buffer;
	private final TokenRingAllocator ring;
	private final long baseAddress;

	public GpuRingArena(final VulkanContext context, final long capacity, final int usage) {
		this.context = Objects.requireNonNull(context, "context");
		this.device = context.requireVkDevice();
		this.buffer = DeviceBuffer.createDeviceLocal(device, context.requireVkPhysicalDevice(), capacity, usage, true);
		this.ring = new TokenRingAllocator(buffer.size());
		this.baseAddress = buffer.deviceAddress(device);
	}

	public BufferRange allocate(final long size, final long alignment) {
		ring.reclaim(context.completedToken());
		final TokenRingAllocator.Range range = ring.allocate(size, alignment);
		return new BufferRange(buffer, range.offset(), range.size());
	}

	public long deviceAddress(final BufferRange range) {
		return baseAddress + range.offset();
	}

	public void seal(final GpuCompletionToken token) {
		if (ring.hasPending()) ring.seal(token);
	}

	public void abortPending() {
		ring.abortPending();
	}

	public void reclaim(final GpuCompletionToken completed) {
		ring.reclaim(completed);
	}

	public long liveBytes() {
		return ring.liveBytes();
	}

	@Override
	public void close() {
		ring.reclaim(context.completedToken());
		if (!ring.isEmpty()) throw new IllegalStateException("Ring arena still has in-flight ranges");
		buffer.destroy(device);
	}
}
