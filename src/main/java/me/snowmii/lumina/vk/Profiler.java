package me.snowmii.lumina.vk;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;
import org.lwjgl.vulkan.VkQueueFamilyProperties;

import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Scoped CPU and Vulkan GPU profiler.
 *
 * <p>CPU scopes support any thread. GPU scopes and {@link #beginFrame(long)} are render-thread
 * operations. GPU polling is non-blocking: unavailable and exhausted queries are retained or
 * dropped, never waited on. Labels should be created once and reused.
 */
public final class Profiler implements AutoCloseable {
	public record Config(int gpuSpanCapacity) {
		public static final Config DEFAULT = new Config(1024);

		public Config {
			if (gpuSpanCapacity < 1) throw new IllegalArgumentException("gpuSpanCapacity must be >= 1");
		}
	}

	@FunctionalInterface
	public interface Scope extends AutoCloseable {
		@Override
		void close();
	}

	@FunctionalInterface
	public interface GpuSpan {
		/** Records the end timestamp, possibly in a later command buffer on the same queue. */
		void end(VkCommandBuffer commandBuffer);
	}

	private static final Scope DROPPED_SCOPE = () -> {};
	private static final GpuSpan DROPPED_GPU_SPAN = ignored -> {};
	private static final int GPU_POLL_BATCH_SIZE = 32;
	private static final int GPU_RESULT_BYTES = 4 * Long.BYTES;

	private final VulkanContext context;
	private final long queryPool;
	private final double timestampPeriod;
	private final long timestampMask;
	private final byte[] queryState;
	private final GpuState[] gpuStates;
	private final Map<Long, GpuFrameState> gpuFrames = new LinkedHashMap<>();
	private final Map<String, ProfileLabel> labels = new ConcurrentHashMap<>();
	private final AtomicInteger nextLabel = new AtomicInteger();
	private final AtomicLong nextSpan = new AtomicLong(1);
	private final ConcurrentLinkedQueue<ProfileSpan> completedCpu = new ConcurrentLinkedQueue<>();
	private final ThreadLocal<ArrayDeque<CpuState>> cpuStack = ThreadLocal.withInitial(ArrayDeque::new);
	private final ThreadLocal<ArrayDeque<GpuState>> gpuStack = ThreadLocal.withInitial(ArrayDeque::new);
	private volatile ProfileSnapshot snapshot;
	private volatile long frame;
	private long sequence;
	private long droppedGpuSpans;
	private volatile boolean closed;

	private Profiler(VulkanContext context, Config config) {
		this.context = context;
		queryState = new byte[config.gpuSpanCapacity()];
		gpuStates = new GpuState[config.gpuSpanCapacity()];

		var properties = VkPhysicalDeviceProperties.calloc();
		try {
			VK10.vkGetPhysicalDeviceProperties(context.requireVkPhysicalDevice(), properties);
			timestampPeriod = properties.limits().timestampPeriod();
		} finally {
			properties.free();
		}
		try (var stack = MemoryStack.stackPush()) {
			var count = stack.callocInt(1);
			VK10.vkGetPhysicalDeviceQueueFamilyProperties(context.requireVkPhysicalDevice(), count, null);
			var families = VkQueueFamilyProperties.calloc(count.get(0), stack);
			VK10.vkGetPhysicalDeviceQueueFamilyProperties(context.requireVkPhysicalDevice(), count, families);
			int validBits = families.get(context.getGraphicsQueueFamily()).timestampValidBits();
			if (validBits == 0) throw new IllegalStateException("graphics queue does not support timestamps");
			timestampMask = validBits == Long.SIZE ? -1L : (1L << validBits) - 1L;
		}

		var info = VkQueryPoolCreateInfo.calloc();
		var output = MemoryUtil.memAllocLong(1);
		try {
			info.sType(VK10.VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO)
				.queryType(VK10.VK_QUERY_TYPE_TIMESTAMP)
				.queryCount(config.gpuSpanCapacity() * 2);
			VulkanMemory.checkVk(
				VK10.vkCreateQueryPool(context.requireVkDevice(), info, null, output),
				"vkCreateQueryPool"
			);
			queryPool = output.get(0);
		} finally {
			MemoryUtil.memFree(output);
			info.free();
		}
		snapshot = new ProfileSnapshot(0, timestampPeriod, java.util.List.of(), 0, 0);
	}

	public static Profiler create(VulkanContext context) {
		return new Profiler(java.util.Objects.requireNonNull(context, "context"), Config.DEFAULT);
	}

	public static Profiler create(VulkanContext context, Config config) {
		return new Profiler(
			java.util.Objects.requireNonNull(context, "context"),
			java.util.Objects.requireNonNull(config, "config")
		);
	}

	public ProfileLabel label(String name) {
		if (name == null || name.isBlank()) throw new IllegalArgumentException("name must not be blank");
		return labels.computeIfAbsent(name, value -> new ProfileLabel(nextLabel.getAndIncrement(), value));
	}

	/** Polls old GPU queries and publishes completed CPU/GPU spans without waiting. */
	public synchronized void beginFrame(long frame) {
		checkOpen();
		this.frame = frame;
		var completed = new ArrayList<ProfileSpan>();
		ProfileSpan cpu;
		while ((cpu = completedCpu.poll()) != null) completed.add(cpu);
		pollGpu();
		var frames = gpuFrames.entrySet().iterator();
		while (frames.hasNext()) {
			var entry = frames.next();
			var gpuFrame = entry.getValue();
			if (entry.getKey() == frame || gpuFrame.pending != 0) continue;
			// A frame with exhausted query capacity is incomplete, not an unusually fast frame.
			if (!gpuFrame.dropped) completed.addAll(gpuFrame.spans);
			frames.remove();
		}
		int pending = 0;
		for (byte state : queryState) if (state != 0) pending++;
		snapshot = new ProfileSnapshot(++sequence, timestampPeriod, completed, pending, droppedGpuSpans);
	}

	public Scope cpu(ProfileLabel label) {
		checkOpen();
		java.util.Objects.requireNonNull(label, "label");
		var stack = cpuStack.get();
		var state = new CpuState(
			nextSpan.getAndIncrement(), frame, label,
			stack.isEmpty() ? 0 : stack.peekLast().id,
			Thread.currentThread().threadId(), System.nanoTime(), stack
		);
		stack.addLast(state);
		return state;
	}

	public Scope gpu(VkCommandBuffer commandBuffer, ProfileLabel label) {
		GpuSpan span = gpuBegin(commandBuffer, label);
		return span == DROPPED_GPU_SPAN ? DROPPED_SCOPE : () -> span.end(commandBuffer);
	}

	/**
	 * GPU elapsed interval from TOP_OF_PIPE to BOTTOM_OF_PIPE. Includes dependency
	 * waits and may overlap adjacent scopes; durations must not be added as exclusive
	 * shader costs. Both endpoints must be submitted on the same queue.
	 */
	public synchronized GpuSpan gpuBegin(VkCommandBuffer commandBuffer, ProfileLabel label) {
		checkOpen();
		java.util.Objects.requireNonNull(commandBuffer, "commandBuffer");
		java.util.Objects.requireNonNull(label, "label");
		int slot = freeGpuSlot();
		if (slot < 0) {
			droppedGpuSpans++;
			gpuFrames.computeIfAbsent(frame, ignored -> new GpuFrameState()).dropped = true;
			return DROPPED_GPU_SPAN;
		}
		var stack = gpuStack.get();
		var state = new GpuState(
			nextSpan.getAndIncrement(), frame, label,
			stack.isEmpty() ? 0 : stack.peekLast().id,
			slot, stack
		);
		gpuStates[slot] = state;
		gpuFrames.computeIfAbsent(frame, ignored -> new GpuFrameState()).pending++;
		queryState[slot] = 1;
		stack.addLast(state);
		int firstQuery = slot * 2;
		// A free slot has never been submitted, or both timestamp commands completed.
		// Reset on the host so polling cannot observe availability from its previous use.
		VK12.vkResetQueryPool(context.requireVkDevice(), queryPool, firstQuery, 2);
		VK10.vkCmdWriteTimestamp(
			commandBuffer, VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, queryPool, firstQuery
		);
		return state;
	}

	public ProfileSnapshot snapshot() {
		return snapshot;
	}

	/** Converts a same-queue tick interval, including wraparound on narrower timestamp counters. */
	public long gpuElapsedNanos(long beginTick, long endTick) {
		return (long) (((endTick - beginTick) & timestampMask) * timestampPeriod);
	}

	private int freeGpuSlot() {
		for (int i = 0; i < queryState.length; i++) if (queryState[i] == 0) return i;
		return -1;
	}

	private void pollGpu() {
		try (var stack = MemoryStack.stackPush()) {
			var results = stack.malloc(GPU_POLL_BATCH_SIZE * GPU_RESULT_BYTES).order(ByteOrder.nativeOrder());
			for (int slot = 0; slot < queryState.length;) {
				if (queryState[slot] != 2) {
					slot++;
					continue;
				}
				int first = slot++;
				// Only poll ended spans: unused slots may not have been reset yet.
				while (slot < queryState.length && queryState[slot] == 2 && slot - first < GPU_POLL_BATCH_SIZE) slot++;
				results.clear().limit((slot - first) * GPU_RESULT_BYTES);
				int result = VK10.vkGetQueryPoolResults(
					context.requireVkDevice(), queryPool, first * 2, (slot - first) * 2, results,
					2L * Long.BYTES,
					VK10.VK_QUERY_RESULT_64_BIT | VK10.VK_QUERY_RESULT_WITH_AVAILABILITY_BIT
				);
				if (result != VK10.VK_SUCCESS && result != VK10.VK_NOT_READY) continue;
				for (int readySlot = first; readySlot < slot; readySlot++) {
					int offset = (readySlot - first) * GPU_RESULT_BYTES;
					// NOT_READY applies to the batch; other timestamp pairs can already be complete.
					if (results.getLong(offset + 8) == 0 || results.getLong(offset + 24) == 0) continue;
					long start = results.getLong(offset);
					long end = results.getLong(offset + 16);
					var state = gpuStates[readySlot];
					var gpuFrame = gpuFrames.get(state.frame);
					gpuFrame.spans.add(new ProfileSpan(
						state.id, state.frame, state.label, ProfileSpan.Domain.GPU,
						context.getGraphicsQueueHandle(), state.parent, start,
						gpuElapsedNanos(start, end)
					));
					gpuFrame.pending--;
					gpuStates[readySlot] = null;
					queryState[readySlot] = 0;
				}
			}
		}
	}

	private void checkOpen() {
		if (closed) throw new IllegalStateException("profiler is closed");
	}

	@Override
	public synchronized void close() {
		if (closed) return;
		closed = true;
		// Shutdown-only synchronization. Normal capture and polling never wait.
		context.waitForDeviceIdle();
		VK10.vkDestroyQueryPool(context.requireVkDevice(), queryPool, null);
	}

	private final class CpuState implements Scope {
		private final long id;
		private final long frame;
		private final ProfileLabel label;
		private final long parent;
		private final long lane;
		private final long start;
		private final ArrayDeque<CpuState> stack;
		private boolean ended;

		private CpuState(long id, long frame, ProfileLabel label, long parent, long lane, long start,
			ArrayDeque<CpuState> stack) {
			this.id = id;
			this.frame = frame;
			this.label = label;
			this.parent = parent;
			this.lane = lane;
			this.start = start;
			this.stack = stack;
		}

		@Override
		public void close() {
			if (ended) return;
			if (stack.peekLast() != this) throw new IllegalStateException("CPU profile scopes must close in LIFO order");
			ended = true;
			stack.removeLast();
			completedCpu.add(new ProfileSpan(
				id, frame, label, ProfileSpan.Domain.CPU, lane, parent, start, System.nanoTime() - start
			));
		}
	}

	private final class GpuState implements GpuSpan {
		private final long id;
		private final long frame;
		private final ProfileLabel label;
		private final long parent;
		private final int slot;
		private final ArrayDeque<GpuState> stack;
		private boolean ended;

		private GpuState(long id, long frame, ProfileLabel label, long parent,
			int slot, ArrayDeque<GpuState> stack) {
			this.id = id;
			this.frame = frame;
			this.label = label;
			this.parent = parent;
			this.slot = slot;
			this.stack = stack;
		}

		@Override
		public void end(VkCommandBuffer commandBuffer) {
			synchronized (Profiler.this) {
				java.util.Objects.requireNonNull(commandBuffer, "commandBuffer");
				if (ended) return;
				checkOpen();
				if (stack.peekLast() != this) throw new IllegalStateException("GPU profile scopes must close in LIFO order");
				ended = true;
				stack.removeLast();
				VK10.vkCmdWriteTimestamp(
					commandBuffer, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, queryPool, slot * 2 + 1
				);
				queryState[slot] = 2;
			}
		}
	}

	private static final class GpuFrameState {
		private final ArrayList<ProfileSpan> spans = new ArrayList<>();
		private int pending;
		private boolean dropped;
	}
}
