package me.snowmii.lumina.vk

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.VulkanMemory
import me.snowmii.lumina.vk.pipeline.ComputePipeline
import me.snowmii.lumina.vk.pipeline.PushLayout
import me.snowmii.lumina.vk.pipeline.storageBuffer
import org.junit.Assume.assumeTrue
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.EXTDebugUtils
import org.lwjgl.vulkan.EXTValidationFeatures
import org.lwjgl.vulkan.KHRSurface
import org.lwjgl.vulkan.VK10.VK_ACCESS_HOST_READ_BIT
import org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_WRITE_BIT
import org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
import org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT
import org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT
import org.lwjgl.vulkan.VK10.VK_COMMAND_BUFFER_LEVEL_PRIMARY
import org.lwjgl.vulkan.VK10.VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT
import org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
import org.lwjgl.vulkan.VK10.VK_FALSE
import org.lwjgl.vulkan.VK10.VK_NULL_HANDLE
import org.lwjgl.vulkan.VK10.VK_PIPELINE_BIND_POINT_COMPUTE
import org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
import org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_HOST_BIT
import org.lwjgl.vulkan.VK10.VK_QUEUE_COMPUTE_BIT
import org.lwjgl.vulkan.VK10.VK_QUEUE_GRAPHICS_BIT
import org.lwjgl.vulkan.VK10.VK_SHADER_STAGE_COMPUTE_BIT
import org.lwjgl.vulkan.VK10.VK_SUCCESS
import org.lwjgl.vulkan.VK10.vkAllocateCommandBuffers
import org.lwjgl.vulkan.VK10.vkBeginCommandBuffer
import org.lwjgl.vulkan.VK10.vkCmdDispatch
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
import org.lwjgl.vulkan.VK12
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
import org.lwjgl.vulkan.VkPhysicalDevice
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2
import org.lwjgl.vulkan.VkQueue
import org.lwjgl.vulkan.VkQueueFamilyProperties
import org.lwjgl.vulkan.VkSubmitInfo
import org.lwjgl.vulkan.VkValidationFeaturesEXT
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TestGpu(val context: VulkanContext, val cleanup: ArrayDeque<() -> Unit>, private val finish: () -> Unit) {
    private var held = false
    val device: VkDevice get() = context.vkDevice

    fun holdCompletions(hold: Boolean) {
        held = hold
        if (!hold) finish()
    }

    internal fun retired() {
        if (!held) finish()
    }

    fun runStorageCompute(
        shaderResource: String,
        inputBytes: Long,
        outputBytes: Long,
        groupsX: Int,
        fillInput: (ByteBuffer) -> Unit,
        readOutput: (ByteBuffer) -> Unit,
    ) {
        val input = DeviceBuffer.createHostVisible(device, inputBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
            .also { cleanup.addFirst { it.close() } }
        val output = DeviceBuffer.createHostVisible(device, outputBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
            .also { cleanup.addFirst { it.close() } }
        val hostIn = ByteBuffer.allocateDirect(inputBytes.toInt()).order(ByteOrder.nativeOrder())
        fillInput(hostIn)
        hostIn.flip()
        input.write(hostIn)

        val layout = PushLayout(
            context, VK_SHADER_STAGE_COMPUTE_BIT, listOf(0, 1),
            listOf(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER),
        ).also { cleanup.addFirst { it.close() } }
        val pipeline = ComputePipeline(context, shaderResource, layout.handle, VK_NULL_HANDLE)
            .also { cleanup.addFirst { it.close() } }

        val cmd = context.allocateRecordingCommandBuffer()
        pipeline.bind(cmd)
        layout.pushDescriptors(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, 2) { stack, writes ->
            writes.get().storageBuffer(stack, 0, input.handle(), 0L, inputBytes)
            writes.get().storageBuffer(stack, 1, output.handle(), 0L, outputBytes)
        }
        vkCmdDispatch(cmd, groupsX, 1, 1)
        cmd.memoryBarrier(
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
            VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT,
        )
        context.enqueueOnEngineEncoder(cmd)

        val hostOut = ByteBuffer.allocateDirect(outputBytes.toInt()).order(ByteOrder.nativeOrder())
        output.read(hostOut)
        hostOut.rewind()
        readOutput(hostOut)
    }
}

/** A device with the features the game enables, on which any validation or synchronization error fails the test. */
fun withTestGpu(verify: (TestGpu) -> Unit) {
    assumeTrue(System.getenv("LUMINA_TEST_VULKAN") == "1")
    val errors = Collections.synchronizedList(ArrayList<String>())
    val teardown = ArrayDeque<() -> Unit>()
    val callback = VkDebugUtilsMessengerCallbackEXT.create { _, _, data, _ ->
        val message = VkDebugUtilsMessengerCallbackDataEXT.create(data).pMessageString()
        errors += message
        System.err.println(message)
        VK_FALSE
    }
    teardown.addFirst { callback.free() }
    try {
        MemoryStack.stackPush().use { stack ->
            val instance = createValidatedInstance(stack, callback, teardown)
            val pointer = stack.mallocPointer(1)
            val count = stack.mallocInt(1)
            assertEquals(VK_SUCCESS, vkEnumeratePhysicalDevices(instance, count, null))
            val physicals = stack.mallocPointer(count[0])
            assertEquals(VK_SUCCESS, vkEnumeratePhysicalDevices(instance, count, physicals))
            val (physical, featureSet) = (0..<count[0]).asSequence()
                .map { VkPhysicalDevice(physicals[it], instance) }
                .map { it to VulkanFeatureSets.REQUIRED_FEATURESET.composite(DeviceFeatures.deviceFeatureSet(it)) }
                .first { (candidate, set) -> set.isSupported(candidate) }

            vkGetPhysicalDeviceQueueFamilyProperties(physical, count, null)
            val families = VkQueueFamilyProperties.calloc(count[0], stack)
            vkGetPhysicalDeviceQueueFamilyProperties(physical, count, families)
            val family = (0..<count[0]).first { families[it].queueFlags() and VK_QUEUE_GRAPHICS_BIT != 0 }
            val computeFamily = (0..<count[0]).firstOrNull {
                families[it].queueFlags() and (VK_QUEUE_COMPUTE_BIT or VK_QUEUE_GRAPHICS_BIT) == VK_QUEUE_COMPUTE_BIT
            } ?: family
            val computeIndex = if (computeFamily == family) 1 else 0
            assumeTrue("needs a second queue for background uploads", families[computeFamily].queueCount() > computeIndex)
            val queues = VkDeviceQueueCreateInfo.calloc(if (computeFamily == family) 1 else 2, stack)
            queues[0].`sType$Default`().queueFamilyIndex(family).pQueuePriorities(stack.floats(*FloatArray(computeIndex + 1) { 1f }))
            if (computeFamily != family) queues[1].`sType$Default`().queueFamilyIndex(computeFamily).pQueuePriorities(stack.floats(1f))

            val features = VkPhysicalDeviceFeatures2.calloc(stack).`sType$Default`()
            featureSet.features().forEach { it.set(features, true, stack) }
            val extensions = stack.mallocPointer(featureSet.extensions().size)
            featureSet.extensions().forEach { extensions.put(stack.UTF8(it)) }
            val deviceInfo = VkDeviceCreateInfo.calloc(stack).`sType$Default`()
                .pNext(features.pNext()).pEnabledFeatures(features.features())
                .pQueueCreateInfos(queues).ppEnabledExtensionNames(extensions.flip())
            assertEquals(VK_SUCCESS, vkCreateDevice(physical, deviceInfo, null, pointer))
            val device = VkDevice(pointer[0], physical, deviceInfo)
            teardown.addFirst { vkDestroyDevice(device, null) }
            VulkanMemory.createAllocator(device)
            teardown.addFirst { VulkanMemory.destroyAllocator(device) }
            vkGetDeviceQueue(device, family, 0, pointer)
            val queue = VkQueue(pointer[0], device)
            vkGetDeviceQueue(device, computeFamily, computeIndex, pointer)
            val computeQueue = pointer[0]

            val handle = stack.mallocLong(1)
            val poolInfo = VkCommandPoolCreateInfo.calloc(stack).`sType$Default`()
                .queueFamilyIndex(family).flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
            assertEquals(VK_SUCCESS, vkCreateCommandPool(device, poolInfo, null, handle))
            val pool = handle[0]
            teardown.addFirst { vkDestroyCommandPool(device, pool, null) }

            val submitted = ArrayList<VkCommandBuffer>()
            val completions = ArrayDeque<Runnable>()
            val uploads = ArrayList<DeviceBuffer>()
            fun finish() {
                assertEquals(VK_SUCCESS, vkQueueWaitIdle(queue))
                while (completions.isNotEmpty()) completions.removeFirst().run()
                submitted.forEach { vkFreeCommandBuffers(device, pool, it) }
                submitted.clear()
            }
            teardown.addFirst {
                finish()
                uploads.forEach { it.close() }
            }

            lateinit var gpu: TestGpu
            val context = VulkanContext.fromCapturedDevice(
                physical, device, queue.address(), family,
                { beginCommandBuffer(device, pool) },
                { command ->
                    assertEquals(VK_SUCCESS, vkEndCommandBuffer(command))
                    MemoryStack.stackPush().use { frame ->
                        val submit = VkSubmitInfo.calloc(frame).`sType$Default`()
                            .pCommandBuffers(frame.pointers(command.address()))
                        assertEquals(VK_SUCCESS, vkQueueSubmit(queue, submit, VK_NULL_HANDLE))
                    }
                    submitted += command
                },
                {
                    completions.addLast(it)
                    gpu.retired()
                },
                transientUploader = { data, _, _ ->
                    val size = data.remaining().toLong()
                    val buffer = DeviceBuffer.createHostVisible(
                        device, size, VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT or VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
                    )
                    buffer.write(data)
                    uploads += buffer
                    BufferSlice(buffer.handle(), 0L, size)
                },
                computeQueue = computeQueue,
                computeQueueFamily = computeFamily,
            )
            gpu = TestGpu(context, ArrayDeque(), ::finish)
            teardown.addFirst {
                finish()
                while (gpu.cleanup.isNotEmpty()) gpu.cleanup.removeFirst()()
                context.closeAsyncCompute()
            }
            verify(gpu)
        }
    } finally {
        while (teardown.isNotEmpty()) teardown.removeFirst()()
    }
    assertTrue(errors.isEmpty(), errors.joinToString("\n"))
}

private fun createValidatedInstance(
    stack: MemoryStack,
    callback: VkDebugUtilsMessengerCallbackEXT,
    teardown: ArrayDeque<() -> Unit>,
): VkInstance {
    val debug = VkDebugUtilsMessengerCreateInfoEXT.calloc(stack).`sType$Default`()
        .messageSeverity(EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT)
        .messageType(
            EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT or
                EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT,
        )
        .pfnUserCallback(callback)
    val validation = VkValidationFeaturesEXT.calloc(stack).`sType$Default`()
        .pEnabledValidationFeatures(
            stack.ints(EXTValidationFeatures.VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT),
        )
        .pNext(debug.address())
    val application = VkApplicationInfo.calloc(stack).`sType$Default`().apiVersion(VK12.VK_API_VERSION_1_2)
    val info = VkInstanceCreateInfo.calloc(stack).`sType$Default`()
        .pApplicationInfo(application).pNext(validation.address())
        .ppEnabledLayerNames(stack.pointers(stack.UTF8("VK_LAYER_KHRONOS_validation")))
        .ppEnabledExtensionNames(
            stack.pointers(
                stack.UTF8(EXTDebugUtils.VK_EXT_DEBUG_UTILS_EXTENSION_NAME),
                stack.UTF8(KHRSurface.VK_KHR_SURFACE_EXTENSION_NAME),
            ),
        )
    val pointer = stack.mallocPointer(1)
    assertEquals(VK_SUCCESS, vkCreateInstance(info, null, pointer))
    val instance = VkInstance(pointer[0], info)
    teardown.addFirst { vkDestroyInstance(instance, null) }
    val handle = stack.mallocLong(1)
    assertEquals(VK_SUCCESS, EXTDebugUtils.vkCreateDebugUtilsMessengerEXT(instance, debug, null, handle))
    val messenger = handle[0]
    teardown.addFirst { EXTDebugUtils.vkDestroyDebugUtilsMessengerEXT(instance, messenger, null) }
    return instance
}

private fun beginCommandBuffer(device: VkDevice, pool: Long): VkCommandBuffer = MemoryStack.stackPush().use { stack ->
    val allocate = VkCommandBufferAllocateInfo.calloc(stack).`sType$Default`()
        .commandPool(pool).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1)
    val pointer = stack.mallocPointer(1)
    assertEquals(VK_SUCCESS, vkAllocateCommandBuffers(device, allocate, pointer))
    VkCommandBuffer(pointer[0], device).also {
        assertEquals(VK_SUCCESS, vkBeginCommandBuffer(it, VkCommandBufferBeginInfo.calloc(stack).`sType$Default`()))
    }
}
