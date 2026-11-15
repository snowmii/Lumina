package me.snowmii.lumina.vk;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDevice;

import java.util.ArrayList;
import java.util.List;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

public final class VulkanContext {
	private static final AtomicLong NEXT_CONTEXT_ID = new AtomicLong();
	private static final List<Consumer<VulkanContext>> LISTENERS = new ArrayList<>();
	private static volatile VulkanContext currentContext;

	private final long contextId;
	private final VkPhysicalDevice vkPhysicalDevice;
	private final VkDevice vkDevice;
	private final long graphicsQueueHandle;
	private final int graphicsQueueFamily;
	private final double timestampPeriod;
	private final Supplier<VkCommandBuffer> recordingCommandBufferSource;
	private final Consumer<VkCommandBuffer> submittedCommandBufferSink;
	private final Consumer<Runnable> completedSubmitRetirementSink;
	private final AtomicLong submittedToken = new AtomicLong();
	private final AtomicLong completedToken = new AtomicLong();
	private final NavigableMap<Long, ArrayList<Runnable>> retirements = new TreeMap<>();

	private VulkanContext(
		final VkPhysicalDevice vkPhysicalDevice,
		final VkDevice vkDevice,
		final long graphicsQueueHandle,
		final int graphicsQueueFamily,
		final double timestampPeriod,
		final Supplier<VkCommandBuffer> commandBufferSource,
		final Consumer<VkCommandBuffer> commandBufferSink,
		final Consumer<Runnable> completedSubmitRetirementSink
	) {
		if (graphicsQueueHandle == 0L) {
			throw new IllegalArgumentException("Vulkan graphics queue handle must be non-zero");
		}
		Objects.requireNonNull(commandBufferSource, "command buffer source must be provided");
		Objects.requireNonNull(commandBufferSink, "command buffer sink must be provided");
		this.contextId = NEXT_CONTEXT_ID.incrementAndGet();
		this.vkPhysicalDevice = vkPhysicalDevice;
		this.vkDevice = vkDevice;
		this.graphicsQueueHandle = graphicsQueueHandle;
		this.graphicsQueueFamily = graphicsQueueFamily;
		this.timestampPeriod = timestampPeriod;
		this.recordingCommandBufferSource = commandBufferSource;
		this.submittedCommandBufferSink = commandBufferSink;
		this.completedSubmitRetirementSink = completedSubmitRetirementSink;
	}

	public static VulkanContext getCurrent() {
		return currentContext;
	}

	public static synchronized void register(final VulkanContext context) {
		currentContext = Objects.requireNonNull(context, "context");
		for (final Consumer<VulkanContext> listener : LISTENERS) {
			listener.accept(context);
		}
	}

	public static synchronized void onRegistered(final Consumer<VulkanContext> listener) {
		Objects.requireNonNull(listener, "listener");
		LISTENERS.add(listener);
		final VulkanContext current = currentContext;
		if (current != null) {
			listener.accept(current);
		}
	}

	public static VulkanContext capture(final VulkanDevice device) {
		final VkDevice vkDevice = device.vkDevice();
		final VkPhysicalDevice vkPhysicalDevice = vkDevice.getPhysicalDevice();
		final long instanceHandle = device.instance().vkInstance().address();
		final long physicalDeviceHandle = vkPhysicalDevice.address();
		final long deviceHandle = vkDevice.address();
		final long queueHandle = device.graphicsQueue().vkQueue().address();
		final int graphicsQueueFamily = device.graphicsQueue().queueFamilyIndex();
		if (instanceHandle == 0L || physicalDeviceHandle == 0L || deviceHandle == 0L || queueHandle == 0L || graphicsQueueFamily < 0) {
			return null;
		}
		final VulkanCommandEncoder encoder = device.createCommandEncoder();
		return new VulkanContext(
			vkPhysicalDevice,
			vkDevice,
			queueHandle,
			graphicsQueueFamily,
			device.getDeviceInfo().timestampPeriod(),
			encoder::allocateAndBeginTransientCommandBuffer,
			commandBuffer -> {
				VulkanMemory.checkVk(VK12.vkEndCommandBuffer(commandBuffer), "vkEndCommandBuffer");
				encoder.execute(commandBuffer);
			},
			destroy -> encoder.queueForDestroy(destroy::run)
		);
	}

	public VkPhysicalDevice getVkPhysicalDevice() {
		return vkPhysicalDevice;
	}

	public VkDevice requireVkDevice() {
		if (vkDevice == null) {
			throw new IllegalStateException("VulkanContext has no live VkDevice (handle-only context)");
		}
		return vkDevice;
	}

	public VkPhysicalDevice requireVkPhysicalDevice() {
		if (vkPhysicalDevice == null) {
			throw new IllegalStateException("VulkanContext has no live VkPhysicalDevice (handle-only context)");
		}
		return vkPhysicalDevice;
	}

	public long getGraphicsQueueHandle() {
		return graphicsQueueHandle;
	}

	public int getGraphicsQueueFamily() {
		return graphicsQueueFamily;
	}

	public double getTimestampPeriod() {
		return timestampPeriod;
	}

	public VkCommandBuffer allocateRecordingCommandBuffer() {
		return recordingCommandBufferSource.get();
	}

	public GpuCompletionToken enqueueOnEngineEncoder(final VkCommandBuffer commandBuffer) {
		submittedCommandBufferSink.accept(commandBuffer);
		final long value = submittedToken.incrementAndGet();
		if (completedSubmitRetirementSink != null) {
			completedSubmitRetirementSink.accept(() -> complete(value));
		}
		return new GpuCompletionToken(contextId, value);
	}

	public GpuCompletionToken lastSubmittedToken() {
		return new GpuCompletionToken(contextId, submittedToken.get());
	}

	public GpuCompletionToken completedToken() {
		return new GpuCompletionToken(contextId, completedToken.get());
	}

	public boolean isComplete(final GpuCompletionToken token) {
		requireOwnToken(token);
		return completedToken.get() >= token.value();
	}

	private void requireOwnToken(final GpuCompletionToken token) {
		Objects.requireNonNull(token, "token");
		if (token.contextId() != contextId) {
			throw new IllegalArgumentException("Completion token belongs to another Vulkan context");
		}
		if (token.value() > submittedToken.get()) {
			throw new IllegalArgumentException("Completion token has not been submitted");
		}
	}

	public void retire(final GpuCompletionToken token, final Runnable destroy) {
		requireOwnToken(token);
		Objects.requireNonNull(destroy, "destroy");
		if (completedSubmitRetirementSink == null && !isComplete(token)) {
			throw new IllegalStateException("VulkanContext has no engine completion source");
		}
		boolean runNow;
		synchronized (retirements) {
			runNow = completedToken.get() >= token.value();
			if (!runNow) retirements.computeIfAbsent(token.value(), ignored -> new ArrayList<>()).add(destroy);
		}
		if (runNow) destroy.run();
	}

	private void complete(final long value) {
		completedToken.accumulateAndGet(value, Math::max);
		final ArrayList<Runnable> ready = new ArrayList<>();
		synchronized (retirements) {
			retirements.headMap(completedToken.get(), true).values().forEach(ready::addAll);
			retirements.headMap(completedToken.get(), true).clear();
		}
		Throwable failure = null;
		for (final Runnable retirement : ready) {
			try {
				retirement.run();
			} catch (RuntimeException | Error thrown) {
				if (failure == null) failure = thrown; else failure.addSuppressed(thrown);
			}
		}
		if (failure instanceof RuntimeException runtime) throw runtime;
		if (failure instanceof Error error) throw error;
	}

	public void waitForDeviceIdle() {
		VulkanMemory.checkVk(VK10.vkDeviceWaitIdle(requireVkDevice()), "vkDeviceWaitIdle");
	}

	public void completeAfterDeviceIdle() {
		complete(submittedToken.get());
	}

	public static VulkanContext fromCapturedDevice(
		final VkPhysicalDevice vkPhysicalDevice,
		final VkDevice vkDevice,
		final long vkQueue,
		final int graphicsQueueFamily,
		final Supplier<VkCommandBuffer> commandBufferSource,
		final Consumer<VkCommandBuffer> commandBufferSink,
		final Consumer<Runnable> completedSubmitRetirementSink
	) {
		return new VulkanContext(
			Objects.requireNonNull(vkPhysicalDevice, "physical device must be provided"),
			Objects.requireNonNull(vkDevice, "device must be provided"),
			vkQueue,
			graphicsQueueFamily,
			0.0,
			commandBufferSource,
			commandBufferSink,
			Objects.requireNonNull(completedSubmitRetirementSink, "completion retirement sink must be provided")
		);
	}

	public static VulkanContext fromNativeHandles(
		final long vkQueue,
		final int graphicsQueueFamily,
		final Supplier<VkCommandBuffer> commandBufferSource,
		final Consumer<VkCommandBuffer> commandBufferSink,
		final Consumer<Runnable> completedSubmitRetirementSink
	) {
		return new VulkanContext(
			null,
			null,
			vkQueue,
			graphicsQueueFamily,
			0.0,
			commandBufferSource,
			commandBufferSink,
			completedSubmitRetirementSink
		);
	}
}
