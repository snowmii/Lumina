package me.snowmii.lumina

import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct
import me.snowmii.lumina.engine.accel.HardwareRaySupport
import me.snowmii.vklib.VulkanFeatureContributions
import me.snowmii.vklib.api.DeviceRequirements
import me.snowmii.vklib.api.DeviceRequirementsRegistry
import me.snowmii.vklib.api.VulkanContextListeners
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructureFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2
import org.lwjgl.vulkan.VkPhysicalDeviceRayQueryFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceOpacityMicromapFeaturesEXT
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features
import org.slf4j.LoggerFactory

/** Registers rayQuery / acceleration-structure device needs, then enables the HW path. */
object LuminaVkBootstrap {
    private val logger = LoggerFactory.getLogger("lumina-vk")

    @JvmStatic
    fun install() {
        if (java.lang.Boolean.getBoolean("lumina.profile.taker")) {
            DeviceRequirementsRegistry.register(DeviceRequirements.builder("lumina-taker-profile")
                .deviceExtension("VK_KHR_shader_clock").build())
            VulkanFeatureContributions.register("lumina-taker-profile", listOf(VulkanFeature(
                VulkanPNextStruct(org.lwjgl.vulkan.VkPhysicalDeviceShaderClockFeaturesKHR::class.java), "shaderDeviceClock")))
        }
        if (java.lang.Boolean.getBoolean("lumina.profile.pipelineStats")) {
            DeviceRequirementsRegistry.register(DeviceRequirements.builder("lumina-pipeline-stats")
                .deviceExtension("VK_KHR_pipeline_executable_properties").build())
            VulkanFeatureContributions.register("lumina-pipeline-stats", listOf(VulkanFeature(VulkanPNextStruct(
                org.lwjgl.vulkan.VkPhysicalDevicePipelineExecutablePropertiesFeaturesKHR::class.java), "pipelineExecutableInfo")))
        }
        DeviceRequirementsRegistry.register(
            DeviceRequirements.builder("lumina-rt")
                .deviceExtension("VK_KHR_acceleration_structure")
                .deviceExtension("VK_KHR_ray_query")
                .deviceExtension("VK_KHR_deferred_host_operations")
                .deviceExtension("VK_EXT_opacity_micromap")
                .build(),
        )
        VulkanFeatureContributions.register(
            "lumina-rt",
            listOf(
                VulkanFeature(
                    VulkanPNextStruct(VkPhysicalDeviceFeatures2::class.java),
                    "independentBlend"
                ),
                VulkanFeature(
                    VulkanPNextStruct(VkPhysicalDeviceFeatures2::class.java),
                    "shaderInt64"
                ),
                VulkanFeature(
                    VulkanPNextStruct(VkPhysicalDeviceAccelerationStructureFeaturesKHR::class.java),
                    "accelerationStructure"
                ),
                VulkanFeature(
                    VulkanPNextStruct(VkPhysicalDeviceRayQueryFeaturesKHR::class.java),
                    "rayQuery"
                ),
                VulkanFeature(
                    VulkanPNextStruct(VkPhysicalDeviceOpacityMicromapFeaturesEXT::class.java),
                    "micromap"
                ),
                VulkanFeature(
                    VulkanPNextStruct(VkPhysicalDeviceVulkan12Features::class.java),
                    "bufferDeviceAddress"
                ),
            ),
        )
        VulkanContextListeners.onRegistered {
            HardwareRaySupport.contextReady = true
            HardwareRaySupport.refreshEnabled()
            if (HardwareRaySupport.available()) {
                logger.info("Vulkan giver/taker GI / BLAS / TLAS path enabled")
            } else {
                logger.info("Vulkan giver/taker GI disabled in config")
            }
        }
    }
}
