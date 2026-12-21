package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.textures.BindlessTextureRegistry
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.memory.VulkanMemory
import org.junit.Assume.assumeTrue
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_OPACITY_MICROMAP_FEATURES_EXT
import org.lwjgl.vulkan.EXTShaderAtomicFloat.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_ATOMIC_FLOAT_FEATURES_EXT
import org.lwjgl.vulkan.NVRayTracingInvocationReorder.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_RAY_TRACING_INVOCATION_REORDER_FEATURES_NV
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ACCELERATION_STRUCTURE_FEATURES_KHR
import org.lwjgl.vulkan.KHRPipelineExecutableProperties
import org.lwjgl.vulkan.KHRRayQuery
import org.lwjgl.vulkan.KHRRayTracingPipeline
import org.lwjgl.vulkan.KHRSynchronization2
import org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER
import org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_SAMPLER
import org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
import org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
import org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
import org.lwjgl.vulkan.VK10.VK_QUEUE_COMPUTE_BIT
import org.lwjgl.vulkan.VK10.VK_SHADER_STAGE_COMPUTE_BIT
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_APPLICATION_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_SUCCESS
import org.lwjgl.vulkan.VK10.vkCreateComputePipelines
import org.lwjgl.vulkan.VK10.vkCreateDescriptorSetLayout
import org.lwjgl.vulkan.VK10.vkCreateDevice
import org.lwjgl.vulkan.VK10.vkCreateInstance
import org.lwjgl.vulkan.VK10.vkCreatePipelineLayout
import org.lwjgl.vulkan.VK10.vkCreateShaderModule
import org.lwjgl.vulkan.VK10.vkDestroyDescriptorSetLayout
import org.lwjgl.vulkan.VK10.vkDestroyDevice
import org.lwjgl.vulkan.VK10.vkDestroyInstance
import org.lwjgl.vulkan.VK10.vkDestroyPipeline
import org.lwjgl.vulkan.VK10.vkDestroyPipelineLayout
import org.lwjgl.vulkan.VK10.vkDestroyShaderModule
import org.lwjgl.vulkan.VK10.vkEnumeratePhysicalDevices
import org.lwjgl.vulkan.VK10.vkGetDeviceQueue
import org.lwjgl.vulkan.VK10.vkGetPhysicalDeviceQueueFamilyProperties
import org.lwjgl.vulkan.VK11
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkApplicationInfo
import org.lwjgl.vulkan.VkComputePipelineCreateInfo
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkDeviceCreateInfo
import org.lwjgl.vulkan.VkDeviceQueueCreateInfo
import org.lwjgl.vulkan.VkInstance
import org.lwjgl.vulkan.VkInstanceCreateInfo
import org.lwjgl.vulkan.VkPhysicalDevice
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructureFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2
import org.lwjgl.vulkan.VkPhysicalDeviceOpacityMicromapFeaturesEXT
import org.lwjgl.vulkan.VkPhysicalDevicePipelineExecutablePropertiesFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceRayQueryFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceRayTracingInvocationReorderFeaturesNV
import org.lwjgl.vulkan.VkPhysicalDeviceRayTracingPipelineFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceShaderAtomicFloatFeaturesEXT
import org.lwjgl.vulkan.VkPhysicalDeviceSynchronization2FeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features
import org.lwjgl.vulkan.VkPipelineExecutableInfoKHR
import org.lwjgl.vulkan.VkPipelineExecutableStatisticKHR
import org.lwjgl.vulkan.VkPipelineInfoKHR
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo
import org.lwjgl.vulkan.VkPushConstantRange
import org.lwjgl.vulkan.VkQueueFamilyProperties
import org.lwjgl.vulkan.VkRayTracingPipelineCreateInfoKHR
import org.lwjgl.vulkan.VkRayTracingShaderGroupCreateInfoKHR
import org.lwjgl.vulkan.VkShaderModuleCreateInfo
import org.lwjgl.vulkan.VkSpecializationInfo
import org.lwjgl.vulkan.VkSpecializationMapEntry
import kotlin.test.Test
import kotlin.test.assertEquals

class PathWavePipelineStatsTest {
    private companion object {
        val PATH_WAVE_STEPS = listOf(
            "path_camera", "path_primary", "path_shadow", "path_resolve", "world_grid_resolve", "path_specular_motion",
        )
    }

    @Test
    fun pathPipelineRegisterPressure() {
        assumeTrue(System.getenv("LUMINA_TEST_VULKAN") == "1")
        val cleanup = ArrayDeque<() -> Unit>()
        try {
            MemoryStack.stackPush().use { stack ->
                val app = VkApplicationInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_APPLICATION_INFO)
                    .apiVersion(VK12.VK_API_VERSION_1_2)
                val instanceInfo = VkInstanceCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO)
                    .pApplicationInfo(app)
                val pointer = stack.mallocPointer(1)
                assertEquals(VK_SUCCESS, vkCreateInstance(instanceInfo, null, pointer))
                val instance = VkInstance(pointer[0], instanceInfo)
                cleanup.addFirst { vkDestroyInstance(instance, null) }
                val count = stack.mallocInt(1)
                vkEnumeratePhysicalDevices(instance, count, null)
                val physicals = stack.mallocPointer(count[0])
                vkEnumeratePhysicalDevices(instance, count, physicals)
                val physical = (0 until count[0]).map { VkPhysicalDevice(physicals[it], instance) }.first {
                    val feature = VkPhysicalDeviceOpacityMicromapFeaturesEXT.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_OPACITY_MICROMAP_FEATURES_EXT)
                    VK11.vkGetPhysicalDeviceFeatures2(it, VkPhysicalDeviceFeatures2.calloc(stack)
                        .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2).pNext(feature.address()))
                    feature.micromap()
                }
                vkGetPhysicalDeviceQueueFamilyProperties(physical, count, null)
                val families = VkQueueFamilyProperties.calloc(count[0], stack)
                vkGetPhysicalDeviceQueueFamilyProperties(physical, count, families)
                val family = (0 until count[0]).first { families[it].queueFlags() and VK_QUEUE_COMPUTE_BIT != 0 }
                val execProps = VkPhysicalDevicePipelineExecutablePropertiesFeaturesKHR.calloc(stack)
                    .sType(KHRPipelineExecutableProperties.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PIPELINE_EXECUTABLE_PROPERTIES_FEATURES_KHR)
                    .pipelineExecutableInfo(true)
                val features12 = VkPhysicalDeviceVulkan12Features.calloc(stack)
                    .sType(VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES).bufferDeviceAddress(true)
                    .runtimeDescriptorArray(true).shaderSampledImageArrayNonUniformIndexing(true)
                    .descriptorBindingPartiallyBound(true).descriptorBindingSampledImageUpdateAfterBind(true)
                    .descriptorBindingVariableDescriptorCount(true)
                    .pNext(execProps.address())
                val synchronization2 = VkPhysicalDeviceSynchronization2FeaturesKHR.calloc(stack)
                    .sType(KHRSynchronization2.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SYNCHRONIZATION_2_FEATURES_KHR)
                    .synchronization2(true).pNext(features12.address())
                val accelerationFeature = VkPhysicalDeviceAccelerationStructureFeaturesKHR.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ACCELERATION_STRUCTURE_FEATURES_KHR)
                    .accelerationStructure(true).pNext(synchronization2.address())
                val rayFeature = VkPhysicalDeviceRayQueryFeaturesKHR.calloc(stack)
                    .sType(KHRRayQuery.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_RAY_QUERY_FEATURES_KHR)
                    .rayQuery(true).pNext(accelerationFeature.address())
                val rayPipelineFeature = VkPhysicalDeviceRayTracingPipelineFeaturesKHR.calloc(stack)
                    .sType(KHRRayTracingPipeline.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_RAY_TRACING_PIPELINE_FEATURES_KHR)
                    .rayTracingPipeline(true).pNext(rayFeature.address())
                val atomicFloatFeature = VkPhysicalDeviceShaderAtomicFloatFeaturesEXT.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_ATOMIC_FLOAT_FEATURES_EXT)
                    .shaderBufferFloat32AtomicAdd(true).pNext(rayPipelineFeature.address())
                val serFeature = VkPhysicalDeviceRayTracingInvocationReorderFeaturesNV.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_RAY_TRACING_INVOCATION_REORDER_FEATURES_NV)
                    .rayTracingInvocationReorder(true).pNext(atomicFloatFeature.address())
                val micromapFeature = VkPhysicalDeviceOpacityMicromapFeaturesEXT.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_OPACITY_MICROMAP_FEATURES_EXT)
                    .micromap(true).pNext(serFeature.address())
                val queues = VkDeviceQueueCreateInfo.calloc(1, stack)
                queues[0].sType(VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO).queueFamilyIndex(family)
                    .pQueuePriorities(stack.floats(1f))
                val deviceInfo = VkDeviceCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO)
                    .pEnabledFeatures(VkPhysicalDeviceFeatures.calloc(stack).shaderInt64(true))
                    .pNext(micromapFeature.address()).pQueueCreateInfos(queues)
                    .ppEnabledExtensionNames(stack.pointers(
                        stack.UTF8("VK_KHR_acceleration_structure"),
                        stack.UTF8("VK_KHR_deferred_host_operations"),
                        stack.UTF8("VK_KHR_ray_query"),
                        stack.UTF8("VK_KHR_ray_tracing_pipeline"),
                        stack.UTF8("VK_NV_ray_tracing_invocation_reorder"),
                        stack.UTF8("VK_EXT_shader_atomic_float"),
                        stack.UTF8("VK_KHR_synchronization2"),
                        stack.UTF8("VK_EXT_opacity_micromap"),
                        stack.UTF8("VK_KHR_pipeline_executable_properties"),
                    ))
                assertEquals(VK_SUCCESS, vkCreateDevice(physical, deviceInfo, null, pointer))
                val device = VkDevice(pointer[0], physical, deviceInfo)
                cleanup.addFirst { vkDestroyDevice(device, null) }
                VulkanMemory.createAllocator(device)
                cleanup.addFirst { VulkanMemory.destroyAllocator(device) }

                vkGetDeviceQueue(device, family, 0, pointer)
                val context = VulkanContext.fromCapturedDevice(
                    physical, device, pointer[0], family, { error("Pipeline creation records no commands") }, {}, {},
                )
                val bindings = (0..<PathTraceLayout.DESCRIPTOR_COUNT).filterNot { it in PathTraceLayout.OMITTED_BINDINGS }
                val textureArray = BindlessTextureRegistry(
                    context, bindings.size,
                    TriangleRecord.FEATURE_TEXTURE_CAPACITY,
                    TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX,
                )
                cleanup.addFirst { textureArray.close() }
                val storageBufferBindings = PathTraceLayout.STORAGE_BINDINGS + 7
                val storageImageBindings = PathTraceLayout.STORAGE_IMAGE_BINDINGS + 4
                val layoutBindings = VkDescriptorSetLayoutBinding.calloc(bindings.size, stack)
                for ((index, binding) in bindings.withIndex()) {
                    val type = when (binding) {
                        0 -> VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
                        5 -> KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR
                        PathTraceLayout.TEXTURE_SAMPLER_BINDING -> VK_DESCRIPTOR_TYPE_SAMPLER
                        in storageBufferBindings -> VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
                        in storageImageBindings -> VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
                        else -> VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER
                    }
                    layoutBindings[index].binding(binding).descriptorType(type)
                        .descriptorCount(1)
                        .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT or KHRRayTracingPipeline.VK_SHADER_STAGE_RAYGEN_BIT_KHR)
                }
                val handle = stack.mallocLong(1)
                val setLayoutInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO).pBindings(layoutBindings)
                assertEquals(VK_SUCCESS, vkCreateDescriptorSetLayout(device, setLayoutInfo, null, handle))
                val setLayout = handle[0]
                cleanup.addFirst { vkDestroyDescriptorSetLayout(device, setLayout, null) }

                val pushRange = VkPushConstantRange.calloc(1, stack)
                pushRange[0]
                    .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT or KHRRayTracingPipeline.VK_SHADER_STAGE_RAYGEN_BIT_KHR)
                    .offset(0).size(4)
                val pipeLayoutInfo = VkPipelineLayoutCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
                    .pSetLayouts(stack.longs(setLayout, textureArray.layout)).pPushConstantRanges(pushRange)
                assertEquals(VK_SUCCESS, vkCreatePipelineLayout(device, pipeLayoutInfo, null, handle))
                val pipelineLayout = handle[0]
                cleanup.addFirst { vkDestroyPipelineLayout(device, pipelineLayout, null) }

                val probe = System.getenv("LUMINA_PIPE_SPV")
                val shaders = if (probe != null) {
                    val specs = System.getenv("LUMINA_PIPE_SPECS").orEmpty().split(',').filter { it.isNotBlank() }
                        .map { it.trim().toInt() }.ifEmpty { listOf(0) }
                    listOf(Triple("probe", java.io.File(probe).readBytes(), specs))
                } else {
                    val primarySpecs = listOf(0, 2, 3, 513, 515, 1025, 1027, DEBUG_MODE, DEBUG_MODE or 2)
                    val cameraSpecs = listOf(0, 2, 6, 16384, 16386, 16390, DEPTH_ONLY_MODE)
                    val bounceSpecs = listOf(0, 1, 1025)
                    PATH_WAVE_STEPS.map { name ->
                        val bytes = javaClass.classLoader.getResourceAsStream("assets/lumina/shaders/$name.spv")!!.readAllBytes()
                        val specs = when (name) {
                            "path_camera" -> cameraSpecs
                            "path_primary" -> primarySpecs
                            else -> listOf(0)
                        }
                        Triple(name, bytes, specs)
                    } + listOf("path_bounce_rgen", "path_bounce_ser_rgen").map { name ->
                        Triple(
                            name,
                            javaClass.classLoader.getResourceAsStream("assets/lumina/shaders/$name.spv")!!.readAllBytes(),
                            bounceSpecs,
                        )
                    }
                }
                for ((name, bytes, testSpecs) in shaders) {
                    val isRayGen = name.endsWith("_rgen") || probe?.endsWith("_rgen.spv") == true
                    val spirv = MemoryUtil.memAlloc(bytes.size).put(bytes).flip()
                    cleanup.addFirst { MemoryUtil.memFree(spirv) }
                    val moduleInfo = VkShaderModuleCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO).pCode(spirv)
                    assertEquals(VK_SUCCESS, vkCreateShaderModule(device, moduleInfo, null, handle))
                    val shaderModule = handle[0]
                    cleanup.addFirst { vkDestroyShaderModule(device, shaderModule, null) }

                    for (spec in testSpecs) MemoryStack.stackPush().use { specStack ->
                        val specEntry = VkSpecializationMapEntry.calloc(1, specStack).constantID(0).offset(0).size(4)
                        val specInfo = VkSpecializationInfo.calloc(specStack).pMapEntries(specEntry)
                            .pData(specStack.malloc(4).putInt(0, spec))
                        val pipeOut = LongArray(1)
                        if (isRayGen) {
                            val stages = VkPipelineShaderStageCreateInfo.calloc(1, specStack)
                            stages[0].sType(VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                                .stage(KHRRayTracingPipeline.VK_SHADER_STAGE_RAYGEN_BIT_KHR)
                                .module(shaderModule).pName(specStack.ASCII("main")).pSpecializationInfo(specInfo)
                            val groups = VkRayTracingShaderGroupCreateInfoKHR.calloc(1, specStack)
                            groups[0].sType(KHRRayTracingPipeline.VK_STRUCTURE_TYPE_RAY_TRACING_SHADER_GROUP_CREATE_INFO_KHR)
                                .type(KHRRayTracingPipeline.VK_RAY_TRACING_SHADER_GROUP_TYPE_GENERAL_KHR)
                                .generalShader(0)
                                .closestHitShader(KHRRayTracingPipeline.VK_SHADER_UNUSED_KHR)
                                .anyHitShader(KHRRayTracingPipeline.VK_SHADER_UNUSED_KHR)
                                .intersectionShader(KHRRayTracingPipeline.VK_SHADER_UNUSED_KHR)
                            val rtInfo = VkRayTracingPipelineCreateInfoKHR.calloc(1, specStack)
                            rtInfo[0].sType(KHRRayTracingPipeline.VK_STRUCTURE_TYPE_RAY_TRACING_PIPELINE_CREATE_INFO_KHR)
                                .pStages(stages).pGroups(groups).maxPipelineRayRecursionDepth(0)
                                .layout(pipelineLayout)
                                .flags(KHRPipelineExecutableProperties.VK_PIPELINE_CREATE_CAPTURE_STATISTICS_BIT_KHR)
                            assertEquals(
                                VK_SUCCESS,
                                KHRRayTracingPipeline.vkCreateRayTracingPipelinesKHR(device, 0L, 0L, rtInfo, null, pipeOut),
                            )
                        } else {
                            val createInfo = VkComputePipelineCreateInfo.calloc(1, specStack)
                            createInfo[0].sType(VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO)
                                .layout(pipelineLayout)
                                .flags(KHRPipelineExecutableProperties.VK_PIPELINE_CREATE_CAPTURE_STATISTICS_BIT_KHR)
                            createInfo[0].stage().sType(VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                                .stage(VK_SHADER_STAGE_COMPUTE_BIT).module(shaderModule)
                                .pName(specStack.ASCII("main")).pSpecializationInfo(specInfo)
                            assertEquals(VK_SUCCESS, vkCreateComputePipelines(device, 0L, createInfo, null, pipeOut))
                        }
                        val pipe = pipeOut[0]
                        cleanup.addFirst { vkDestroyPipeline(device, pipe, null) }

                        val info = VkPipelineInfoKHR.calloc(specStack)
                            .sType(KHRPipelineExecutableProperties.VK_STRUCTURE_TYPE_PIPELINE_INFO_KHR).pipeline(pipe)
                        val execCount = specStack.mallocInt(1)
                        KHRPipelineExecutableProperties.vkGetPipelineExecutablePropertiesKHR(device, info, execCount, null)
                        for (e in 0..<execCount[0]) {
                            val exec = VkPipelineExecutableInfoKHR.calloc(specStack)
                                .sType(KHRPipelineExecutableProperties.VK_STRUCTURE_TYPE_PIPELINE_EXECUTABLE_INFO_KHR)
                                .pipeline(pipe).executableIndex(e)
                            val statCount = specStack.mallocInt(1)
                            KHRPipelineExecutableProperties.vkGetPipelineExecutableStatisticsKHR(device, exec, statCount, null)
                            val stats = VkPipelineExecutableStatisticKHR.calloc(statCount[0], specStack)
                            stats.forEach { it.sType(KHRPipelineExecutableProperties.VK_STRUCTURE_TYPE_PIPELINE_EXECUTABLE_STATISTIC_KHR) }
                            KHRPipelineExecutableProperties.vkGetPipelineExecutableStatisticsKHR(device, exec, statCount, stats)
                            val text = stats.joinToString(", ") { s ->
                                val v = when (s.format()) {
                                    KHRPipelineExecutableProperties.VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_BOOL32_KHR -> s.value().b32().toString()
                                    KHRPipelineExecutableProperties.VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_INT64_KHR -> s.value().i64().toString()
                                    KHRPipelineExecutableProperties.VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_UINT64_KHR -> s.value().u64().toString()
                                    else -> s.value().f64().toString()
                                }
                                "${s.nameString()}=$v"
                            }
                            println("PIPE_STATS shader=$name spec=$spec exec=$e: $text")
                        }
                    }
                }
            }
        } finally {
            cleanup.forEach { it() }
        }
    }
}
