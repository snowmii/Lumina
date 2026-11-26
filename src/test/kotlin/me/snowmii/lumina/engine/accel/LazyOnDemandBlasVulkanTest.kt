package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.HardwareRayPipeline
import me.snowmii.lumina.engine.StorageBufferBinding
import me.snowmii.lumina.engine.geometry.PackedTrianglesBuilder
import me.snowmii.lumina.engine.gi.PathTraceLayout
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.VulkanMemory
import net.minecraft.core.SectionPos
import net.minecraft.world.phys.Vec3
import org.junit.Assume.assumeTrue
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.EXTDebugUtils
import org.lwjgl.vulkan.EXTValidationFeatures
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ACCELERATION_STRUCTURE_FEATURES_KHR
import org.lwjgl.vulkan.KHRRayQuery
import org.lwjgl.vulkan.VK10.VK_ACCESS_HOST_READ_BIT
import org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_WRITE_BIT
import org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
import org.lwjgl.vulkan.VK10.VK_COMMAND_BUFFER_LEVEL_PRIMARY
import org.lwjgl.vulkan.VK10.VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT
import org.lwjgl.vulkan.VK10.VK_FALSE
import org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
import org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_HOST_BIT
import org.lwjgl.vulkan.VK10.VK_QUEUE_COMPUTE_BIT
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_APPLICATION_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_SUBMIT_INFO
import org.lwjgl.vulkan.VK10.VK_SUCCESS
import org.lwjgl.vulkan.VK10.vkAllocateCommandBuffers
import org.lwjgl.vulkan.VK10.vkBeginCommandBuffer
import org.lwjgl.vulkan.VK10.vkCmdPipelineBarrier
import org.lwjgl.vulkan.VK10.vkCreateCommandPool
import org.lwjgl.vulkan.VK10.vkCreateDevice
import org.lwjgl.vulkan.VK10.vkCreateInstance
import org.lwjgl.vulkan.VK10.vkDestroyCommandPool
import org.lwjgl.vulkan.VK10.vkDestroyDevice
import org.lwjgl.vulkan.VK10.vkDestroyInstance
import org.lwjgl.vulkan.VK10.vkEndCommandBuffer
import org.lwjgl.vulkan.VK10.vkEnumeratePhysicalDevices
import org.lwjgl.vulkan.VK10.vkFreeCommandBuffers
import org.lwjgl.vulkan.VK10.vkGetDeviceQueue
import org.lwjgl.vulkan.VK10.vkGetPhysicalDeviceQueueFamilyProperties
import org.lwjgl.vulkan.VK10.vkQueueSubmit
import org.lwjgl.vulkan.VK10.vkQueueWaitIdle
import org.lwjgl.vulkan.VK11
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VK13
import org.lwjgl.vulkan.VkApplicationInfo
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo
import org.lwjgl.vulkan.VkCommandBufferBeginInfo
import org.lwjgl.vulkan.VkCommandPoolCreateInfo
import org.lwjgl.vulkan.VkDebugUtilsMessengerCallbackDataEXT
import org.lwjgl.vulkan.VkDebugUtilsMessengerCallbackEXT
import org.lwjgl.vulkan.VkDebugUtilsMessengerCreateInfoEXT
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkDeviceCreateInfo
import org.lwjgl.vulkan.VkDeviceQueueCreateInfo
import org.lwjgl.vulkan.VkInstance
import org.lwjgl.vulkan.VkInstanceCreateInfo
import org.lwjgl.vulkan.VkMemoryBarrier
import org.lwjgl.vulkan.VkPhysicalDevice
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructureFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2
import org.lwjgl.vulkan.VkPhysicalDeviceRayQueryFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan13Features
import org.lwjgl.vulkan.VkQueue
import org.lwjgl.vulkan.VkQueueFamilyProperties
import org.lwjgl.vulkan.VkSubmitInfo
import org.lwjgl.vulkan.VkValidationFeaturesEXT
import java.nio.ByteOrder
import java.util.Collections
import kotlin.collections.ArrayDeque
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LazyOnDemandBlasVulkanTest {
    @Test
    fun visibleProxyRequestsARealBlas() {
        assumeTrue(System.getenv("LUMINA_TEST_VULKAN") == "1")
        withVulkan(::checkProxyRealization)
    }

    private fun checkProxyRealization(context: VulkanContext, holdCompletions: (Boolean) -> Unit) {
        val visible = SectionPos.asLong(0, 0, 0)
        val occluded = SectionPos.asLong(0, 0, -1)
        val device = context.requireVkDevice()
        val cleanup = ArrayDeque<() -> Unit>()
        try {
            val inputs = RasterInputs(context, cleanup)
            inputs.initialize()
            val materialAtlas = inputs.diffuseArrayView()
            val textures = (5 until 29).filterNot { it in setOf(5, 7, PathTraceLayout.PROXY_REQUEST_BINDING, 28) }
                .map { if (it == 10) materialAtlas else inputs.diffuse }
            val resultBytes = 3 * 4 * Float.SIZE_BYTES
            val distance = DeviceBuffer.createHostVisible(device, resultBytes.toLong(),
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
            cleanup.addFirst { distance.close() }
            HardwareRayPipeline(context, "lazy_on_demand_blas_test.spv", 29, 5, 7,
                setOf(PathTraceLayout.PROXY_REQUEST_BINDING, 28), emptySet(), setOf(3)).use { pipeline ->
                TerrainGpu(context).use { gpu ->
                    val sections = TerrainSections()
                    sections.refresh(occluded, onlyAir = false)
                    sections.refresh(visible, onlyAir = false)

                    fun frame(anchorX: Int = 0): StationaryWorldAnchor {
                        val anchor = StationaryWorldAnchor.at(anchorX * SectionPos.SECTION_SIZE.toDouble(), 0.0, 0.0)
                        gpu.beginFrame(sections)
                        sections.acceptResults()
                        assertTrue(gpu.update(sections, anchor, Vec3.ZERO))
                        return anchor
                    }

                    fun trace(anchor: StationaryWorldAnchor, anchorX: Int = 0) = requireNotNull(gpu.bindings(anchor)).use { bindings ->
                        val command = context.allocateRecordingCommandBuffer()
                        bindings.clearProxyRequests(command)
                        pipeline.updateFrameBindings(inputs.diffuse, inputs.diffuse, inputs.depth,
                            tlas = bindings.tlasHandle,
                            geometryTable = bindings.geometryTableHandle,
                            geometryTableOffset = bindings.geometryTableOffset,
                            geometryTableSize = bindings.geometryTableSize,
                            extraTextures = textures,
                            extraStorageBuffers = mapOf(
                                PathTraceLayout.PROXY_REQUEST_BINDING to StorageBufferBinding(
                                    bindings.proxyRequestBufferHandle, 0, bindings.proxyRequestSizeBytes),
                                28 to StorageBufferBinding(distance.handle()),
                            ))
                        pipeline.dispatchGroups(command, 1, 1, anchorX)
                        bindings.recordProxyReadback(command)
                        MemoryStack.stackPush().use { stack ->
                            val barrier = VkMemoryBarrier.calloc(1, stack)
                            barrier[0].sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER)
                                .srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT).dstAccessMask(VK_ACCESS_HOST_READ_BIT)
                            vkCmdPipelineBarrier(command, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                                VK_PIPELINE_STAGE_HOST_BIT, 0, barrier, null, null)
                        }
                        bindings.markSubmitted(context.enqueueOnEngineEncoder(command))
                    }

                    fun hits() = MemoryStack.stackPush().use { stack ->
                        val host = stack.malloc(resultBytes).order(ByteOrder.nativeOrder())
                        distance.read(host)
                        FloatArray(resultBytes / Float.SIZE_BYTES) { host.getFloat(it * Float.SIZE_BYTES) }
                    }

                    fun checkHits() {
                        val expected = floatArrayOf(12f, 2f / 3f, 1f / 3f, 2f,
                            12f, 1f / 3f, 2f / 3f, 2f, 12f, 1f / 3f, 2f / 3f, 4f)
                        hits().forEachIndexed { i, value -> assertEquals(expected[i], value, 0.001f, "Hit component $i") }
                    }

                    val packed = PackedTrianglesBuilder(4).apply {
                        val uv = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
                        val colors = FloatArray(12) { 1f }
                        appendQuad(floatArrayOf(0f, 0f, 8f, 6f, 0f, 8f, 6f, 6f, 8f, 0f, 6f, 8f), uv, colors,
                            true, false, 2f, 0, false, false, 0, 0)
                        appendQuad(floatArrayOf(8f, 0f, 8f, 14f, 0f, 8f, 14f, 6f, 8f, 8f, 6f, 8f), uv, colors,
                            false, false, 4f, 0, true, false, 0, 0)
                    }.buildHw()

                    trace(frame())
                    assertTrue(hits().all { it == -1f })
                    frame()
                    assertEquals(SectionState.REQUESTED, sections.sectionState(visible))
                    assertEquals(SectionState.PROXY, sections.sectionState(occluded))
                    sections.post(MeshResult(visible, requireNotNull(sections.section(visible)).request,
                        packSectionBuild(visible, packed)))
                    holdCompletions(true)
                    val visibleAnchor = frame()
                    assertEquals(SectionState.BUILT, sections.sectionState(visible))
                    val waiting = requireNotNull(sections.section(occluded))
                    sections.requestHit(waiting.slot, sections.sceneRevision)
                    sections.post(MeshResult(occluded, waiting.request, packSectionBuild(occluded, packed)))
                    frame()
                    assertEquals(SectionState.REQUESTED, waiting.state)
                    holdCompletions(false)
                    trace(visibleAnchor)
                    checkHits()
                    trace(frame(anchorX = 1), anchorX = 1)
                    checkHits()
                    assertEquals(SectionState.BUILT, waiting.state)
                    sections.refresh(visible, onlyAir = true)
                    sections.refresh(occluded, onlyAir = true)
                    trace(frame())
                    assertTrue(hits().all { it == -1f })
                }
            }
        } finally {
            cleanup.forEach { it() }
        }
    }

    private fun withVulkan(verify: (VulkanContext, holdCompletions: (Boolean) -> Unit) -> Unit) {
        val errors = Collections.synchronizedList(ArrayList<String>())
        val cleanup = ArrayDeque<() -> Unit>()
        val callback = VkDebugUtilsMessengerCallbackEXT.create { _, _, data, _ ->
            val message = VkDebugUtilsMessengerCallbackDataEXT.create(data).pMessageString()
            errors += message
            System.err.println(message)
            VK_FALSE
        }
        MemoryStack.stackPush().use { stack ->
            try {
                val debug = VkDebugUtilsMessengerCreateInfoEXT.calloc(stack)
                    .sType(EXTDebugUtils.VK_STRUCTURE_TYPE_DEBUG_UTILS_MESSENGER_CREATE_INFO_EXT)
                    .messageSeverity(EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT)
                    .messageType(EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT or
                        EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT)
                    .pfnUserCallback(callback)
                val validation = VkValidationFeaturesEXT.calloc(stack)
                    .sType(EXTValidationFeatures.VK_STRUCTURE_TYPE_VALIDATION_FEATURES_EXT)
                    .pEnabledValidationFeatures(stack.ints(
                        EXTValidationFeatures.VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT))
                    .pNext(debug.address())
                val app = VkApplicationInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_APPLICATION_INFO)
                    .apiVersion(VK13.VK_API_VERSION_1_3)
                val instanceInfo = VkInstanceCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO)
                    .pApplicationInfo(app).pNext(validation.address())
                    .ppEnabledLayerNames(stack.pointers(stack.UTF8("VK_LAYER_KHRONOS_validation")))
                    .ppEnabledExtensionNames(stack.pointers(stack.UTF8("VK_EXT_debug_utils")))
                val pointer = stack.mallocPointer(1)
                val handle = stack.mallocLong(1)
                assertEquals(VK_SUCCESS, vkCreateInstance(instanceInfo, null, pointer))
                val instance = VkInstance(pointer[0], instanceInfo)
                cleanup.addFirst { vkDestroyInstance(instance, null) }
                assertEquals(VK_SUCCESS, EXTDebugUtils.vkCreateDebugUtilsMessengerEXT(instance, debug, null, handle))
                val messenger = handle[0]
                cleanup.addFirst { EXTDebugUtils.vkDestroyDebugUtilsMessengerEXT(instance, messenger, null) }
                val count = stack.mallocInt(1)
                assertEquals(VK_SUCCESS, vkEnumeratePhysicalDevices(instance, count, null))
                val physicals = stack.mallocPointer(count[0])
                assertEquals(VK_SUCCESS, vkEnumeratePhysicalDevices(instance, count, physicals))
                val rayQuery = VkPhysicalDeviceRayQueryFeaturesKHR.calloc(stack)
                    .sType(KHRRayQuery.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_RAY_QUERY_FEATURES_KHR)
                val acceleration = VkPhysicalDeviceAccelerationStructureFeaturesKHR.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ACCELERATION_STRUCTURE_FEATURES_KHR)
                    .pNext(rayQuery.address())
                val features = VkPhysicalDeviceFeatures2.calloc(stack)
                    .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2).pNext(acceleration.address())
                val physical = (0 until count[0]).map { VkPhysicalDevice(physicals[it], instance) }.first {
                    VK11.vkGetPhysicalDeviceFeatures2(it, features)
                    rayQuery.rayQuery() && acceleration.accelerationStructure()
                }
                vkGetPhysicalDeviceQueueFamilyProperties(physical, count, null)
                val families = VkQueueFamilyProperties.calloc(count[0], stack)
                vkGetPhysicalDeviceQueueFamilyProperties(physical, count, families)
                val family = (0 until count[0]).first { families[it].queueFlags() and VK_QUEUE_COMPUTE_BIT != 0 }
                val features12 = VkPhysicalDeviceVulkan12Features.calloc(stack)
                    .sType(VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES).bufferDeviceAddress(true)
                val features13 = VkPhysicalDeviceVulkan13Features.calloc(stack)
                    .sType(VK13.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES)
                    .synchronization2(true).maintenance4(true).pNext(features12.address())
                rayQuery.pNext(features13.address())
                val queues = VkDeviceQueueCreateInfo.calloc(1, stack)
                queues[0].sType(VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO).queueFamilyIndex(family)
                    .pQueuePriorities(stack.floats(1f))
                val deviceInfo = VkDeviceCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO)
                    .pEnabledFeatures(VkPhysicalDeviceFeatures.calloc(stack).shaderInt64(true))
                    .pNext(acceleration.address()).pQueueCreateInfos(queues)
                    .ppEnabledExtensionNames(stack.pointers(stack.UTF8("VK_KHR_acceleration_structure"),
                        stack.UTF8("VK_KHR_deferred_host_operations"), stack.UTF8("VK_KHR_ray_query"),
                        stack.UTF8("VK_KHR_push_descriptor")))
                assertEquals(VK_SUCCESS, vkCreateDevice(physical, deviceInfo, null, pointer))
                val device = VkDevice(pointer[0], physical, deviceInfo)
                cleanup.addFirst { vkDestroyDevice(device, null) }
                VulkanMemory.createAllocator(device)
                cleanup.addFirst { VulkanMemory.destroyAllocator(device) }
                vkGetDeviceQueue(device, family, 0, pointer)
                val queue = VkQueue(pointer[0], device)
                BlasSizer.setContext(device)
                cleanup.addFirst { BlasSizer.clear() }
                val poolInfo = VkCommandPoolCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
                    .queueFamilyIndex(family).flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                assertEquals(VK_SUCCESS, vkCreateCommandPool(device, poolInfo, null, handle))
                val pool = handle[0]
                cleanup.addFirst { vkDestroyCommandPool(device, pool, null) }
                val allocate = VkCommandBufferAllocateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                    .commandPool(pool).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1)
                val commands = ArrayList<VkCommandBuffer>()
                val completions = ArrayDeque<Runnable>()
                var holdCompletions = false
                fun finish() {
                    assertEquals(VK_SUCCESS, vkQueueWaitIdle(queue))
                    while (completions.isNotEmpty()) completions.removeFirst().run()
                    for (command in commands) vkFreeCommandBuffers(device, pool, command)
                    commands.clear()
                }
                cleanup.addFirst(::finish)
                val context = VulkanContext.fromCapturedDevice(
                    physical, device, queue.address(), family,
                    {
                        MemoryStack.stackPush().use { frame ->
                            assertEquals(VK_SUCCESS, vkAllocateCommandBuffers(device, allocate, pointer))
                            val command = VkCommandBuffer(pointer[0], device)
                            assertEquals(VK_SUCCESS, vkBeginCommandBuffer(command,
                                VkCommandBufferBeginInfo.calloc(frame).sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)))
                            command
                        }
                    },
                    { command ->
                        assertEquals(VK_SUCCESS, vkEndCommandBuffer(command))
                        MemoryStack.stackPush().use { frame ->
                            val submit = VkSubmitInfo.calloc(1, frame)
                            submit[0].sType(VK_STRUCTURE_TYPE_SUBMIT_INFO).pCommandBuffers(frame.pointers(command.address()))
                            assertEquals(VK_SUCCESS, vkQueueSubmit(queue, submit, 0L))
                        }
                        commands += command
                    },
                    {
                        completions.addLast(it)
                        if (!holdCompletions) finish()
                    },
                )
                verify(context) { hold ->
                    holdCompletions = hold
                    if (!hold) finish()
                }
            } finally {
                try {
                    cleanup.forEach { it() }
                } finally {
                    callback.free()
                }
            }
        }
        assertTrue(errors.isEmpty(), errors.joinToString("\n"))
    }
}
