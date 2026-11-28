package me.snowmii.lumina

import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct
import me.snowmii.lumina.engine.accel.HardwareRaySupport
import me.snowmii.lumina.vk.VulkanContext
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructureFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceFaultFeaturesEXT
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2
import org.lwjgl.vulkan.VkPhysicalDeviceOpacityMicromapFeaturesEXT
import org.lwjgl.vulkan.VkPhysicalDevicePipelineExecutablePropertiesFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceRayQueryFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceShaderAtomicFloatFeaturesEXT
import org.lwjgl.vulkan.VkPhysicalDeviceShaderClockFeaturesKHR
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
        "VK_EXT_memory_budget",
    )
    private val features = linkedSetOf<VulkanFeature>()

    @JvmStatic
    @Synchronized
    fun deviceExtensions(): Set<String> = extensions.toSet()

    @JvmStatic
    @Synchronized
    fun deviceFeatures(): Set<VulkanFeature> = features.toSet()

    @JvmStatic
    @Synchronized
    fun install() {
        if (java.lang.Boolean.getBoolean("lumina.profile.taker")) {
            extensions.add("VK_KHR_shader_clock")
            features.add(VulkanFeature(VulkanPNextStruct(VkPhysicalDeviceShaderClockFeaturesKHR::class.java), "shaderDeviceClock"))
        }
        if (java.lang.Boolean.getBoolean("lumina.debug.deviceFault")) {
            extensions.add("VK_EXT_device_fault")
            features.add(VulkanFeature(VulkanPNextStruct(VkPhysicalDeviceFaultFeaturesEXT::class.java), "deviceFault"))
        }
        if (java.lang.Boolean.getBoolean("lumina.profile.pipelineStats")) {
            extensions.add("VK_KHR_pipeline_executable_properties")
            features.add(VulkanFeature(VulkanPNextStruct(VkPhysicalDevicePipelineExecutablePropertiesFeaturesKHR::class.java), "pipelineExecutableInfo"))
        }
        features.addAll(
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
                    VulkanPNextStruct(VkPhysicalDeviceShaderAtomicFloatFeaturesEXT::class.java),
                    "shaderBufferFloat32AtomicAdd"
                ),
            ),
        )
        val vulkan12 = VulkanPNextStruct(VkPhysicalDeviceVulkan12Features::class.java)
        for (feature in listOf(
            "bufferDeviceAddress",
            "runtimeDescriptorArray",
            "shaderSampledImageArrayNonUniformIndexing",
            "descriptorBindingPartiallyBound",
            "descriptorBindingSampledImageUpdateAfterBind",
            "descriptorBindingVariableDescriptorCount",
        )) features.add(VulkanFeature(vulkan12, feature))
        VulkanContext.onRegistered {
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
