package me.snowmii.lumina

import com.mojang.renderpearl.backend.vulkan.init.FeatureSet
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct
import me.snowmii.lumina.engine.accel.HardwareRaySupport
import me.snowmii.lumina.vk.VulkanContext
import org.lwjgl.vulkan.VkPhysicalDevice
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructureFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceFaultFeaturesEXT
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2
import org.lwjgl.vulkan.VkPhysicalDeviceOpacityMicromapFeaturesEXT
import org.lwjgl.vulkan.VkPhysicalDevicePipelineExecutablePropertiesFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceRayQueryFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceRayTracingInvocationReorderFeaturesEXT
import org.lwjgl.vulkan.VkPhysicalDeviceRayTracingPipelineFeaturesKHR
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
        "VK_EXT_shader_atomic_float",
        "VK_EXT_memory_budget",
    )
    private val features = linkedSetOf<VulkanFeature>()

    private val rayPipeline = FeatureSet(
        "lumina-ray-pipeline",
        setOf("VK_KHR_ray_tracing_pipeline"),
        setOf(
            VulkanFeature(
                VulkanPNextStruct(VkPhysicalDeviceRayTracingPipelineFeaturesKHR::class.java),
                "rayTracingPipeline",
            ),
            VulkanFeature(
                VulkanPNextStruct(VkPhysicalDeviceRayTracingPipelineFeaturesKHR::class.java),
                "rayTracingPipelineTraceRaysIndirect",
            ),
        ),
    )
    private val invocationReorder = FeatureSet(
        "lumina-invocation-reorder",
        setOf("VK_EXT_ray_tracing_invocation_reorder"),
        setOf(VulkanFeature(
            VulkanPNextStruct(VkPhysicalDeviceRayTracingInvocationReorderFeaturesEXT::class.java),
            "rayTracingInvocationReorder",
        )),
    )
    private val opacityMicromap = FeatureSet(
        "lumina-opacity-micromap",
        setOf("VK_EXT_opacity_micromap"),
        setOf(VulkanFeature(VulkanPNextStruct(VkPhysicalDeviceOpacityMicromapFeaturesEXT::class.java), "micromap")),
    )

    @JvmStatic
    @Synchronized
    fun deviceFeatureSet(physicalDevice: VkPhysicalDevice): FeatureSet {
        var deviceFeatures = FeatureSet("lumina", extensions.toSet(), features.toSet())
        if (rayPipeline.isSupported(physicalDevice)) {
            deviceFeatures = deviceFeatures.composite(rayPipeline)
            if (invocationReorder.isSupported(physicalDevice)) {
                deviceFeatures = deviceFeatures.composite(invocationReorder)
            }
        }
        if (opacityMicromap.isSupported(physicalDevice)) {
            deviceFeatures = deviceFeatures.composite(opacityMicromap)
        }
        return deviceFeatures
    }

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
