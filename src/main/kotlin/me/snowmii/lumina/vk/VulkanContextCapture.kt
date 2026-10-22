package me.snowmii.lumina.vk

import com.mojang.renderpearl.backend.vulkan.VulkanDevice
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice
import org.lwjgl.vulkan.VK12

/**
 * Builds [VulkanContext] from a live Minecraft [VulkanDevice].
 * Invoked from ctor-TAIL in [me.snowmii.lumina.mixin.VulkanDeviceMixin].
 * Lives outside the mixin package (Mixin forbids referencing classes there).
 */
object VulkanContextCapture {
	@JvmStatic
	fun capture(device: VulkanDevice, physicalDevice: VulkanPhysicalDevice): VulkanContext? {
		val instanceHandle = device.instance().vkInstance().address()
		val physicalDeviceHandle = physicalDevice.vkPhysicalDevice().address()
		val deviceHandle = device.vkDevice().address()
		val queueHandle = device.graphicsQueue().vkQueue().address()
		val graphicsPair = physicalDevice.graphicsQueueFamilyAndIndex() ?: return null
		if (instanceHandle == 0L || physicalDeviceHandle == 0L || deviceHandle == 0L || queueHandle == 0L) {
			return null
		}
		val encoder = device.createCommandEncoder()
		val queueFamilyMap = physicalDevice.queueFamilyCreateInfoMap()
		val computePair = physicalDevice.computeQueueFamilyAndIndex()
		return VulkanContext.fromCapturedDevice(
			instanceHandle,
			physicalDevice.vkPhysicalDevice(),
			device.vkDevice(),
			queueHandle,
			graphicsPair.leftInt(),
			// Extra queues start after the host-created count in the family.
			queueFamilyMap.get(graphicsPair.leftInt()),
			computePair?.leftInt() ?: 0,
			computePair?.let { queueFamilyMap.get(it.leftInt()) } ?: 0,
			{ encoder.allocateAndBeginTransientCommandBuffer() },
			{ commandBuffer ->
				VulkanMemory.checkVk(VK12.vkEndCommandBuffer(commandBuffer), "vkEndCommandBuffer")
				encoder.execute(commandBuffer)
			},
			{ destroy -> encoder.queueForDestroy { destroy.run() } },
		)
	}
}
