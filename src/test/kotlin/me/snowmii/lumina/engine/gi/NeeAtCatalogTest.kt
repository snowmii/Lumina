package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.engine.geometry.FeatureMaterial
import me.snowmii.lumina.engine.TracerTextureArray
import me.snowmii.lumina.engine.accel.SectionAccelArrays
import me.snowmii.lumina.engine.geometry.DirectFeatureSink
import me.snowmii.lumina.engine.geometry.DirectFeatureStream
import me.snowmii.lumina.engine.geometry.GpuPoseStream
import me.snowmii.lumina.engine.geometry.TriangleRecord
import net.minecraft.core.SectionPos
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.VulkanMemory
import org.junit.Assume.assumeTrue
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_OPACITY_MICROMAP_FEATURES_EXT
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ACCELERATION_STRUCTURE_FEATURES_KHR
import org.lwjgl.vulkan.KHRPipelineExecutableProperties
import org.lwjgl.vulkan.KHRRayQuery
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
import org.lwjgl.vulkan.VK13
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
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan13Features
import org.lwjgl.vulkan.VkPipelineExecutableInfoKHR
import org.lwjgl.vulkan.VkPipelineExecutableStatisticKHR
import org.lwjgl.vulkan.VkPipelineInfoKHR
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo
import org.lwjgl.vulkan.VkPushConstantRange
import org.lwjgl.vulkan.VkQueueFamilyProperties
import org.lwjgl.vulkan.VkShaderModuleCreateInfo
import org.lwjgl.vulkan.VkSpecializationInfo
import org.lwjgl.vulkan.VkSpecializationMapEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NeeAtCatalogTest {
    private companion object {
        val PATH_WAVE_STEPS = listOf(
            "camera", "primary", "walk", "reflection", "indirect", "reflection_guide", "resolve", "specular_motion",
        )
    }

    private fun triangle(emission: Float = 1f): IntArray {
        val attrs = IntArray(TriangleRecord.UINTS)
        TriangleRecord.write(attrs, 0, TriangleRecord.LAYER_SOLID,
            0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 1f, emissionLevel = emission)
        return sectionNeeAtTriangles(SectionAccelArrays(
            floatArrayOf(0f, 0f, 0.5f, 1f, 0f, 0.5f, 0f, 1f, 0.5f), attrs, 1, 0))
    }

    @Test
    fun onlyEmissiveTrianglesBecomeLights() {
        assertTrue(triangle(-0.5f).isNotEmpty())
        assertTrue(triangle(0f).isEmpty())
    }

    @Test
    fun catalogKeepsLargeWorldCoordinatesAsIntegersAndFindsNegativeCells() {
        val catalog = NeeAtCatalog.build { consume -> consume(-1_000_001, -4, 1_000_001, triangle()) }
        assertEquals(NeeAtCatalog.DISTANT_LIGHTS + 1, catalog.lightCount)
        assertTrue(0 in lights(catalog, -16_000_016, -64, 16_000_016))
    }

    @Test
    fun offsetTrianglesAreListedUnderEveryBlockTheyReach() {
        val attrs = IntArray(TriangleRecord.UINTS)
        TriangleRecord.write(attrs, 0, TriangleRecord.LAYER_CUTOUT,
            0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 1f, emissionLevel = 1f)
        val triangles = sectionNeeAtTriangles(SectionAccelArrays(
            floatArrayOf(0.4f, 0f, 0.5f, 1.3f, 0f, 0.5f, 0.4f, 1f, 0.5f), attrs, 1, 0))
        val catalog = NeeAtCatalog.build { consume -> consume(0, 0, 0, triangles) }
        assertEquals(1, catalog.words[NeeAtCatalog.CUTOUT_WORD])
        assertTrue(0 in lights(catalog, 0, 0, 0))
        assertTrue(0 in lights(catalog, 1, 0, 0))
    }

    private fun lights(catalog: NeeAtCatalog, x: Int, y: Int, z: Int): List<Int> {
        val heads = catalog.triangleCount * NeeAtCatalog.TRIANGLE_WORDS
        val entries = heads + catalog.hashSize
        val found = ArrayList<Int>()
        var link = catalog.words[heads + (NeeAtCatalog.hash(x, y, z) and (catalog.hashSize - 1))]
        while (link != 0) {
            found += catalog.words[entries + (link - 1) * 2] - 1
            link = catalog.words[entries + (link - 1) * 2 + 1]
        }
        return found
    }

    @Test
    fun everyTriangleRemainsReachableWhenHashBucketsCollide() {
        val source = triangle()
        val catalog = NeeAtCatalog.build { consume ->
            for (x in -40..<40) consume(x, 0, 0, source)
        }
        for (x in -40..<40) assertTrue(x + 40 in lights(catalog, x * 16, 0, 0), "section $x")
    }

    @Test
    fun rebuildRemapsSurvivingLightsAndDropsRemovedOnes() {
        val source = triangle()
        val before = NeeAtCatalog.build { consume -> for (x in 0..<3) consume(x, 0, 0, source) }
        val after = NeeAtCatalog.build { consume -> consume(2, 0, 0, source); consume(0, 0, 0, source) }
        val remap = NeeAtCatalog.remap(before, after)
        val d = NeeAtCatalog.DISTANT_LIGHTS
        assertEquals(listOf(d + 1, NeeAtCatalog.NO_LIGHT, d), remap.oldToNew.toList())
        assertEquals(listOf(2, 0), remap.newToOld.toList())
    }

    @Test
    fun rebuiltSectionDropsBakedReuseWhenRadianceInputsChange() {
        val attrsA = IntArray(TriangleRecord.UINTS)
        TriangleRecord.write(attrsA, 0, TriangleRecord.LAYER_SOLID,
            0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 1f, emissionLevel = 1f, tintR = 1f, tintG = 1f, tintB = 1f)
        val attrsB = IntArray(TriangleRecord.UINTS)
        TriangleRecord.write(attrsB, 0, TriangleRecord.LAYER_SOLID,
            0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 1f, emissionLevel = 1f, tintR = 0f, tintG = 1f, tintB = 0f)
        val verts = floatArrayOf(0f, 0f, 0.5f, 1f, 0f, 0.5f, 0f, 1f, 0.5f)
        val before = NeeAtCatalog.build { consume -> consume(0, 0, 0, sectionNeeAtTriangles(SectionAccelArrays(verts, attrsA, 1, 0))) }
        val after = NeeAtCatalog.build { consume -> consume(0, 0, 0, sectionNeeAtTriangles(SectionAccelArrays(verts, attrsB, 1, 0))) }
        val remap = NeeAtCatalog.remap(before, after)
        assertEquals(listOf(NeeAtCatalog.DISTANT_LIGHTS), remap.oldToNew.toList())
        assertEquals(listOf(NeeAtCatalog.NO_LIGHT), remap.newToOld.toList())
    }

    @Test
    fun rebuiltWorkspacePublishesOnlyItsLiveWords() {
        val source = triangle()
        val firstSlot = NeeAtCatalog.Workspace()
        val secondSlot = NeeAtCatalog.Workspace()
        NeeAtCatalog.build(firstSlot) { consume -> for (x in 0..<80) consume(x, 0, 0, source) }
        val active = NeeAtCatalog.build(secondSlot) { consume -> consume(5, 0, 0, source) }
        val expected = NeeAtCatalog.build { consume -> consume(2, 0, 0, source) }
        val rebuilt = NeeAtCatalog.build(firstSlot) { consume -> consume(2, 0, 0, source) }
        assertEquals(expected.wordCount, rebuilt.wordCount)
        assertTrue(rebuilt.sameWords(expected))
        assertTrue(0 in lights(rebuilt, 32, 0, 0))
        assertTrue(0 in lights(active, 80, 0, 0))
        assertEquals(NeeAtCatalog.NO_LIGHT, NeeAtCatalog.remap(active, rebuilt, firstSlot).oldToNew.single())
    }

    @Test
    fun dynamicEmitterCatalogCapturesEmissiveFeaturesIntoSpatialHash() {
        val origin = SectionPos.asLong(2, 0, -1)
        val stream = DirectFeatureStream().apply { begin(origin) }
        val poses = GpuPoseStream()
        val sink = DirectFeatureSink()
        sink.beginOwner(stream, stream.originX, stream.originY, stream.originZ, poses)
        val lit = sink.select(FeatureMaterial(7, true), emissionLevel = 1f)
        lit.addVertex(0.2f, 0.2f, 0.5f).setColor(-1).setUv(0f, 0f)
        lit.addVertex(0.8f, 0.2f, 0.5f).setColor(-1).setUv(1f, 0f)
        lit.addVertex(0.8f, 0.8f, 0.5f).setColor(-1).setUv(1f, 1f)
        lit.addVertex(0.2f, 0.8f, 0.5f).setColor(-1).setUv(0f, 1f)
        val dark = sink.select(FeatureMaterial(7, false), emissionLevel = 0f)
        dark.addVertex(2.2f, 0.2f, 0.5f).setColor(-1).setUv(0f, 0f)
        dark.addVertex(2.8f, 0.2f, 0.5f).setColor(-1).setUv(1f, 0f)
        dark.addVertex(2.8f, 0.8f, 0.5f).setColor(-1).setUv(1f, 1f)
        dark.addVertex(2.2f, 0.8f, 0.5f).setColor(-1).setUv(0f, 1f)
        val display = sink.select(FeatureMaterial(7, false, directRadiance = true), emissionLevel = 1f)
        display.addVertex(4.2f, 0.2f, 0.5f).setColor(-1).setUv(0f, 0f)
        display.addVertex(4.8f, 0.2f, 0.5f).setColor(-1).setUv(1f, 0f)
        display.addVertex(4.8f, 0.8f, 0.5f).setColor(-1).setUv(1f, 1f)
        display.addVertex(4.2f, 0.8f, 0.5f).setColor(-1).setUv(0f, 1f)
        sink.endOwner()

        val dynamic = DynamicNeeAtCatalog()
        dynamic.capture(stream, poses, origin)
        assertEquals(2, dynamic.triangleCount)
        assertEquals(NeeAtCatalog.FEATURE_TEX_FLAG or 7, dynamic.triangleWords[24])
        val found = ArrayList<Int>()
        var link = dynamic.hashWords[NeeAtCatalog.hash(32, 0, -16) and (dynamic.hashSize - 1)]
        while (link != 0) {
            found += dynamic.hashWords[dynamic.hashSize + (link - 1) * 2] - 1
            link = dynamic.hashWords[dynamic.hashSize + (link - 1) * 2 + 1]
        }
        assertEquals(setOf(0, 1), found.toSet())
    }

    @Test
    fun takerPipelineRegisterPressure() {
        assumeTrue(System.getenv("LUMINA_TEST_VULKAN") == "1")
        val cleanup = ArrayDeque<() -> Unit>()
        try {
            MemoryStack.stackPush().use { stack ->
                val app = VkApplicationInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_APPLICATION_INFO)
                    .apiVersion(VK13.VK_API_VERSION_1_3)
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
                val features13 = VkPhysicalDeviceVulkan13Features.calloc(stack)
                    .sType(VK13.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES)
                    .synchronization2(true).pNext(features12.address())
                val accelerationFeature = VkPhysicalDeviceAccelerationStructureFeaturesKHR.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ACCELERATION_STRUCTURE_FEATURES_KHR)
                    .accelerationStructure(true).pNext(features13.address())
                val rayFeature = VkPhysicalDeviceRayQueryFeaturesKHR.calloc(stack)
                    .sType(KHRRayQuery.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_RAY_QUERY_FEATURES_KHR)
                    .rayQuery(true).pNext(accelerationFeature.address())
                val micromapFeature = VkPhysicalDeviceOpacityMicromapFeaturesEXT.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_OPACITY_MICROMAP_FEATURES_EXT)
                    .micromap(true).pNext(rayFeature.address())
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
                val textureArray = TracerTextureArray(context, bindings.size)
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
                        .descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT)
                }
                val handle = stack.mallocLong(1)
                val setLayoutInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO).pBindings(layoutBindings)
                assertEquals(VK_SUCCESS, vkCreateDescriptorSetLayout(device, setLayoutInfo, null, handle))
                val setLayout = handle[0]
                cleanup.addFirst { vkDestroyDescriptorSetLayout(device, setLayout, null) }

                val pushRange = VkPushConstantRange.calloc(1, stack)
                pushRange[0].stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(4)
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
                    val takerSpecs = listOf(0, 1, 2, 3, 513, 515, 1025, 1027, 3073, 3075)
                    PATH_WAVE_STEPS.map { "path_$it" }.map { name ->
                        val bytes = javaClass.classLoader.getResourceAsStream("assets/lumina/shaders/$name.spv")!!.readAllBytes()
                        Triple(name, bytes, takerSpecs)
                    }
                }
                for ((name, bytes, testSpecs) in shaders) {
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
                        val createInfo = VkComputePipelineCreateInfo.calloc(1, specStack)
                        createInfo[0].sType(VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO)
                            .layout(pipelineLayout)
                            .flags(KHRPipelineExecutableProperties.VK_PIPELINE_CREATE_CAPTURE_STATISTICS_BIT_KHR)
                        createInfo[0].stage().sType(VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                            .stage(VK_SHADER_STAGE_COMPUTE_BIT).module(shaderModule)
                            .pName(specStack.ASCII("main")).pSpecializationInfo(specInfo)
                        val pipeOut = LongArray(1)
                        assertEquals(VK_SUCCESS, vkCreateComputePipelines(device, 0L, createInfo, null, pipeOut))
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
