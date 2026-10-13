package me.snowmii.lumina.engine.material

import me.snowmii.vklib.api.DeviceBuffer
import me.snowmii.vklib.api.VulkanMemory
import org.junit.Assume.assumeTrue
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.EXTDebugUtils
import org.lwjgl.vulkan.EXTValidationFeatures
import org.lwjgl.vulkan.VK11
import org.lwjgl.vulkan.VkApplicationInfo
import org.lwjgl.vulkan.VkBufferImageCopy
import org.lwjgl.vulkan.VkClearColorValue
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
import org.lwjgl.vulkan.VkImageCreateInfo
import org.lwjgl.vulkan.VkImageMemoryBarrier
import org.lwjgl.vulkan.VkImageSubresourceRange
import org.lwjgl.vulkan.VkInstance
import org.lwjgl.vulkan.VkInstanceCreateInfo
import org.lwjgl.vulkan.VkMemoryAllocateInfo
import org.lwjgl.vulkan.VkMemoryBarrier
import org.lwjgl.vulkan.VkMemoryRequirements
import org.lwjgl.vulkan.VkPhysicalDevice
import org.lwjgl.vulkan.VkQueue
import org.lwjgl.vulkan.VkQueueFamilyProperties
import org.lwjgl.vulkan.VkSubmitInfo
import org.lwjgl.vulkan.VkValidationFeaturesEXT
import org.lwjgl.vulkan.VK10.VK_ACCESS_HOST_READ_BIT
import org.lwjgl.vulkan.VK10.VK_ACCESS_TRANSFER_WRITE_BIT
import org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT
import org.lwjgl.vulkan.VK10.VK_COMMAND_BUFFER_LEVEL_PRIMARY
import org.lwjgl.vulkan.VK10.VK_FALSE
import org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_UNORM
import org.lwjgl.vulkan.VK10.VK_IMAGE_ASPECT_COLOR_BIT
import org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_GENERAL
import org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_UNDEFINED
import org.lwjgl.vulkan.VK10.VK_IMAGE_TILING_OPTIMAL
import org.lwjgl.vulkan.VK10.VK_IMAGE_TYPE_2D
import org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT
import org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT
import org.lwjgl.vulkan.VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT
import org.lwjgl.vulkan.VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT
import org.lwjgl.vulkan.VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT
import org.lwjgl.vulkan.VK10.VK_NULL_HANDLE
import org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_HOST_BIT
import org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT
import org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_TRANSFER_BIT
import org.lwjgl.vulkan.VK10.VK_QUEUE_FAMILY_IGNORED
import org.lwjgl.vulkan.VK10.VK_QUEUE_GRAPHICS_BIT
import org.lwjgl.vulkan.VK10.VK_SAMPLE_COUNT_1_BIT
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_APPLICATION_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_SUBMIT_INFO
import org.lwjgl.vulkan.VK10.VK_SUCCESS
import org.lwjgl.vulkan.VK10.vkAllocateCommandBuffers
import org.lwjgl.vulkan.VK10.vkAllocateMemory
import org.lwjgl.vulkan.VK10.vkBeginCommandBuffer
import org.lwjgl.vulkan.VK10.vkBindImageMemory
import org.lwjgl.vulkan.VK10.vkCmdClearColorImage
import org.lwjgl.vulkan.VK10.vkCmdCopyImageToBuffer
import org.lwjgl.vulkan.VK10.vkCmdPipelineBarrier
import org.lwjgl.vulkan.VK10.vkCreateCommandPool
import org.lwjgl.vulkan.VK10.vkCreateDevice
import org.lwjgl.vulkan.VK10.vkCreateImage
import org.lwjgl.vulkan.VK10.vkCreateInstance
import org.lwjgl.vulkan.VK10.vkDestroyCommandPool
import org.lwjgl.vulkan.VK10.vkDestroyDevice
import org.lwjgl.vulkan.VK10.vkDestroyImage
import org.lwjgl.vulkan.VK10.vkDestroyInstance
import org.lwjgl.vulkan.VK10.vkEndCommandBuffer
import org.lwjgl.vulkan.VK10.vkEnumeratePhysicalDevices
import org.lwjgl.vulkan.VK10.vkFreeMemory
import org.lwjgl.vulkan.VK10.vkGetDeviceQueue
import org.lwjgl.vulkan.VK10.vkGetImageMemoryRequirements
import org.lwjgl.vulkan.VK10.vkGetPhysicalDeviceQueueFamilyProperties
import org.lwjgl.vulkan.VK10.vkQueueSubmit
import org.lwjgl.vulkan.VK10.vkQueueWaitIdle
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Opt in with LUMINA_TEST_VULKAN=1; exercises the production batch with synchronization validation. */
class PbrAtlasVulkanTest {
    @Test
    fun changedFramesPreserveEveryMipAndNeighborAcrossArrayLayers() {
        assumeTrue(System.getenv("LUMINA_TEST_VULKAN") == "1")
        val errors = Collections.synchronizedList(ArrayList<String>())
        val cleanup = ArrayDeque<() -> Unit>()
        val callback = VkDebugUtilsMessengerCallbackEXT.create { severity, _, data, _ ->
            if (severity and EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT != 0) {
                errors += VkDebugUtilsMessengerCallbackDataEXT.create(data).pMessageString()
            }
            VK_FALSE
        }
        try {
            MemoryStack.stackPush().use { stack ->
                val gpu = createGpu(stack, cleanup, callback)
                val cmd = gpu.cmd
                fun clear(image: Long, mips: Int, value: Float) = gpu.clear(image, mips, value)
                val destination = gpu.image(32, 16, 3, 3)
                gpu.clear(destination, 3, 0f, 3)
                val copies = listOf(3, 1, 2).mapIndexed { layer, mips ->
                    val source = gpu.image(8, 8, mips)
                    clear(source, mips, 1f)
                    PbrAtlasCopy(source, destination, 8, 4, 8, 8, mips, layer)
                }
                copyPbrAtlasFrames(cmd, copies)
                val allMips = copies.map { it.copy(mipLevels = 3) }
                val readbackSize = allMips.sumOf { copy ->
                    (0..<copy.mipLevels).sumOf { level -> (32 shr level) * (16 shr level) * 4L }
                }
                val readback = DeviceBuffer.create(gpu.device, gpu.physical, readbackSize, VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                    VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, false)
                cleanup.addFirst { readback.destroy(gpu.device) }
                gpu.recordReadback(allMips, readback)
                // Give each layer different contents at identical UVs, then animate only layer 1.
                copies.forEach { clear(it.source, it.mipLevels, 0.25f * (it.layer + 1)) }
                copyPbrAtlasFrames(cmd, copies)
                gpu.recordReadback(allMips, readback)
                clear(copies[1].source, copies[1].mipLevels, 0.875f)
                copyPbrAtlasFrames(cmd, listOf(copies[1]))
                gpu.recordReadback(allMips, readback)
                val hostBarrier = VkMemoryBarrier.calloc(1, stack)
                hostBarrier[0].sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER).srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_HOST_READ_BIT)
                vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                    0, hostBarrier, null, null)
                assertEquals(VK_SUCCESS, vkEndCommandBuffer(cmd))
                val submit = VkSubmitInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_SUBMIT_INFO)
                    .pCommandBuffers(stack.pointers(cmd.address()))
                assertEquals(VK_SUCCESS, vkQueueSubmit(gpu.queue, submit, VK_NULL_HANDLE))
                assertEquals(VK_SUCCESS, vkQueueWaitIdle(gpu.queue))
                val result = MemoryUtil.memAlloc(readbackSize.toInt())
                try {
                    readback.read(gpu.device, result)
                    assertAtlasPixels(result, copies)
                } finally {
                    MemoryUtil.memFree(result)
                }
            }
        } finally {
            cleanup.forEach { it() }
            callback.free()
        }
        assertTrue(errors.isEmpty(), errors.joinToString("\n"))
    }

    private fun assertAtlasPixels(result: java.nio.ByteBuffer, copies: List<PbrAtlasCopy>) {
        var byteOffset = 0
        for (copy in copies) for (level in 0..<3) {
            assertMipPixels(result, byteOffset, copy, level)
            byteOffset += (32 shr level) * (16 shr level) * 4
        }
    }

    private fun assertMipPixels(result: java.nio.ByteBuffer, byteOffset: Int, copy: PbrAtlasCopy, level: Int) {
        val width = 32 shr level
        val height = 16 shr level
        val x0 = copy.x shr level
        val y0 = copy.y shr level
        for (y in 0..<height) for (x in 0..<width) {
            val expected = if (level < copy.mipLevels && x in x0..<x0 + (8 shr level) &&
                y in y0..<y0 + (8 shr level)) listOf(64, 223, 191)[copy.layer] else 0
            for (channel in 0..<4) assertEquals(expected,
                result.get(byteOffset + (y * width + x) * 4 + channel).toInt() and 255,
                "layer=${copy.layer} mip=$level texel=($x,$y) channel=$channel")
        }
    }

    private fun createGpu(
        stack: MemoryStack,
        cleanup: ArrayDeque<() -> Unit>,
        callback: VkDebugUtilsMessengerCallbackEXT,
    ): TestGpu {
        val debug = VkDebugUtilsMessengerCreateInfoEXT.calloc(stack)
            .sType(EXTDebugUtils.VK_STRUCTURE_TYPE_DEBUG_UTILS_MESSENGER_CREATE_INFO_EXT)
            .messageSeverity(EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT)
            .messageType(EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT).pfnUserCallback(callback)
        val validation = VkValidationFeaturesEXT.calloc(stack)
            .sType(EXTValidationFeatures.VK_STRUCTURE_TYPE_VALIDATION_FEATURES_EXT)
            .pEnabledValidationFeatures(stack.ints(
                EXTValidationFeatures.VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT))
            .pNext(debug.address())
        val app = VkApplicationInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_APPLICATION_INFO)
            .apiVersion(VK11.VK_API_VERSION_1_1)
        val instanceInfo = VkInstanceCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO)
            .pApplicationInfo(app).pNext(validation.address())
            .ppEnabledLayerNames(stack.pointers(stack.UTF8("VK_LAYER_KHRONOS_validation")))
            .ppEnabledExtensionNames(stack.pointers(stack.UTF8("VK_EXT_debug_utils")))
        val pointer = stack.mallocPointer(1)
        assertEquals(VK_SUCCESS, vkCreateInstance(instanceInfo, null, pointer))
        val instance = VkInstance(pointer[0], instanceInfo)
        cleanup.addFirst { vkDestroyInstance(instance, null) }
        val handle = stack.mallocLong(1)
        assertEquals(VK_SUCCESS, EXTDebugUtils.vkCreateDebugUtilsMessengerEXT(instance, debug, null, handle))
        val messenger = handle[0]
        cleanup.addFirst { EXTDebugUtils.vkDestroyDebugUtilsMessengerEXT(instance, messenger, null) }
        val count = stack.mallocInt(1)
        vkEnumeratePhysicalDevices(instance, count, null)
        val devices = stack.mallocPointer(count[0])
        vkEnumeratePhysicalDevices(instance, count, devices)
        val physical = VkPhysicalDevice(devices[0], instance)
        vkGetPhysicalDeviceQueueFamilyProperties(physical, count, null)
        val families = VkQueueFamilyProperties.calloc(count[0], stack)
        vkGetPhysicalDeviceQueueFamilyProperties(physical, count, families)
        val family = (0 until count[0]).first { families[it].queueFlags() and VK_QUEUE_GRAPHICS_BIT != 0 }
        val queueInfo = VkDeviceQueueCreateInfo.calloc(1, stack)
        queueInfo[0].sType(VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO).queueFamilyIndex(family)
            .pQueuePriorities(stack.floats(1f))
        val deviceInfo = VkDeviceCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO)
            .pQueueCreateInfos(queueInfo)
        assertEquals(VK_SUCCESS, vkCreateDevice(physical, deviceInfo, null, pointer))
        val device = VkDevice(pointer[0], physical, deviceInfo)
        cleanup.addFirst { vkDestroyDevice(device, null) }
        vkGetDeviceQueue(device, family, 0, pointer)
        val queue = VkQueue(pointer[0], device)
        val poolInfo = VkCommandPoolCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
            .queueFamilyIndex(family)
        assertEquals(VK_SUCCESS, vkCreateCommandPool(device, poolInfo, null, handle))
        val pool = handle[0]
        cleanup.addFirst { vkDestroyCommandPool(device, pool, null) }
        val allocation = VkCommandBufferAllocateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO).commandPool(pool)
            .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1)
        assertEquals(VK_SUCCESS, vkAllocateCommandBuffers(device, allocation, pointer))
        val cmd = VkCommandBuffer(pointer[0], device)
        assertEquals(VK_SUCCESS, vkBeginCommandBuffer(cmd,
            VkCommandBufferBeginInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)))

        return TestGpu(stack, cleanup, device, physical, queue, cmd)
    }

    private class TestGpu(
        val stack: MemoryStack,
        val cleanup: ArrayDeque<() -> Unit>,
        val device: VkDevice,
        val physical: VkPhysicalDevice,
        val queue: VkQueue,
        val cmd: VkCommandBuffer,
    ) {
        private val handle = stack.mallocLong(1)

        fun recordReadback(copies: List<PbrAtlasCopy>, readback: DeviceBuffer) {
            val regions = VkBufferImageCopy.calloc(3, stack)
            var offset = 0L
            for (copy in copies) {
                regions.limit(copy.mipLevels)
                for (level in 0..<copy.mipLevels) {
                    regions[level].bufferOffset(offset)
                    regions[level].imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                        .mipLevel(level).baseArrayLayer(copy.layer).layerCount(1)
                    regions[level].imageExtent().set(32 shr level, 16 shr level, 1)
                    offset += (32 shr level) * (16 shr level) * 4L
                }
                vkCmdCopyImageToBuffer(cmd, copy.destination, VK_IMAGE_LAYOUT_GENERAL, readback.handle(), regions)
            }
        }

        fun image(width: Int, height: Int, mips: Int, layers: Int = 1): Long {
            val info = VkImageCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                .imageType(VK_IMAGE_TYPE_2D).format(VK_FORMAT_R8G8B8A8_UNORM).mipLevels(mips)
                .arrayLayers(layers).samples(VK_SAMPLE_COUNT_1_BIT).tiling(VK_IMAGE_TILING_OPTIMAL)
                .usage(VK_IMAGE_USAGE_TRANSFER_SRC_BIT or VK_IMAGE_USAGE_TRANSFER_DST_BIT)
            info.extent().set(width, height, 1)
            assertEquals(VK_SUCCESS, vkCreateImage(device, info, null, handle))
            val image = handle[0]
            val requirements = VkMemoryRequirements.calloc(stack)
            vkGetImageMemoryRequirements(device, image, requirements)
            val memoryInfo = VkMemoryAllocateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                .allocationSize(requirements.size()).memoryTypeIndex(VulkanMemory.findMemoryType(
                    physical, requirements.memoryTypeBits(), VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT))
            assertEquals(VK_SUCCESS, vkAllocateMemory(device, memoryInfo, null, handle))
            val memory = handle[0]
            cleanup.addFirst { vkDestroyImage(device, image, null); vkFreeMemory(device, memory, null) }
            assertEquals(VK_SUCCESS, vkBindImageMemory(device, image, memory, 0))
            val barrier = VkImageMemoryBarrier.calloc(1, stack)
            barrier[0].sType(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER).image(image)
                .oldLayout(VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK_IMAGE_LAYOUT_GENERAL)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
            barrier[0].subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(mips).layerCount(layers)
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                0, null, null, barrier)
            return image
        }
        fun clear(image: Long, mips: Int, value: Float, layers: Int = 1) {
            val range = VkImageSubresourceRange.calloc(1, stack)
            range[0].aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(mips).layerCount(layers)
            val color = VkClearColorValue.calloc(stack)
            for (channel in 0..<4) color.float32(channel, value)
            vkCmdClearColorImage(cmd, image, VK_IMAGE_LAYOUT_GENERAL, color, range)
        }

    }
}
