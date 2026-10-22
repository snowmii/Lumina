package me.snowmii.lumina.vk;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkMemoryAllocateFlagsInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkPhysicalDevice;

import java.util.Objects;

/** One Vulkan device-memory allocation shared by non-overlapping buffer ranges. */
public final class DeviceMemoryAllocation implements AutoCloseable {
	private final VkDevice device;
	private final long size;
	private final int memoryTypeIndex;
	private final boolean deviceAddress;
	private final AllocationRangeTracker ranges;
	private long memory;

	private DeviceMemoryAllocation(
		final VkDevice device,
		final long memory,
		final long size,
		final int memoryTypeIndex,
		final boolean deviceAddress
	) {
		this.device = device;
		this.memory = memory;
		this.size = size;
		this.memoryTypeIndex = memoryTypeIndex;
		this.deviceAddress = deviceAddress;
		this.ranges = new AllocationRangeTracker(size);
	}

	public static DeviceMemoryAllocation create(
		final VkDevice device,
		final VkPhysicalDevice physicalDevice,
		final long size,
		final int memoryProperties,
		final boolean deviceAddress
	) {
		return create(device, physicalDevice, size, -1, memoryProperties, deviceAddress);
	}

	public static DeviceMemoryAllocation create(
		final VkDevice device,
		final VkPhysicalDevice physicalDevice,
		final long size,
		final int memoryTypeBits,
		final int memoryProperties,
		final boolean deviceAddress
	) {
		Objects.requireNonNull(device, "device");
		Objects.requireNonNull(physicalDevice, "physicalDevice");
		if (size <= 0L) throw new IllegalArgumentException("size must be positive");
		final int memoryType = VulkanMemory.findMemoryType(physicalDevice, memoryTypeBits, memoryProperties);
		try (MemoryStack stack = MemoryStack.stackPush()) {
			final VkMemoryAllocateInfo info = VkMemoryAllocateInfo.calloc(stack)
				.sType(VK10.VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
				.allocationSize(size)
				.memoryTypeIndex(memoryType);
			if (deviceAddress) {
				final VkMemoryAllocateFlagsInfo flags = VkMemoryAllocateFlagsInfo.calloc(stack)
					.sType(VK12.VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_FLAGS_INFO)
					.flags(VK12.VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_BIT);
				info.pNext(flags.address());
			}
			final var out = stack.mallocLong(1);
			VulkanMemory.checkVk(VK10.vkAllocateMemory(device, info, null, out), "vkAllocateMemory");
			return new DeviceMemoryAllocation(device, out.get(0), size, memoryType, deviceAddress);
		}
	}

	long memory() {
		if (memory == 0L) throw new IllegalStateException("Backing allocation is closed");
		return memory;
	}

	AllocationRangeTracker.Range claim(final long offset, final long size, final long alignment, final int memoryTypeBits) {
		if ((memoryTypeBits & (1 << memoryTypeIndex)) == 0) {
			throw new IllegalArgumentException("Buffer is incompatible with backing memory type");
		}
		return ranges.claim(offset, size, alignment);
	}

	public long size() { return size; }
	public int memoryTypeIndex() { return memoryTypeIndex; }
	public boolean hasDeviceAddress() { return deviceAddress; }

	@Override
	public void close() {
		if (ranges.hasLiveRanges()) throw new IllegalStateException("Backing allocation still has live buffer ranges");
		final long value = memory;
		memory = 0L;
		if (value != 0L) VK10.vkFreeMemory(device, value, null);
	}
}
