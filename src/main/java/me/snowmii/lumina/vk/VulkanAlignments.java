package me.snowmii.lumina.vk;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRAccelerationStructure;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkPhysicalDevice;

import java.util.Objects;

/** Queried buffer requirements plus Vulkan AS geometry alignment rules. */
public record VulkanAlignments(
	long accelerationStructureStorage,
	long scratch,
	long instanceData,
	long aabbData,
	long bufferDeviceAddress
) {
	public static final long MIN_ACCELERATION_STRUCTURE_STORAGE = 256L;
	public static final long MIN_INSTANCE_DATA = 16L;
	public static final long MIN_AABB_DATA = 8L;
	public static final long MIN_BUFFER_DEVICE_ADDRESS = 8L;

	public VulkanAlignments {
		requirePowerOfTwo(accelerationStructureStorage, "accelerationStructureStorage");
		requirePowerOfTwo(scratch, "scratch");
		requirePowerOfTwo(instanceData, "instanceData");
		requirePowerOfTwo(aabbData, "aabbData");
		requirePowerOfTwo(bufferDeviceAddress, "bufferDeviceAddress");
	}

	public static VulkanAlignments query(final VkDevice device, final VkPhysicalDevice physicalDevice) {
		Objects.requireNonNull(device, "device");
		Objects.requireNonNull(physicalDevice, "physicalDevice");
		final int addressUsage = VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT;
		final long asStorage = bufferAlignment(
			device,
			KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR | addressUsage
		);
		final long buildInput = bufferAlignment(
			device,
			KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR | addressUsage
		);
		final long address = bufferAlignment(device, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | addressUsage);
		return new VulkanAlignments(
			Math.max(MIN_ACCELERATION_STRUCTURE_STORAGE, asStorage),
			VulkanMemory.minAccelerationStructureScratchOffsetAlignment(physicalDevice),
			Math.max(MIN_INSTANCE_DATA, buildInput),
			Math.max(MIN_AABB_DATA, buildInput),
			Math.max(MIN_BUFFER_DEVICE_ADDRESS, address)
		);
	}

	public void requireAccelerationStructureStorageOffset(final long offset) {
		requireAligned(offset, accelerationStructureStorage, "Acceleration structure storage offset");
	}

	public void requireScratchAddress(final long address) {
		requireAligned(address, scratch, "Acceleration structure scratch address");
	}

	public void requireInstanceDataAddress(final long address) {
		requireAligned(address, instanceData, "Acceleration structure instance data address");
	}

	public void requireAabbDataAddress(final long address) {
		requireAligned(address, aabbData, "Acceleration structure AABB data address");
	}

	public void requireBufferDeviceAddress(final long address) {
		requireAligned(address, bufferDeviceAddress, "Buffer device address");
	}

	public static void requireAligned(final long value, final long alignment, final String label) {
		requirePowerOfTwo(alignment, "alignment");
		if ((value & (alignment - 1L)) != 0L) {
			throw new IllegalArgumentException(label + " must be aligned to " + alignment + " bytes");
		}
	}

	private static long bufferAlignment(final VkDevice device, final int usage) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			final VkBufferCreateInfo info = VkBufferCreateInfo.calloc(stack)
				.sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
				.size(256L)
				.usage(usage)
				.sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
			final var out = stack.mallocLong(1);
			VulkanMemory.checkVk(VK10.vkCreateBuffer(device, info, null, out), "vkCreateBuffer");
			final long buffer = out.get(0);
			try {
				final VkMemoryRequirements requirements = VkMemoryRequirements.calloc(stack);
				VK10.vkGetBufferMemoryRequirements(device, buffer, requirements);
				return requirements.alignment();
			} finally {
				VK10.vkDestroyBuffer(device, buffer, null);
			}
		}
	}

	private static void requirePowerOfTwo(final long value, final String label) {
		if (value <= 0L || (value & (value - 1L)) != 0L) {
			throw new IllegalArgumentException(label + " must be a positive power of two");
		}
	}
}
