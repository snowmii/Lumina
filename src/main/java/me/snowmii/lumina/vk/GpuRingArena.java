package me.snowmii.lumina.vk;

import org.lwjgl.vulkan.VkDevice;

import java.util.Objects;

/** Device-local BDA ring for submission-lifetime buffers. One batch is sealed with its submission token. */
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

	/** Bump-allocates a range that lives until the next {@link #seal} token completes. */
	public BufferRange allocate(final long size, final long alignment) {
		ring.reclaim(context.completedToken());
		final TokenRingAllocator.Range range = ring.allocate(size, alignment);
		return new BufferRange(buffer, range.offset(), range.size());
	}

	public long deviceAddress(final BufferRange range) {
		return baseAddress + range.offset();
	}

	/** Pins every range allocated since the previous seal to this submission. */
	public void seal(final GpuCompletionToken token) {
		if (ring.hasPending()) ring.seal(token);
	}

	/** Releases ranges from a recording batch that was not submitted. */
	public void abortPending() {
		ring.abortPending();
	}

	public void reclaim(final GpuCompletionToken completed) {
		ring.reclaim(completed);
	}

	public long liveBytes() {
		return ring.liveBytes();
	}

	public long capacity() {
		return ring.capacity();
	}

	@Override
	public void close() {
		ring.reclaim(context.completedToken());
		if (!ring.isEmpty()) throw new IllegalStateException("Ring arena still has in-flight ranges");
		buffer.destroy(device);
	}
}
