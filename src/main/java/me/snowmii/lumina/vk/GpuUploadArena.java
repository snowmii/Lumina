package me.snowmii.lumina.vk;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;
import java.util.function.Consumer;

/** Persistent staging-buffer ring. One batch is sealed with its submission token. */
public final class GpuUploadArena implements AutoCloseable {
	private final VulkanContext context;
	private final VkDevice device;
	private final DeviceBuffer staging;
	private final TokenRingAllocator ring;
	private ByteBuffer hostScratch;

	public GpuUploadArena(final VulkanContext context, final long capacity) {
		this.context = Objects.requireNonNull(context, "context");
		this.device = context.requireVkDevice();
		this.staging = DeviceBuffer.createStaging(device, context.requireVkPhysicalDevice(), capacity);
		this.ring = new TokenRingAllocator(staging.size());
	}

	/** Records one ring-staged copy into caller-owned destination range. */
	public void upload(
		final VkCommandBuffer commandBuffer,
		final BufferRange destination,
		final long alignment,
		final Consumer<ByteBuffer> fill
	) {
		Objects.requireNonNull(commandBuffer, "commandBuffer");
		Objects.requireNonNull(destination, "destination");
		Objects.requireNonNull(fill, "fill");
		if (destination.size() > Integer.MAX_VALUE) {
			throw new IllegalArgumentException("Upload exceeds ByteBuffer capacity");
		}
		ring.reclaim(context.completedToken());
		final TokenRingAllocator.Range source = ring.allocate(destination.size(), alignment);
		try {
			if (staging.isMapped()) {
				final ByteBuffer target = MemoryUtil.memByteBuffer(
					staging.mappedAddress() + source.offset(),
					(int) destination.size()
				).order(ByteOrder.LITTLE_ENDIAN);
				fill.accept(target);
			} else {
				final ByteBuffer host = hostScratch(destination.size());
				host.clear().limit((int) destination.size()).order(ByteOrder.LITTLE_ENDIAN);
				fill.accept(host);
				host.rewind().limit((int) destination.size());
				staging.write(device, source.offset(), host);
			}
			try (MemoryStack stack = MemoryStack.stackPush()) {
				final VkBufferCopy.Buffer copy = VkBufferCopy.calloc(1, stack);
				copy.get(0)
					.srcOffset(source.offset())
					.dstOffset(destination.offset())
					.size(destination.size());
				VK10.vkCmdCopyBuffer(
					commandBuffer,
					staging.handle(),
					destination.buffer().handle(),
					copy
				);
			}
		} catch (RuntimeException | Error failure) {
			ring.abortPending();
			throw failure;
		}
	}

	/** Pins every upload recorded since the previous seal to this submission. */
	public void seal(final GpuCompletionToken token) {
		ring.seal(token);
	}

	/** Releases allocations from a recording batch that was not submitted. */
	public void abortPending() {
		ring.abortPending();
	}

	public long capacity() {
		return ring.capacity();
	}

	@Override
	public void close() {
		ring.reclaim(context.completedToken());
		if (!ring.isEmpty()) throw new IllegalStateException("Upload arena still has in-flight ranges");
		staging.destroy(device);
		if (hostScratch != null) {
			MemoryUtil.memFree(hostScratch);
			hostScratch = null;
		}
	}

	private ByteBuffer hostScratch(final long bytes) {
		if (hostScratch == null || hostScratch.capacity() < bytes) {
			if (hostScratch != null) MemoryUtil.memFree(hostScratch);
			hostScratch = MemoryUtil.memAlloc((int) bytes).order(ByteOrder.LITTLE_ENDIAN);
		}
		return hostScratch;
	}
}
