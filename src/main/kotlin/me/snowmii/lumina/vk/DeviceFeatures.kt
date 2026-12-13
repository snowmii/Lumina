/** blessed by human **/
@file:JvmName("DeviceFeatures")

package me.snowmii.lumina.vk

import com.mojang.renderpearl.backend.vulkan.init.FeatureSet
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct
import org.lwjgl.system.Struct
import org.lwjgl.vulkan.VkPhysicalDevice
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructureFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceFaultFeaturesEXT
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2
import org.lwjgl.vulkan.VkPhysicalDeviceOpacityMicromapFeaturesEXT
import org.lwjgl.vulkan.VkPhysicalDevicePipelineExecutablePropertiesFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceRayQueryFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceRayTracingInvocationReorderFeaturesNV
import org.lwjgl.vulkan.VkPhysicalDeviceRayTracingPipelineFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceShaderAtomicFloatFeaturesEXT
import org.lwjgl.vulkan.VkPhysicalDeviceShaderClockFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features
import java.lang.Boolean
import kotlin.String
import kotlin.to

// 64-bit integers in shaders, which hold GPU memory addresses.
private val int64 = FeatureSet(
    "lumina-int64",
    emptySet(),
    features(VkPhysicalDeviceFeatures2::class.java, "shaderInt64"),
)

// One atomic swap claims a whole 64-bit world grid cell key.
private val int64Atomics = FeatureSet(
    "lumina-int64-atomics",
    emptySet(),
    features(VkPhysicalDeviceVulkan12Features::class.java, "shaderBufferInt64Atomics"),
)

// Bindless textures and raw pointers: any ray can read any block texture or geometry buffer.
private val bindless = FeatureSet(
    "lumina-bindless",
    emptySet(),
    features(
        VkPhysicalDeviceVulkan12Features::class.java,
        // Shaders follow raw GPU pointers.
        "bufferDeviceAddress",
        // A shader texture list needs no fixed length.
        "runtimeDescriptorArray",
        // Neighbouring GPU threads may pick different textures from the list.
        "shaderSampledImageArrayNonUniformIndexing",
        // Slots of the list may stay empty.
        "descriptorBindingPartiallyBound",
        // Slots may be filled while the list is already in use.
        "descriptorBindingSampledImageUpdateAfterBind",
        // The list length is chosen when the list is created.
        "descriptorBindingVariableDescriptorCount",
    ),
)

// The search structures rays are traced against. The second extension is a prerequisite of the first.
private val accelerationStructure = FeatureSet(
    "lumina-acceleration-structure",
    setOf("VK_KHR_acceleration_structure", "VK_KHR_deferred_host_operations"),
    features(VkPhysicalDeviceAccelerationStructureFeaturesKHR::class.java, "accelerationStructure"),
)

// Fires a ray from an ordinary shader.
private val rayQuery = FeatureSet(
    "lumina-ray-query",
    setOf("VK_KHR_ray_query"),
    features(VkPhysicalDeviceRayQueryFeaturesKHR::class.java, "rayQuery"),
)

// Many GPU threads add light into the same decimal slot without losing any of it.
private val atomicFloat = FeatureSet(
    "lumina-atomic-float",
    setOf("VK_EXT_shader_atomic_float"),
    features(VkPhysicalDeviceShaderAtomicFloatFeaturesEXT::class.java, "shaderBufferFloat32AtomicAdd"),
)

// Lets the memory allocator know how much video memory is left.
private val memoryBudget = FeatureSet("lumina-memory-budget", setOf("VK_EXT_memory_budget"), emptySet())

// Dedicated ray shaders, with the number of rays decided on the GPU.
private val rayPipeline = FeatureSet(
    "lumina-ray-pipeline",
    setOf("VK_KHR_ray_tracing_pipeline"),
    features(
        VkPhysicalDeviceRayTracingPipelineFeaturesKHR::class.java,
        "rayTracingPipeline",
        "rayTracingPipelineTraceRaysIndirect",
    ),
)

// Hardware thread reordering inside ray-generation shaders to reduce divergence.
private val invocationReorder = FeatureSet(
    "lumina-invocation-reorder",
    setOf("VK_NV_ray_tracing_invocation_reorder"),
    features(VkPhysicalDeviceRayTracingInvocationReorderFeaturesNV::class.java, "rayTracingInvocationReorder"),
)

// Precomputed see-through masks, so rays pass cut-out textures such as leaves faster.
private val opacityMicromap = FeatureSet(
    "lumina-opacity-micromap",
    setOf("VK_EXT_opacity_micromap"),
    features(VkPhysicalDeviceOpacityMicromapFeaturesEXT::class.java, "micromap"),
)

// Reports which memory address was at fault after a GPU crash.
private val deviceFault = FeatureSet(
    "lumina-device-fault",
    setOf("VK_EXT_device_fault"),
    features(VkPhysicalDeviceFaultFeaturesEXT::class.java, "deviceFault"),
)

// Compiler statistics for each shader, such as register use.
private val pipelineStats = FeatureSet(
    "lumina-pipeline-stats",
    setOf("VK_KHR_pipeline_executable_properties"),
    features(VkPhysicalDevicePipelineExecutablePropertiesFeaturesKHR::class.java, "pipelineExecutableInfo"),
)

// A GPU clock shaders can read, for timing the steps of the bounce shader.
private val shaderClock = FeatureSet(
    "lumina-shader-clock",
    setOf("VK_KHR_shader_clock"),
    features(VkPhysicalDeviceShaderClockFeaturesKHR::class.java, "shaderDeviceClock"),
)

private val required = listOf(int64, int64Atomics, bindless, accelerationStructure, rayQuery, atomicFloat, memoryBudget)

private val developer = mapOf(
    "lumina.debug.deviceFault" to deviceFault,
    "lumina.profile.pipelineStats" to pipelineStats,
    "lumina.profile.bounceSteps" to shaderClock,
)

fun deviceFeatureSet(physicalDevice: VkPhysicalDevice): FeatureSet {
    val wanted = required.toMutableList()
    wanted += developer.filterKeys { Boolean.getBoolean(it) }.values
    if (rayPipeline.isSupported(physicalDevice)) {
        wanted += rayPipeline
        if (invocationReorder.isSupported(physicalDevice)) wanted += invocationReorder
    }
    if (opacityMicromap.isSupported(physicalDevice)) wanted += opacityMicromap
    return wanted.fold(FeatureSet("lumina", emptySet(), emptySet()), FeatureSet::composite)
}

private fun features(struct: Class<out Struct<*>>, vararg names: String): Set<VulkanFeature> {
    val pNext = VulkanPNextStruct(struct)
    return names.map { VulkanFeature(pNext, it) }.toSet()
}
