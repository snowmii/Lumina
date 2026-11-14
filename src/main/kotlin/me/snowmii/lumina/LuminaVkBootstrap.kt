package me.snowmii.lumina

import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct
import me.snowmii.lumina.engine.accel.HardwareRaySupport
import me.snowmii.lumina.vk.VulkanFeatureContributions
import me.snowmii.lumina.vk.VulkanContextListeners
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructureFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2
import org.lwjgl.vulkan.VkPhysicalDeviceRayQueryFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceOpacityMicromapFeaturesEXT
import org.lwjgl.vulkan.VkPhysicalDeviceShaderAtomicFloatFeaturesEXT
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features
import org.slf4j.LoggerFactory

object LuminaVkBootstrap {
    private val logger = LoggerFactory.getLogger("lumina-vk")
    private val extensions = linkedSetOf(
        "VK_KHR_acceleration_structure",
        "VK_KHR_ray_query",
        "VK_KHR_deferred_host_operations",
        "VK_EXT_opacity_micromap",
        "VK_EXT_shader_atomic_float",
    )

    @JvmStatic
    fun deviceExtensions(): Set<String> = extensions.toSet()

    @JvmStatic
    fun install() {
        if (java.lang.Boolean.getBoolean("lumina.profile.taker")) {
            extensions.add("VK_KHR_shader_clock")
            VulkanFeatureContributions.register(listOf(VulkanFeature(
                VulkanPNextStruct(org.lwjgl.vulkan.VkPhysicalDeviceShaderClockFeaturesKHR::class.java), "shaderDeviceClock")))
        }
        if (java.lang.Boolean.getBoolean("lumina.debug.deviceFault")) {
            extensions.add("VK_EXT_device_fault")
            VulkanFeatureContributions.register(listOf(VulkanFeature(VulkanPNextStruct(
                org.lwjgl.vulkan.VkPhysicalDeviceFaultFeaturesEXT::class.java), "deviceFault")))
        }
        if (java.lang.Boolean.getBoolean("lumina.profile.pipelineStats")) {
            extensions.add("VK_KHR_pipeline_executable_properties")
            VulkanFeatureContributions.register(listOf(VulkanFeature(VulkanPNextStruct(
                org.lwjgl.vulkan.VkPhysicalDevicePipelineExecutablePropertiesFeaturesKHR::class.java), "pipelineExecutableInfo")))
        }
        VulkanFeatureContributions.register(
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
                VulkanFeature(
                    VulkanPNextStruct(VkPhysicalDeviceShaderAtomicFloatFeaturesEXT::class.java),
                    "shaderBufferFloat32AtomicAdd"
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
