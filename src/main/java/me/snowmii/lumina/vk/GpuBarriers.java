package me.snowmii.lumina.vk;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRAccelerationStructure;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkMemoryBarrier;

/**
 * Common global memory barriers for compute / ray-query upload paths.
 */
public final class GpuBarriers {
	private GpuBarriers() {
	}

	/**
	 * After {@code vkCmdCopyBuffer} (and friends): make TRANSFER writes visible to
	 * acceleration-structure builds, later transfers, and compute shader reads.
	 */
	public static void afterTransfer(final VkCommandBuffer cmd) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			final VkMemoryBarrier.Buffer barrier = VkMemoryBarrier.calloc(1, stack);
			barrier.get(0).sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER);
			barrier.get(0).srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT);
			barrier.get(0).dstAccessMask(
				KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR
					| VK10.VK_ACCESS_SHADER_READ_BIT
					| VK10.VK_ACCESS_TRANSFER_READ_BIT
					| VK10.VK_ACCESS_TRANSFER_WRITE_BIT
			);
			VK10.vkCmdPipelineBarrier(
				cmd,
				VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
				KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR
					| VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
					| VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
				0,
				barrier,
				null,
				null
			);
		}
	}

	/**
	 * Between acceleration-structure builds that share scratch, or before tracing / copying AS outputs.
	 * Scratch is both read and written during a build — include both access bits on each side.
	 */
	public static void afterAccelerationStructureBuild(final VkCommandBuffer cmd) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			final VkMemoryBarrier.Buffer barrier = VkMemoryBarrier.calloc(1, stack);
			final int asRW =
				KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR
					| KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR;
			barrier.get(0).sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER);
			barrier.get(0).srcAccessMask(asRW);
			barrier.get(0).dstAccessMask(asRW | VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_TRANSFER_READ_BIT);
			VK10.vkCmdPipelineBarrier(
				cmd,
				KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
				KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR
					| VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
					| VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
				0,
				barrier,
				null,
				null
			);
		}
	}
}
