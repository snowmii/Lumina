package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.HardwareRayPipeline
import me.snowmii.lumina.engine.StorageBufferBinding
import me.snowmii.lumina.engine.geometry.GeometryStore
import me.snowmii.lumina.engine.geometry.PackedTrianglesBuilder
import me.snowmii.lumina.engine.gi.PathTraceLayout
import me.snowmii.lumina.engine.gi.RrDisocclusionVulkanChecks
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.VulkanAlignments
import me.snowmii.lumina.vk.VulkanContext
import net.minecraft.core.SectionPos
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
import org.lwjgl.vulkan.VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT
import org.lwjgl.vulkan.VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT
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
import kotlin.collections.ArrayList
import kotlin.collections.List
import kotlin.collections.emptyList
import kotlin.collections.emptySet
import kotlin.collections.filterNot
import kotlin.collections.first
import kotlin.collections.forEach
import kotlin.collections.isNotEmpty
import kotlin.collections.joinToString
import kotlin.collections.listOf
import kotlin.collections.map
import kotlin.collections.mapOf
import kotlin.collections.plusAssign
import kotlin.collections.setOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LazyOnDemandBlasVulkanTest {
    @Test
    fun visibleProxyRequestsARealBlas() {
        assumeTrue(System.getenv("LUMINA_TEST_VULKAN") == "1")
        withVulkan { context, discard, withPending ->
            checkProxyRealization(context, withPending)
            RrDisocclusionVulkanChecks.runWithInputs(context, discard, withPending)
        }
    }

    private fun checkProxyRealization(context: VulkanContext, withPending: (() -> Unit) -> Unit) {
        val visible = SectionIdentity(SectionPos.asLong(0, 0, 0), 1)
        val occluded = SectionIdentity(SectionPos.asLong(0, 0, -1), 2)
        val device = context.requireVkDevice()
        val cleanup = ArrayDeque<() -> Unit>()
        try {
            val inputs = RrDisocclusionVulkanChecks.RasterInputs(context, cleanup)
            inputs.initialize(1f)
            val materialAtlas = inputs.diffuseArrayView()
            val textures = (5 until 29).filterNot { it in setOf(5, 7, PathTraceLayout.PROXY_REQUEST_BINDING, 28) }
                .map { if (it == 10) materialAtlas else inputs.diffuse }
            val distance = DeviceBuffer.create(device, context.requireVkPhysicalDevice(), Float.SIZE_BYTES.toLong(),
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, false)
            cleanup.addFirst { distance.destroy(device) }
            HardwareRayPipeline(context, "lazy_on_demand_blas_test.spv", 29, 5, 7,
                setOf(PathTraceLayout.PROXY_REQUEST_BINDING, 28), emptySet()).use { pipeline ->
                SceneAcceleration(context).use { scene ->
                    fun update(proxies: List<SectionIdentity>, builds: List<SectionBuildPacket> = emptyList(), anchorX: Int = 0) {
                        scene.beginFrame()
                        val command = context.allocateRecordingCommandBuffer()
                        assertTrue(scene.sync(builds, emptyList(), anchorX, 0, 0, 4, command, proxies))
                        scene.markTransactionEnqueued(context.enqueueOnEngineEncoder(command))
                        scene.commitUploads()
                    }

                    fun trace(anchorX: Int = 0) = requireNotNull(scene.pinCommittedScene()).use { pin ->
                        val command = context.allocateRecordingCommandBuffer()
                        pin.clearProxyRequests(command)
                        pipeline.updateFrameBindings(inputs.diffuse, inputs.diffuse, inputs.depth,
                            tlas = scene.tlasHandle(),
                            geometryTable = scene.geometryTableHandle(),
                            geometryTableOffset = scene.geometryTableOffset(),
                            geometryTableSize = scene.geometryTableSize(),
                            extraTextures = textures,
                            extraStorageBuffers = mapOf(
                                PathTraceLayout.PROXY_REQUEST_BINDING to StorageBufferBinding(
                                    pin.proxyRequestBufferHandle, 0, pin.proxyRequestSizeBytes),
                                28 to StorageBufferBinding(distance.handle()),
                            ))
                        pipeline.dispatchGroups(command, 1, 1, anchorX)
                        pin.recordProxyReadback(command)
                        MemoryStack.stackPush().use { stack ->
                            val barrier = VkMemoryBarrier.calloc(1, stack)
                            barrier[0].sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER)
                                .srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT).dstAccessMask(VK_ACCESS_HOST_READ_BIT)
                            vkCmdPipelineBarrier(command, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                                VK_PIPELINE_STAGE_HOST_BIT, 0, barrier, null, null)
                        }
                        pin.markSubmitted(context.enqueueOnEngineEncoder(command))
                    }

                    fun hitDistance() = MemoryStack.stackPush().use { stack ->
                        val host = stack.malloc(Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
                        distance.read(device, host)
                        host.getFloat(0)
                    }

                    val packed = PackedTrianglesBuilder(1).apply {
                        appendTri(floatArrayOf(0f, 0f, 8f, 12f, 0f, 8f, 0f, 12f, 8f),
                            floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f), FloatArray(9) { 1f },
                            0, 1, 2, true, false, 0f, 0, false)
                    }.buildHw()
                    val arrays = packHwSectionAccel(packed)
                    val prepared = prepareBlas(arrays)
                    val sizing = BlasSizer.querySizing(prepared.geometryCounts, prepared.opaqueTriCount)
                    val packet = SectionBuildPacket(visible.key, GeometryStore.epoch(), 0, 0, 0,
                        arrays, prepared, 1, 1, sizing = sizing,
                        cost = BlasSizer.computeCost(prepared, arrays.attrs.size, sizing), incarnation = visible.incarnation)

                    update(listOf(occluded, visible))
                    withPending {
                        trace()
                        assertTrue(scene.pollRequestedSections().isEmpty())
                        update(emptyList(), listOf(packet))
                    }
                    assertEquals(listOf(visible), scene.pollRequestedSections())
                    assertEquals(-1f, hitDistance())
                    assertEquals(listOf(packet), scene.takeRebuiltPackets())
                    trace()
                    assertEquals(12f, hitDistance(), 0.001f)
                    assertEquals(listOf(visible), scene.pollRequestedSections())
                    update(emptyList(), anchorX = 1)
                    trace(anchorX = 1)
                    assertEquals(12f, hitDistance(), 0.001f)
                    assertEquals(listOf(visible), scene.pollRequestedSections())
                }
            }
        } finally {
            cleanup.forEach { it() }
        }
    }

    private fun withVulkan(
        verify: (VulkanContext, (VkCommandBuffer) -> Unit, (() -> Unit) -> Unit) -> Unit,
    ) {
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
                        stack.UTF8("VK_KHR_deferred_host_operations"), stack.UTF8("VK_KHR_ray_query")))
                assertEquals(VK_SUCCESS, vkCreateDevice(physical, deviceInfo, null, pointer))
                val device = VkDevice(pointer[0], physical, deviceInfo)
                cleanup.addFirst { vkDestroyDevice(device, null) }
                vkGetDeviceQueue(device, family, 0, pointer)
                val queue = VkQueue(pointer[0], device)
                BlasSizer.setContext(device, physical, VulkanAlignments.query(device, physical))
                cleanup.addFirst { BlasSizer.clear() }
                val poolInfo = VkCommandPoolCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
                    .queueFamilyIndex(family).flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                assertEquals(VK_SUCCESS, vkCreateCommandPool(device, poolInfo, null, handle))
                val pool = handle[0]
                cleanup.addFirst { vkDestroyCommandPool(device, pool, null) }
                val allocate = VkCommandBufferAllocateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                    .commandPool(pool).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1)
                var deferCompletion = false
                val commands = ArrayList<VkCommandBuffer>()
                val completions = ArrayDeque<Runnable>()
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
                        if (!deferCompletion) finish()
                    },
                )
                verify(context, { vkFreeCommandBuffers(device, pool, it) }) { body ->
                    deferCompletion = true
                    try {
                        body()
                    } finally {
                        deferCompletion = false
                        finish()
                    }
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
