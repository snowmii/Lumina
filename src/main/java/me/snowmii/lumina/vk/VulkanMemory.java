package me.snowmii.lumina.vk;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRAccelerationStructure;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructurePropertiesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;

public final class VulkanMemory {
	private VulkanMemory() {
	}

	public static int findMemoryType(final VkPhysicalDevice physicalDevice, final int typeFilter, final int properties) {
		return findMemoryType(physicalDevice, typeFilter, properties, false, 0);
	}

	static int findMemoryType(final VkPhysicalDevice physicalDevice, final int typeFilter, final int properties,
		final boolean preferNonLocal, final int preferredProperties) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			final VkPhysicalDeviceMemoryProperties memoryProperties = VkPhysicalDeviceMemoryProperties.calloc(stack);
			VK10.vkGetPhysicalDeviceMemoryProperties(physicalDevice, memoryProperties);
			return selectMemoryType(memoryProperties, typeFilter, properties, preferNonLocal, preferredProperties);
		}
	}

	static int selectMemoryType(final VkPhysicalDeviceMemoryProperties memory, final int typeFilter,
		final int required, final boolean preferNonLocal, final int preferred) {
		int best = -1;
		int bestScore = -1;
		for (int index = 0; index < memory.memoryTypeCount(); index++) {
			if ((typeFilter & (1 << index)) == 0) continue;
			final var type = memory.memoryTypes(index);
			if ((type.propertyFlags() & required) != required) continue;
			final boolean nonLocal = (memory.memoryHeaps(type.heapIndex()).flags()
				& VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) == 0;
			final int score = (preferNonLocal && nonLocal ? 2 : 0)
				+ ((type.propertyFlags() & preferred) == preferred ? 1 : 0);
			if (score > bestScore) {
				best = index;
				bestScore = score;
			}
		}
		if (best < 0) throw new IllegalStateException("No suitable Vulkan memory type for properties " + required);
		return best;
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

	public static long alignUp(final long address, final long alignment) {
		return (address + alignment - 1L) & -alignment;
	}

	public static void checkVk(final int result, final String label) {
		if (result != VK10.VK_SUCCESS) {
			throw new IllegalStateException(label + " failed with VkResult " + result);
		}
	}
}
