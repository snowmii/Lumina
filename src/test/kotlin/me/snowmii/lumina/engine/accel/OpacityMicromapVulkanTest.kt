package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.vk.accel.fillTriangleGeometry
import me.snowmii.lumina.engine.material.AtlasAlphaMask
import me.snowmii.lumina.vk.accel.AccelerationStructure
import me.snowmii.lumina.vk.commands.barrierAfterTransfer
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.GpuBufferPool
import me.snowmii.lumina.vk.accel.OpacityMicromap
import me.snowmii.lumina.vk.memory.VulkanMemory
import me.snowmii.lumina.vk.accel.attachOpacityMicromap
import me.snowmii.lumina.vk.accel.buildOpacityMicromaps
import me.snowmii.lumina.vk.accel.queryMicromapSizing
import org.junit.Assume.assumeTrue
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.EXTDebugUtils
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_BUFFER_USAGE_MICROMAP_BUILD_INPUT_READ_ONLY_BIT_EXT
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_BUFFER_USAGE_MICROMAP_STORAGE_BIT_EXT
import org.lwjgl.vulkan.EXTOpacityMicromap.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_OPACITY_MICROMAP_FEATURES_EXT
import org.lwjgl.vulkan.EXTValidationFeatures
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_GEOMETRY_TYPE_INSTANCES_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_SIZES_INFO_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_INSTANCES_DATA_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ACCELERATION_STRUCTURE_FEATURES_KHR
import org.lwjgl.vulkan.KHRAccelerationStructure.vkCmdBuildAccelerationStructuresKHR
import org.lwjgl.vulkan.KHRAccelerationStructure.vkGetAccelerationStructureBuildSizesKHR
import org.lwjgl.vulkan.KHRRayQuery
import org.lwjgl.vulkan.KHRSynchronization2
import org.lwjgl.vulkan.VK10.VK_ACCESS_HOST_READ_BIT
import org.lwjgl.vulkan.VK10.VK_ACCESS_MEMORY_READ_BIT
import org.lwjgl.vulkan.VK10.VK_ACCESS_MEMORY_WRITE_BIT
import org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_WRITE_BIT
import org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
import org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT
import org.lwjgl.vulkan.VK10.VK_COMMAND_BUFFER_LEVEL_PRIMARY
import org.lwjgl.vulkan.VK10.VK_FALSE
import org.lwjgl.vulkan.VK10.VK_PIPELINE_BIND_POINT_COMPUTE
import org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT
import org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
import org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_HOST_BIT
import org.lwjgl.vulkan.VK10.VK_QUEUE_COMPUTE_BIT
import org.lwjgl.vulkan.VK10.VK_SHADER_STAGE_COMPUTE_BIT
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_APPLICATION_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_SUBMIT_INFO
import org.lwjgl.vulkan.VK10.VK_SUCCESS
import org.lwjgl.vulkan.VK10.vkAllocateCommandBuffers
import org.lwjgl.vulkan.VK10.vkBeginCommandBuffer
import org.lwjgl.vulkan.VK10.vkCmdBindPipeline
import org.lwjgl.vulkan.VK10.vkCmdCopyBuffer
import org.lwjgl.vulkan.VK10.vkCmdDispatch
import org.lwjgl.vulkan.VK10.vkCmdPipelineBarrier
import org.lwjgl.vulkan.VK10.vkCmdPushConstants
import org.lwjgl.vulkan.VK10.vkCreateCommandPool
import org.lwjgl.vulkan.VK10.vkCreateComputePipelines
import org.lwjgl.vulkan.VK10.vkCreateDevice
import org.lwjgl.vulkan.VK10.vkCreateInstance
import org.lwjgl.vulkan.VK10.vkCreatePipelineLayout
import org.lwjgl.vulkan.VK10.vkCreateShaderModule
import org.lwjgl.vulkan.VK10.vkDestroyCommandPool
import org.lwjgl.vulkan.VK10.vkDestroyDevice
import org.lwjgl.vulkan.VK10.vkDestroyInstance
import org.lwjgl.vulkan.VK10.vkDestroyPipeline
import org.lwjgl.vulkan.VK10.vkDestroyPipelineLayout
import org.lwjgl.vulkan.VK10.vkDestroyShaderModule
import org.lwjgl.vulkan.VK10.vkEndCommandBuffer
import org.lwjgl.vulkan.VK10.vkEnumeratePhysicalDevices
import org.lwjgl.vulkan.VK10.vkGetDeviceQueue
import org.lwjgl.vulkan.VK10.vkGetPhysicalDeviceQueueFamilyProperties
import org.lwjgl.vulkan.VK10.vkQueueSubmit
import org.lwjgl.vulkan.VK10.vkQueueWaitIdle
import org.lwjgl.vulkan.VK11
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkAccelerationStructureBuildGeometryInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureBuildRangeInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureBuildSizesInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureGeometryKHR
import org.lwjgl.vulkan.VkApplicationInfo
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo
import org.lwjgl.vulkan.VkCommandBufferBeginInfo
import org.lwjgl.vulkan.VkCommandPoolCreateInfo
import org.lwjgl.vulkan.VkComputePipelineCreateInfo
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
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2
import org.lwjgl.vulkan.VkPhysicalDeviceOpacityMicromapFeaturesEXT
import org.lwjgl.vulkan.VkPhysicalDeviceRayQueryFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceSynchronization2FeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo
import org.lwjgl.vulkan.VkPushConstantRange
import org.lwjgl.vulkan.VkQueue
import org.lwjgl.vulkan.VkQueueFamilyProperties
import org.lwjgl.vulkan.VkShaderModuleCreateInfo
import org.lwjgl.vulkan.VkSubmitInfo
import org.lwjgl.vulkan.VkValidationFeaturesEXT
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import kotlin.collections.ArrayDeque
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OpacityMicromapVulkanTest {
    @Test
    fun hardwareMicromapsPreserveCoverageAndReduceCandidateCallbacks() {
        assumeTrue(System.getenv("LUMINA_TEST_VULKAN") == "1")
        val shader = Path.of("build/opacity_micromap_test.spv")
        check(Files.exists(shader)) { "Compile src/test/shaders/opacity_micromap.comp to $shader first" }
        val errors = Collections.synchronizedList(ArrayList<String>())
        val cleanup = ArrayDeque<() -> Unit>()
        val callback = VkDebugUtilsMessengerCallbackEXT.create { severity, _, callbackData, _ ->
            if (severity and EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT != 0) {
                val message = VkDebugUtilsMessengerCallbackDataEXT.create(callbackData).pMessageString()
                errors += message
                System.err.println(message)
            }
            VK_FALSE
        }
        try {
            MemoryStack.stackPush().use { stack ->
                val debugInfo = VkDebugUtilsMessengerCreateInfoEXT.calloc(stack)
                    .sType(EXTDebugUtils.VK_STRUCTURE_TYPE_DEBUG_UTILS_MESSENGER_CREATE_INFO_EXT)
                    .messageSeverity(EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT)
                    .messageType(EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT or
                        EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT).pfnUserCallback(callback)
                val validation = VkValidationFeaturesEXT.calloc(stack)
                    .sType(EXTValidationFeatures.VK_STRUCTURE_TYPE_VALIDATION_FEATURES_EXT)
                    .pEnabledValidationFeatures(stack.ints(EXTValidationFeatures.VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT))
                    .pNext(debugInfo.address())
                val app = VkApplicationInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_APPLICATION_INFO)
                    .apiVersion(VK12.VK_API_VERSION_1_2)
                val instanceInfo = VkInstanceCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO)
                    .pApplicationInfo(app).pNext(validation.address())
                    .ppEnabledLayerNames(stack.pointers(stack.UTF8("VK_LAYER_KHRONOS_validation")))
                    .ppEnabledExtensionNames(stack.pointers(stack.UTF8("VK_EXT_debug_utils")))
                val pointer = stack.mallocPointer(1)
                assertEquals(VK_SUCCESS, vkCreateInstance(instanceInfo, null, pointer))
                val instance = VkInstance(pointer[0], instanceInfo)
                cleanup.addFirst { vkDestroyInstance(instance, null) }
                val handle = stack.mallocLong(1)
                assertEquals(VK_SUCCESS, EXTDebugUtils.vkCreateDebugUtilsMessengerEXT(instance, debugInfo, null, handle))
                val messenger = handle[0]
                cleanup.addFirst { EXTDebugUtils.vkDestroyDebugUtilsMessengerEXT(instance, messenger, null) }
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
                val features12 = VkPhysicalDeviceVulkan12Features.calloc(stack)
                    .sType(VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES).bufferDeviceAddress(true)
                val synchronization2 = VkPhysicalDeviceSynchronization2FeaturesKHR.calloc(stack)
                    .sType(KHRSynchronization2.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SYNCHRONIZATION_2_FEATURES_KHR)
                    .synchronization2(true).pNext(features12.address())
                val accelerationFeature = VkPhysicalDeviceAccelerationStructureFeaturesKHR.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ACCELERATION_STRUCTURE_FEATURES_KHR)
                    .accelerationStructure(true).pNext(synchronization2.address())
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
                    .pNext(micromapFeature.address()).pQueueCreateInfos(queues)
                    .ppEnabledExtensionNames(stack.pointers(stack.UTF8("VK_KHR_acceleration_structure"),
                        stack.UTF8("VK_KHR_deferred_host_operations"), stack.UTF8("VK_KHR_ray_query"),
                        stack.UTF8("VK_EXT_opacity_micromap"), stack.UTF8("VK_KHR_synchronization2")))
                assertEquals(VK_SUCCESS, vkCreateDevice(physical, deviceInfo, null, pointer))
                val device = VkDevice(pointer[0], physical, deviceInfo)
                cleanup.addFirst { vkDestroyDevice(device, null) }
                VulkanMemory.createAllocator(device)
                cleanup.addFirst { VulkanMemory.destroyAllocator(device) }
                vkGetDeviceQueue(device, family, 0, pointer)
                val queue = VkQueue(pointer[0], device)
                val scratchAlignment = VulkanMemory.scratchAlignment(physical)
                BlasSizer.setContext(device)
                cleanup.addFirst { BlasSizer.clear() }
                val poolInfo = VkCommandPoolCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
                    .queueFamilyIndex(family)
                assertEquals(VK_SUCCESS, vkCreateCommandPool(device, poolInfo, null, handle))
                val pool = handle[0]
                cleanup.addFirst { vkDestroyCommandPool(device, pool, null) }
                val allocate = VkCommandBufferAllocateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                    .commandPool(pool).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1)
                assertEquals(VK_SUCCESS, vkAllocateCommandBuffers(device, allocate, pointer))
                val cmd = VkCommandBuffer(pointer[0], device)
                val usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK_BUFFER_USAGE_TRANSFER_DST_BIT or
                    VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT or VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR or
                    VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR or
                    VK_BUFFER_USAGE_MICROMAP_STORAGE_BIT_EXT or VK_BUFFER_USAGE_MICROMAP_BUILD_INPUT_READ_ONLY_BIT_EXT
                val arena = GpuBufferPool(device, usage, maxOf(256L, scratchAlignment), "test")
                cleanup.addFirst { arena.close() }
                fun alloc(size: Long, alignment: Long): GpuBufferPool.Slice = arena.allocate(size, alignment).also {
                    cleanup.addFirst { it.close() }
                }
                fun barrier() {
                    val memory = VkMemoryBarrier.calloc(1, stack)
                    memory[0].sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER).srcAccessMask(VK_ACCESS_MEMORY_WRITE_BIT)
                        .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT or VK_ACCESS_MEMORY_WRITE_BIT)
                    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                        0, memory, null, null)
                }
                fun upload(size: Long, fill: (ByteBuffer) -> Unit): Long {
                    val slice = alloc(size, 256L)
                    val staging = DeviceBuffer.createStaging(device, size)
                    cleanup.addFirst { staging.close() }
                    val host = MemoryUtil.memCalloc(size.toInt())
                    try {
                        fill(host)
                        host.position(0).limit(size.toInt())
                        staging.write(host)
                    } finally { MemoryUtil.memFree(host) }
                    val copy = VkBufferCopy.calloc(1, stack)
                    copy[0].srcOffset(0).dstOffset(0L).size(size)
                    vkCmdCopyBuffer(cmd, staging.handle(), slice.handle, copy)
                    return slice.deviceAddress()
                }
                val alpha = IntArray(128)
                for (i in 0 until 256) {
                    val value = if ((i % 16 / 4 + i / 16 / 4) % 2 == 0) 255 else 0
                    alpha[i / 2] = alpha[i / 2] or (value shl ((i % 2) * 16))
                }
                val baked = OpacityMicromapData.bakeTriangle(AtlasAlphaMask(16, 16, alpha),
                    floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f))
                val opacity = OpacityMicromapData(intArrayOf(0), listOf(baked), intArrayOf(1), booleanArrayOf(true))
                val geometryLayout = listOf(BlasGeometry(1, opaque = false))
                BlasSizer.querySizing(geometryLayout, opacity = opacity)
                val micromaps = List(2) {
                    OpacityMicromap.create(device, opacity.triangles.size, OpacityMicromapData.LEVEL)
                        .also { cleanup.addFirst(it::close) }
                }
                val sizing = BlasSizer.querySizing(geometryLayout, opacity = opacity, micromapHandle = micromaps[0].handle)
                val scratch = alloc(maxOf(sizing.scratchBytes, 1024 * 1024L), scratchAlignment)
                val micromapSizes = queryMicromapSizing(device, opacity.triangles.size, OpacityMicromapData.LEVEL)
                val secondScratch = alloc(maxOf(micromapSizes.scratchBytes, 1L), scratchAlignment)
                val begin = VkCommandBufferBeginInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                assertEquals(VK_SUCCESS, vkBeginCommandBuffer(cmd, begin))
                val micromapBuilds = listOf(
                    micromaps[0].stage(opacity, scratch.deviceAddress(), ::upload),
                    micromaps[1].stage(opacity, secondScratch.deviceAddress(), ::upload),
                )
                val vertices = upload(36L) { it.asFloatBuffer().put(floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f)) }
                cmd.barrierAfterTransfer()
                cmd.buildOpacityMicromaps(micromapBuilds)
                fun build(geometries: VkAccelerationStructureGeometryKHR.Buffer, type: Int,
                    synchronize: Boolean = true): AccelerationStructure {
                    if (synchronize) barrier()
                    val info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack)
                    info[0].sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR).type(type)
                        .flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
                        .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR).geometryCount(1).pGeometries(geometries)
                    val sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_SIZES_INFO_KHR)
                    vkGetAccelerationStructureBuildSizesKHR(device, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR,
                        info[0], stack.ints(1), sizes)
                    assertTrue(sizes.buildScratchSize() <= scratch.size)
                    val storage = alloc(sizes.accelerationStructureSize(), 256L)
                    val result = AccelerationStructure.create(device, storage.buffer, type)
                    cleanup.addFirst { result.close() }
                    info[0].dstAccelerationStructure(result.handle())
                    info[0].scratchData().deviceAddress(scratch.deviceAddress())
                    val range = VkAccelerationStructureBuildRangeInfoKHR.calloc(1, stack)
                    range[0].primitiveCount(1)
                    vkCmdBuildAccelerationStructuresKHR(cmd, info, stack.pointers(range.address()))
                    return result
                }
                fun scene(micromap: OpacityMicromap.Build?, synchronize: Boolean = true): AccelerationStructure {
                    val geometries = VkAccelerationStructureGeometryKHR.calloc(1, stack)
                    fillTriangleGeometry(stack, geometries[0], vertices, TerrainLayout.VERTEX_BYTES, 2, false)
                    if (micromap != null && opacity.geometryEnabled.getOrElse(0) { false }) {
                        geometries[0].geometry().triangles().attachOpacityMicromap(
                            stack, opacity.geometryUsage[0], OpacityMicromapData.LEVEL, micromap.handle, micromap.indicesAddress,
                        )
                    }
                    val blas = build(geometries, VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR, synchronize)
                    val instances = upload(64L) {
                        for (r in 0..2) for (c in 0..3) it.putFloat(if (r == c) 1f else 0f)
                        it.putInt(255 shl 24).putInt(VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR shl 24)
                            .putLong(blas.deviceAddress())
                    }
                    val top = VkAccelerationStructureGeometryKHR.calloc(1, stack)
                    top[0].sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_KHR)
                        .geometryType(VK_GEOMETRY_TYPE_INSTANCES_KHR)
                    top[0].geometry().instances().sType(VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_INSTANCES_DATA_KHR)
                        .data().deviceAddress(instances)
                    return build(top, VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR)
                }
                val scenes = listOf(scene(micromapBuilds[0], synchronize = false), scene(micromapBuilds[1]), scene(null))
                val rays = 4096
                val bytesPerRay = 2 * Int.SIZE_BYTES
                val bytesPerScene = rays * bytesPerRay
                val output = DeviceBuffer.createHostVisible(device, bytesPerScene.toLong() * scenes.size,
                    VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, deviceAddress = true)
                cleanup.addFirst { output.close() }
                val bytes = Files.readAllBytes(shader)
                val spirv = MemoryUtil.memAlloc(bytes.size).put(bytes).flip()
                try {
                    val moduleInfo = VkShaderModuleCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO).pCode(spirv)
                    assertEquals(VK_SUCCESS, vkCreateShaderModule(device, moduleInfo, null, handle))
                } finally { MemoryUtil.memFree(spirv) }
                val module = handle[0]
                cleanup.addFirst { vkDestroyShaderModule(device, module, null) }
                val constants = VkPushConstantRange.calloc(1, stack)
                constants[0].stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(16)
                val layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
                    .pPushConstantRanges(constants)
                assertEquals(VK_SUCCESS, vkCreatePipelineLayout(device, layoutInfo, null, handle))
                val layout = handle[0]
                cleanup.addFirst { vkDestroyPipelineLayout(device, layout, null) }
                val pipelineInfo = VkComputePipelineCreateInfo.calloc(1, stack)
                pipelineInfo[0].sType(VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO).layout(layout)
                pipelineInfo[0].stage().sType(VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                    .stage(VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"))
                assertEquals(VK_SUCCESS, vkCreateComputePipelines(device, 0L, pipelineInfo, null, handle))
                val pipeline = handle[0]
                cleanup.addFirst { vkDestroyPipeline(device, pipeline, null) }
                barrier()
                vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline)
                for ((i, tlas) in scenes.withIndex()) {
                    val params = stack.malloc(16).putLong(tlas.deviceAddress())
                        .putLong(output.deviceAddress(device) + i * bytesPerScene.toLong()).flip()
                    vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, params)
                    vkCmdDispatch(cmd, 64, 1, 1)
                }
                val hostBarrier = VkMemoryBarrier.calloc(1, stack)
                hostBarrier[0].sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER).srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_HOST_READ_BIT)
                vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                    0, hostBarrier, null, null)
                assertEquals(VK_SUCCESS, vkEndCommandBuffer(cmd))
                val submit = VkSubmitInfo.calloc(1, stack)
                submit[0].sType(VK_STRUCTURE_TYPE_SUBMIT_INFO).pCommandBuffers(stack.pointers(cmd.address()))
                assertEquals(VK_SUCCESS, vkQueueSubmit(queue, submit, 0L))
                assertEquals(VK_SUCCESS, vkQueueWaitIdle(queue))
                val readback = MemoryUtil.memAlloc(output.size().toInt())
                try {
                    output.read(readback)
                    val candidates = IntArray(scenes.size)
                    for (i in 0 until rays) {
                        val rayBase = i * bytesPerRay
                        val expected = readback.getInt(scenes.lastIndex * bytesPerScene + rayBase)
                        for (scene in scenes.indices) {
                            val record = scene * bytesPerScene + rayBase
                            assertEquals(expected, readback.getInt(record), "coverage at ray $i in scene $scene")
                            candidates[scene] += readback.getInt(record + Int.SIZE_BYTES)
                        }
                    }
                    val baselineCandidates = candidates.last()
                    assertTrue(baselineCandidates > 0)
                    for (scene in micromapBuilds.indices) {
                        assertTrue(candidates[scene] < baselineCandidates,
                            "${candidates[scene]} vs $baselineCandidates callbacks in scene $scene")
                    }
                    println("Opacity micromap GPU: $rays rays, exact coverage; candidates ${candidates.toList()}")
                } finally { MemoryUtil.memFree(readback) }
                assertTrue(errors.isEmpty(), errors.joinToString("\n"))
            }
        } finally {
            for (release in cleanup) release()
            callback.free()
        }
        assertTrue(errors.isEmpty(), errors.joinToString("\n"))
    }
}
