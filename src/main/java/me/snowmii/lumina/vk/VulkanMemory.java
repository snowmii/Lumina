package me.snowmii.lumina.vk;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRAccelerationStructure;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructurePropertiesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;

/**
 * Memory-type lookup and VkResult checking for engine-free GPU helpers.
 */
public final class VulkanMemory {
	private VulkanMemory() {
	}

	/**
	 * Finds a memory type index matching {@code typeFilter} and exact {@code properties}.
	 *
	 * @throws IllegalStateException if no type matches
	 */
	public static int findMemoryType(final VkPhysicalDevice physicalDevice, final int typeFilter, final int properties) {
		final VkPhysicalDeviceMemoryProperties memoryProperties = VkPhysicalDeviceMemoryProperties.calloc();
		try {
			VK10.vkGetPhysicalDeviceMemoryProperties(physicalDevice, memoryProperties);
			for (int index = 0; index < memoryProperties.memoryTypeCount(); index++) {
				if ((typeFilter & (1 << index)) != 0
					&& (memoryProperties.memoryTypes(index).propertyFlags() & properties) == properties) {
					return index;
				}
			}
			throw new IllegalStateException("No suitable Vulkan memory type for properties " + properties);
		} finally {
			memoryProperties.free();
		}
	}

	/**
	 * Minimum alignment for acceleration-structure build scratch device addresses.
	 * Misaligned scratch commonly causes {@code VK_ERROR_DEVICE_LOST} with no useful validation
	 * message when layers are off.
	 */
	public static int minAccelerationStructureScratchOffsetAlignment(final VkPhysicalDevice physicalDevice) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			final VkPhysicalDeviceAccelerationStructurePropertiesKHR asProps =
				VkPhysicalDeviceAccelerationStructurePropertiesKHR.calloc(stack)
					.sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ACCELERATION_STRUCTURE_PROPERTIES_KHR);
			final VkPhysicalDeviceProperties2 props = VkPhysicalDeviceProperties2.calloc(stack)
				.sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2)
				.pNext(asProps.address());
			VK11.vkGetPhysicalDeviceProperties2(physicalDevice, props);
			final int alignment = asProps.minAccelerationStructureScratchOffsetAlignment();
			return Math.max(alignment, 64);
		}
	}

	/** Rounds {@code address} up to a multiple of {@code alignment} (power of two). */
	public static long alignUp(final long address, final long alignment) {
		return (address + alignment - 1L) & -alignment;
	}

	public static void checkVk(final int result, final String label) {
		if (result != VK10.VK_SUCCESS) {
			throw new IllegalStateException(label + " failed with VkResult " + result);
		}
	}
}
