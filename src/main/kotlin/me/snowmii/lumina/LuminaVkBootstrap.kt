package me.snowmii.lumina

import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct
import me.snowmii.lumina.engine.HardwareRaySupport
import me.snowmii.vklib.VulkanFeatureContributions
import me.snowmii.vklib.api.DeviceRequirements
import me.snowmii.vklib.api.DeviceRequirementsRegistry
import me.snowmii.vklib.api.VulkanContextListeners
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructureFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceBufferDeviceAddressFeatures
import org.lwjgl.vulkan.VkPhysicalDeviceRayQueryFeaturesKHR
import org.slf4j.LoggerFactory

/** Registers rayQuery / acceleration-structure device needs, then enables the HW path. */
object LuminaVkBootstrap {
    private val logger = LoggerFactory.getLogger("lumina-vk")

    @JvmStatic
    fun install() {
        DeviceRequirementsRegistry.register(
            DeviceRequirements.builder("lumina-rt")
                .deviceExtension("VK_KHR_acceleration_structure")
                .deviceExtension("VK_KHR_ray_query")
                .deviceExtension("VK_KHR_deferred_host_operations")
                .build(),
        )
        VulkanFeatureContributions.register(
            "lumina-rt",
            listOf(
                VulkanFeature(
                    VulkanPNextStruct(VkPhysicalDeviceAccelerationStructureFeaturesKHR::class.java),
                    "accelerationStructure"
                ),
                VulkanFeature(
                    VulkanPNextStruct(VkPhysicalDeviceRayQueryFeaturesKHR::class.java),
                    "rayQuery"
                ),
                VulkanFeature(
                    VulkanPNextStruct(VkPhysicalDeviceBufferDeviceAddressFeatures::class.java),
                    "bufferDeviceAddress"
                ),
            ),
        )
        VulkanContextListeners.onRegistered {
            HardwareRaySupport.contextReady = true
            HardwareRaySupport.refreshEnabled()
            if (HardwareRaySupport.available()) {
                logger.info("Vulkan rayQuery / BLAS / TLAS path enabled")
            } else {
                logger.info("Vulkan hardware rays disabled in config")
            }
        }
    }
}
