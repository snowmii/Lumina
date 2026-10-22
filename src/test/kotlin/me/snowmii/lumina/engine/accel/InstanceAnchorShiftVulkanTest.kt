package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.accel.anchor.InstanceAnchorShift
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.VulkanContext
import org.junit.Assume.assumeTrue
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.*
import org.lwjgl.vulkan.VK10.*
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Executes the production compute pipeline and checks every word under synchronization validation. */
class InstanceAnchorShiftVulkanTest {
    @Test
    fun shiftsOnlyActiveTranslationsAcrossWorkgroupBoundary() {
        assumeTrue(System.getenv("LUMINA_TEST_VULKAN") == "1")
        val validationMessages = Collections.synchronizedList(ArrayList<String>())
        val cleanup = ArrayDeque<() -> Unit>()
        val callback = VkDebugUtilsMessengerCallbackEXT.create { _, _, callbackData, _ ->
            validationMessages += VkDebugUtilsMessengerCallbackDataEXT.create(callbackData).pMessageString()
            VK_FALSE
        }
        try {
            MemoryStack.stackPush().use { stack ->
                val debugInfo = VkDebugUtilsMessengerCreateInfoEXT.calloc(stack)
                    .sType(EXTDebugUtils.VK_STRUCTURE_TYPE_DEBUG_UTILS_MESSENGER_CREATE_INFO_EXT)
                    .messageSeverity(EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT or
                        EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_WARNING_BIT_EXT)
                    .messageType(EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT or
                        EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT).pfnUserCallback(callback)
                val validation = VkValidationFeaturesEXT.calloc(stack)
                    .sType(EXTValidationFeatures.VK_STRUCTURE_TYPE_VALIDATION_FEATURES_EXT)
                    .pEnabledValidationFeatures(stack.ints(
                        EXTValidationFeatures.VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT))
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
                assertEquals(VK_SUCCESS, vkEnumeratePhysicalDevices(instance, count, null))
                val physicals = stack.mallocPointer(count[0])
                assertEquals(VK_SUCCESS, vkEnumeratePhysicalDevices(instance, count, physicals))
                val physical = (0 until count[0]).map { VkPhysicalDevice(physicals[it], instance) }.first { candidate ->
                    val features12 = VkPhysicalDeviceVulkan12Features.calloc(stack)
                        .sType(VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES)
                    val features13 = VkPhysicalDeviceVulkan13Features.calloc(stack)
                        .sType(VK13.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES).pNext(features12.address())
                    val acceleration = VkPhysicalDeviceAccelerationStructureFeaturesKHR.calloc(stack)
                        .sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ACCELERATION_STRUCTURE_FEATURES_KHR)
                        .pNext(features13.address())
                    VK11.vkGetPhysicalDeviceFeatures2(candidate, VkPhysicalDeviceFeatures2.calloc(stack)
                        .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2).pNext(acceleration.address()))
                    features12.bufferDeviceAddress() && features13.synchronization2() && acceleration.accelerationStructure()
                }
                vkGetPhysicalDeviceQueueFamilyProperties(physical, count, null)
                val families = VkQueueFamilyProperties.calloc(count[0], stack)
                vkGetPhysicalDeviceQueueFamilyProperties(physical, count, families)
                val family = (0 until count[0]).first { families[it].queueFlags() and VK_QUEUE_COMPUTE_BIT != 0 }
                val features12 = VkPhysicalDeviceVulkan12Features.calloc(stack)
                    .sType(VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES).bufferDeviceAddress(true)
                val features13 = VkPhysicalDeviceSynchronization2Features.calloc(stack)
                    .sType(KHRSynchronization2.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SYNCHRONIZATION_2_FEATURES_KHR)
                    .synchronization2(true).pNext(features12.address())
                val acceleration = VkPhysicalDeviceAccelerationStructureFeaturesKHR.calloc(stack)
                    .sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ACCELERATION_STRUCTURE_FEATURES_KHR)
                    .accelerationStructure(true).pNext(features13.address())
                val queues = VkDeviceQueueCreateInfo.calloc(1, stack)
                queues[0].sType(VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO).queueFamilyIndex(family)
                    .pQueuePriorities(stack.floats(1f))
                val deviceInfo = VkDeviceCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO)
                    .pNext(acceleration.address()).pQueueCreateInfos(queues)
                    .ppEnabledExtensionNames(stack.pointers(stack.UTF8("VK_KHR_acceleration_structure"),
                        stack.UTF8("VK_KHR_deferred_host_operations"), stack.UTF8("VK_KHR_synchronization2")))
                assertEquals(VK_SUCCESS, vkCreateDevice(physical, deviceInfo, null, pointer))
                val device = VkDevice(pointer[0], physical, deviceInfo)
                assertEquals(0L, device.capabilities.vkCmdPipelineBarrier2)
                assertTrue(device.capabilities.vkCmdPipelineBarrier2KHR != 0L)
                cleanup.addFirst { vkDestroyDevice(device, null) }
                vkGetDeviceQueue(device, family, 0, pointer)
                val queue = VkQueue(pointer[0], device)
                val poolInfo = VkCommandPoolCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
                    .queueFamilyIndex(family).flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                assertEquals(VK_SUCCESS, vkCreateCommandPool(device, poolInfo, null, handle))
                val pool = handle[0]
                cleanup.addFirst { vkDestroyCommandPool(device, pool, null) }
                val allocate = VkCommandBufferAllocateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                    .commandPool(pool).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1)
                assertEquals(VK_SUCCESS, vkAllocateCommandBuffers(device, allocate, pointer))
                val command = VkCommandBuffer(pointer[0], device)
                val context = VulkanContext.fromCapturedDevice(
                    instance.address(), physical, device, queue.address(), family, 0, family, 0,
                    {
                        assertEquals(VK_SUCCESS, vkResetCommandBuffer(command, 0))
                        assertEquals(VK_SUCCESS, vkBeginCommandBuffer(command,
                            VkCommandBufferBeginInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)))
                        command
                    },
                    { submitted ->
                        assertEquals(VK_SUCCESS, vkEndCommandBuffer(submitted))
                        val submit = VkSubmitInfo.calloc(1, stack)
                        submit[0].sType(VK_STRUCTURE_TYPE_SUBMIT_INFO).pCommandBuffers(stack.pointers(submitted.address()))
                        assertEquals(VK_SUCCESS, vkQueueSubmit(queue, submit, 0L))
                        assertEquals(VK_SUCCESS, vkQueueWaitIdle(queue))
                    },
                    { it.run() },
                )
                val shift = InstanceAnchorShift(context)
                cleanup.addFirst { shift.close() }
                // Dispatch 67 descriptors (two workgroups) with three extra canary records.
                val instanceCount = 67
                val original = IntArray(70 * 16) { 0x6A000000 + it }
                for (slot in 0 until 70) {
                    original[slot * 16 + 3] = (slot + 0.25f).toRawBits()
                    original[slot * 16 + 7] = (-slot - 0.5f).toRawBits()
                    original[slot * 16 + 11] = (slot * 2f + 0.75f).toRawBits()
                    // Include inactive entries and active pointers with only either 32-bit half set.
                    original[slot * 16 + 14] = if (slot % 7 != 0 && slot % 2 == 0) 0x12340000 else 0
                    original[slot * 16 + 15] = if (slot % 7 != 0 && slot % 2 != 0) 0x56780000 else 0
                }
                val bytes = original.size * Int.SIZE_BYTES
                val staging = DeviceBuffer.createStaging(device, physical, bytes.toLong())
                cleanup.addFirst { staging.destroy(device) }
                val instances = DeviceBuffer.createDeviceLocal(device, physical, bytes.toLong(),
                    VK_BUFFER_USAGE_TRANSFER_DST_BIT or VK_BUFFER_USAGE_TRANSFER_SRC_BIT or VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or
                        VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT, true)
                cleanup.addFirst { instances.destroy(device) }
                val readback = DeviceBuffer.create(device, physical, bytes.toLong(), VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                    VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, false)
                cleanup.addFirst { readback.destroy(device) }
                val host = stack.malloc(bytes)
                original.forEachIndexed { index, value -> host.putInt(index * Int.SIZE_BYTES, value) }
                staging.write(device, host)
                val expected = original.copyOf()
                for ((pass, delta) in listOf(floatArrayOf(-2048f, 128f, 4096f), floatArrayOf(2048f, -128f, -4096f)).withIndex()) {
                    val buffer = context.allocateRecordingCommandBuffer()
                    val copy = VkBufferCopy.calloc(1, stack)
                    copy[0].size(bytes.toLong())
                    if (pass == 0) vkCmdCopyBuffer(buffer, staging.handle(), instances.handle(), copy)
                    shift.record(buffer, instances.deviceAddress(device), instanceCount, delta[0], delta[1], delta[2])
                    val beforeReadback = VkMemoryBarrier.calloc(1, stack)
                    beforeReadback[0].sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER)
                        .srcAccessMask(VK_ACCESS_MEMORY_WRITE_BIT).dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT)
                    vkCmdPipelineBarrier(buffer, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                        0, beforeReadback, null, null)
                    vkCmdCopyBuffer(buffer, instances.handle(), readback.handle(), copy)
                    val afterReadback = VkMemoryBarrier.calloc(1, stack)
                    afterReadback[0].sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER)
                        .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(VK_ACCESS_HOST_READ_BIT)
                    vkCmdPipelineBarrier(buffer, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                        0, afterReadback, null, null)
                    context.enqueueOnEngineEncoder(buffer)
                    readback.read(device, host)
                    for (slot in 0 until instanceCount) {
                        if (slot % 7 == 0) continue
                        for ((axis, word) in intArrayOf(3, 7, 11).withIndex()) {
                            val index = slot * 16 + word
                            expected[index] = (Float.fromBits(expected[index]) + delta[axis]).toRawBits()
                        }
                    }
                    expected.forEachIndexed { index, value ->
                        assertEquals(value, host.getInt(index * Int.SIZE_BYTES), "pass=$pass slot=${index / 16} word=${index % 16}")
                    }
                }
                assertTrue(validationMessages.isEmpty(), validationMessages.joinToString("\n"))
            }
        } finally {
            for (release in cleanup) release()
            callback.free()
        }
        assertTrue(validationMessages.isEmpty(), validationMessages.joinToString("\n"))
    }
}
