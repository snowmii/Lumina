package me.snowmii.lumina.vk

import com.mojang.renderpearl.backend.vulkan.VulkanDevice
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice
import org.lwjgl.vulkan.VK12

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
		return VulkanContext.fromCapturedDevice(
			physicalDevice.vkPhysicalDevice(),
			device.vkDevice(),
			queueHandle,
			graphicsPair.leftInt(),
			{ encoder.allocateAndBeginTransientCommandBuffer() },
			{ commandBuffer ->
				VulkanMemory.checkVk(VK12.vkEndCommandBuffer(commandBuffer), "vkEndCommandBuffer")
				encoder.execute(commandBuffer)
			},
			{ destroy -> encoder.queueForDestroy { destroy.run() } },
		)
	}
}
