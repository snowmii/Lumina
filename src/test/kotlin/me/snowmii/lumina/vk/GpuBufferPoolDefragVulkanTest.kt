package me.snowmii.lumina.vk

import org.junit.Assume.assumeTrue
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.EXTDebugUtils
import org.lwjgl.vulkan.EXTValidationFeatures
import org.lwjgl.vulkan.KHRAccelerationStructure as AS
import org.lwjgl.vulkan.KHRBufferDeviceAddress
import org.lwjgl.vulkan.VK10.*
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
import org.lwjgl.vulkan.VkCopyAccelerationStructureInfoKHR
import org.lwjgl.vulkan.VkDebugUtilsMessengerCallbackDataEXT
import org.lwjgl.vulkan.VkDebugUtilsMessengerCallbackEXT
import org.lwjgl.vulkan.VkDebugUtilsMessengerCreateInfoEXT
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkDeviceCreateInfo
import org.lwjgl.vulkan.VkDeviceOrHostAddressConstKHR
import org.lwjgl.vulkan.VkDeviceOrHostAddressKHR
import org.lwjgl.vulkan.VkDeviceQueueCreateInfo
import org.lwjgl.vulkan.VkExtensionProperties
import org.lwjgl.vulkan.VkInstance
import org.lwjgl.vulkan.VkInstanceCreateInfo
import org.lwjgl.vulkan.VkLayerProperties
import org.lwjgl.vulkan.VkPhysicalDevice
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructureFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceBufferDeviceAddressFeatures
import org.lwjgl.vulkan.VkQueue
import org.lwjgl.vulkan.VkQueueFamilyProperties
import org.lwjgl.vulkan.VkSubmitInfo
import org.lwjgl.vulkan.VkValidationFeaturesEXT
import java.nio.ByteOrder
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GpuBufferPoolDefragVulkanTest {
    @Test
    fun defragmentsRecordsAndBlasPoolsAndFreesEmptyBlocks() {
        assumeTrue("Set LUMINA_TEST_VULKAN=1 to run Vulkan defragmentation GPU test", System.getenv("LUMINA_TEST_VULKAN") == "1")
        withVulkan { context ->
            testRecordBufferDefrag(context)
            testBlasDefrag(context)
            testManyAllocationsPassLatency(context)
        }
    }

    private fun testManyAllocationsPassLatency(context: VulkanContext) {
        val device = context.requireVkDevice()
        val usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK_BUFFER_USAGE_TRANSFER_SRC_BIT or VK_BUFFER_USAGE_TRANSFER_DST_BIT
        val blockSize = 32L shl 20
        val sliceSize = 32L shl 10
        val count = 4096
        GpuBufferPool(device, usage, 16L, "test-defrag-scale", blockSize = blockSize).use { pool ->
            val slices = ArrayList<GpuBufferPool.Slice>(count)
            try {
                repeat(count) { slices += pool.allocate(sliceSize, 16L) }
                val survivors = ArrayList<GpuBufferPool.Slice>()
                for ((i, s) in slices.withIndex()) {
                    if (i % 4 == 0) survivors += s else s.close()
                }
                slices.clear()
                slices.addAll(survivors)
                assertTrue(pool.canStepDefrag())
                var maxPassMs = 0.0
                var passes = 0
                while (pool.canStepDefrag() && passes < 8) {
                    passes++
                    val cmd = context.allocateRecordingCommandBuffer()
                    val t0 = System.nanoTime()
                    val moved = pool.recordDefragPass(16) { slice, oldBuffer, newBuffer ->
                        MemoryStack.stackPush().use { stack ->
                            val copy = VkBufferCopy.calloc(1, stack)
                            copy[0].srcOffset(0L).dstOffset(0L).size(slice.size)
                            vkCmdCopyBuffer(cmd, oldBuffer, newBuffer, copy)
                        }
                        GpuBufferPool.DefragOutcome()
                    }
                    val passMs = (System.nanoTime() - t0) / 1e6
                    maxPassMs = maxOf(maxPassMs, passMs)
                    if (moved > 0) GpuBarriers.afterTransfer(cmd)
                    val token = context.enqueueOnEngineEncoder(cmd)
                    pool.markDefragSubmitted(token)
                    context.waitForDeviceIdle()
                    context.completeAfterDeviceIdle()
                    pool.finishCompletedDefragPass(context.completedToken())
                }
                println("Scale defrag test: $passes passes over ${slices.size} survivors, maxPassMs=${"%.2f".format(maxPassMs)}")
                assertTrue(maxPassMs < 10.0, "defrag pass took ${maxPassMs}ms on ${slices.size} allocations")
            } finally {
                slices.forEach(GpuBufferPool.Slice::close)
            }
        }
    }

    private fun testRecordBufferDefrag(context: VulkanContext) {
        val device = context.requireVkDevice()
        val usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK_BUFFER_USAGE_TRANSFER_SRC_BIT or VK_BUFFER_USAGE_TRANSFER_DST_BIT
        val blockSize = 1L shl 20
        val sliceSize = 128L shl 10
        GpuBufferPool(device, usage, 16L, "test-defrag-records", blockSize = blockSize).use { pool ->
            val slices = ArrayList<Pair<GpuBufferPool.Slice, Int>>()
            val fillCmd = context.allocateRecordingCommandBuffer()
            for (i in 0 until 32) {
                val slice = pool.allocate(sliceSize, 16L)
                val marker = 0x1357_0000 + i
                vkCmdFillBuffer(fillCmd, slice.handle, 0L, sliceSize, marker)
                slices += slice to marker
            }
            GpuBarriers.afterTransfer(fillCmd)
            context.enqueueOnEngineEncoder(fillCmd)
            context.waitForDeviceIdle()
            context.completeAfterDeviceIdle()

            assertTrue(pool.blockCount() >= 4, "expected at least 4 blocks, got ${pool.blockCount()}")
            val initialBlocks = pool.blockCount()
            val initialReserved = pool.reservedBytes()

            val survivors = ArrayList<Pair<GpuBufferPool.Slice, Int>>()
            for ((index, entry) in slices.withIndex()) {
                if (index % 8 == 0) survivors += entry else entry.first.close()
            }
            assertEquals(initialBlocks, pool.blockCount(), "pinned survivors should keep all blocks allocated before defrag")
            assertTrue(pool.canStepDefrag())

            var droppedMidPass = false
            var passes = 0
            while (pool.canStepDefrag() && passes < 16) {
                passes++
                val cmd = context.allocateRecordingCommandBuffer()
                var movedSliceToDrop: GpuBufferPool.Slice? = null
                val moved = pool.recordDefragPass(2) { slice, oldBuffer, newBuffer ->
                    MemoryStack.stackPush().use { stack ->
                        val copy = VkBufferCopy.calloc(1, stack)
                        copy[0].srcOffset(0L).dstOffset(0L).size(slice.size)
                        vkCmdCopyBuffer(cmd, oldBuffer, newBuffer, copy)
                    }
                    if (!droppedMidPass && survivors.size > 1) movedSliceToDrop = slice
                    GpuBufferPool.DefragOutcome()
                }
                if (moved > 0) GpuBarriers.afterTransfer(cmd)
                val token = context.enqueueOnEngineEncoder(cmd)
                pool.markDefragSubmitted(token)
                movedSliceToDrop?.let { target ->
                    if (!droppedMidPass) {
                        droppedMidPass = true
                        survivors.removeIf { it.first === target }
                        target.close()
                    }
                }
                context.waitForDeviceIdle()
                context.completeAfterDeviceIdle()
                pool.finishCompletedDefragPass(context.completedToken())
            }

            assertTrue(pool.blockCount() < initialBlocks, "expected fewer blocks after defrag: ${pool.blockCount()} vs $initialBlocks")
            assertTrue(pool.reservedBytes() < initialReserved, "expected lower reserved bytes after defrag")
            assertTrue(pool.defragBlocksFreed > 0L, "expected VMA to report freed device memory blocks")

            val readback = DeviceBuffer.createHostVisible(device, sliceSize, VK_BUFFER_USAGE_TRANSFER_DST_BIT, preferCached = true)
            try {
                MemoryStack.stackPush().use { stack ->
                    val host = stack.malloc(Int.SIZE_BYTES * 4).order(ByteOrder.nativeOrder())
                    for ((slice, marker) in survivors) {
                        val cmd = context.allocateRecordingCommandBuffer()
                        val copy = VkBufferCopy.calloc(1, stack)
                        copy[0].srcOffset(0L).dstOffset(0L).size(sliceSize)
                        vkCmdCopyBuffer(cmd, slice.handle, readback.handle(), copy)
                        GpuBarriers.memory(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                            VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT)
                        context.enqueueOnEngineEncoder(cmd)
                        context.waitForDeviceIdle()
                        context.completeAfterDeviceIdle()
                        host.clear()
                        readback.read(host)
                        assertEquals(marker, host.getInt(0), "first word must survive relocation")
                        assertEquals(marker, host.getInt(12), "fourth word must survive relocation")
                    }
                }
            } finally {
                readback.close()
                survivors.forEach { it.first.close() }
            }
        }
    }

    private fun testBlasDefrag(context: VulkanContext) {
        val device = context.requireVkDevice()
        val scratchAlignment = VulkanMemory.scratchAlignment(context.requireVkPhysicalDevice())
        val usage = AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR
        val vertices = DeviceBuffer.createHostVisible(
            device, 36L, AS.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR, deviceAddress = true,
        )
        MemoryStack.stackPush().use { stack ->
            val buf = stack.malloc(36).order(ByteOrder.nativeOrder())
            for (v in floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f)) buf.putFloat(v)
            buf.flip()
            vertices.write(buf)
        }
        val sizing = MemoryStack.stackPush().use { stack ->
            val geom = triangleGeometry(stack, vertices.deviceAddress(device))
            val info = blasBuildInfo(stack, geom)
            val sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack)
                .sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_SIZES_INFO_KHR)
            AS.vkGetAccelerationStructureBuildSizesKHR(device, AS.VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR,
                info[0], stack.ints(1), sizes)
            sizes.accelerationStructureSize() to sizes.buildScratchSize()
        }
        val blasBytes = sizing.first
        val scratch = DeviceBuffer.createDeviceLocal(
            device, sizing.second + scratchAlignment, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, deviceAddress = true,
        )
        val scratchAddr = VulkanMemory.alignUp(scratch.deviceAddress(device), scratchAlignment)
        val blockSize = blasBytes * 4L
        try {
            GpuBufferPool(device, usage, 256L, "test-defrag-blas", blockSize = blockSize).use { pool ->
                class Entry(val slice: GpuBufferPool.Slice, var asObj: AccelerationStructure)
                val entries = ArrayList<Entry>()
                val bySlice = HashMap<GpuBufferPool.Slice, Entry>()
                try {
                    val buildCmd = context.allocateRecordingCommandBuffer()
                    GpuBarriers.memory(buildCmd, VK_PIPELINE_STAGE_HOST_BIT,
                        AS.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
                        VK_ACCESS_HOST_WRITE_BIT, AS.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR)
                    for (i in 0 until 16) {
                        val slice = pool.allocate(blasBytes, 256L)
                        val asObj = AccelerationStructure.create(device, slice.buffer, AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
                        MemoryStack.stackPush().use { stack ->
                            val geom = triangleGeometry(stack, vertices.deviceAddress(device))
                            val info = blasBuildInfo(stack, geom)
                                .dstAccelerationStructure(asObj.handle())
                                .scratchData(VkDeviceOrHostAddressKHR.calloc(stack).deviceAddress(scratchAddr))
                            val range = VkAccelerationStructureBuildRangeInfoKHR.calloc(1, stack)
                            range[0].primitiveCount(1)
                            AS.vkCmdBuildAccelerationStructuresKHR(buildCmd, info, stack.pointers(range.address()))
                        }
                        GpuBarriers.afterAccelerationStructureBuild(buildCmd)
                        val entry = Entry(slice, asObj)
                        entries += entry
                        bySlice[slice] = entry
                    }
                    context.enqueueOnEngineEncoder(buildCmd)
                    context.waitForDeviceIdle()
                    context.completeAfterDeviceIdle()

                    val initialBlocks = pool.blockCount()
                    assertTrue(initialBlocks >= 4, "expected at least 4 BLAS blocks, got $initialBlocks")

                    val survivors = ArrayList<Entry>()
                    for ((index, entry) in entries.withIndex()) {
                        if (index % 4 == 0) survivors += entry else {
                            bySlice.remove(entry.slice)
                            entry.asObj.close()
                            entry.slice.close()
                        }
                    }
                    entries.clear()
                    entries.addAll(survivors)
                    assertEquals(initialBlocks, pool.blockCount())
                    assertTrue(pool.canStepDefrag())

                    var passes = 0
                    while (pool.canStepDefrag() && passes < 16) {
                        passes++
                        val cmd = context.allocateRecordingCommandBuffer()
                        val moved = pool.recordDefragPass(2) { slice, _, newBuffer ->
                            val entry = bySlice[slice] ?: return@recordDefragPass null
                            val replacement = AccelerationStructure.createOnHandle(
                                device, newBuffer, slice.size, AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR,
                            )
                            MemoryStack.stackPush().use { stack ->
                                AS.vkCmdCopyAccelerationStructureKHR(cmd, VkCopyAccelerationStructureInfoKHR.calloc(stack)
                                    .sType(AS.VK_STRUCTURE_TYPE_COPY_ACCELERATION_STRUCTURE_INFO_KHR)
                                    .src(entry.asObj.handle()).dst(replacement.handle())
                                    .mode(AS.VK_COPY_ACCELERATION_STRUCTURE_MODE_CLONE_KHR))
                            }
                            val previous = entry.asObj
                            entry.asObj = replacement
                            GpuBufferPool.DefragOutcome(previous::close)
                        }
                        if (moved > 0) GpuBarriers.afterAccelerationStructureBuild(cmd)
                        val token = context.enqueueOnEngineEncoder(cmd)
                        pool.markDefragSubmitted(token)
                        context.waitForDeviceIdle()
                        context.completeAfterDeviceIdle()
                        pool.finishCompletedDefragPass(context.completedToken())
                    }

                    assertTrue(pool.blockCount() < initialBlocks, "expected fewer BLAS blocks after defrag: ${pool.blockCount()} vs $initialBlocks")
                    assertTrue(pool.defragBlocksFreed > 0L)
                    for (entry in entries) assertTrue(entry.asObj.deviceAddress() != 0L)
                } finally {
                    for (entry in entries) {
                        entry.asObj.close()
                        entry.slice.close()
                    }
                }
            }
        } finally {
            scratch.close()
            vertices.close()
        }
    }

    private fun triangleGeometry(stack: MemoryStack, vertexAddress: Long): VkAccelerationStructureGeometryKHR.Buffer =
        VkAccelerationStructureGeometryKHR.calloc(1, stack).also { geom ->
            geom[0].sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_KHR)
                .geometryType(AS.VK_GEOMETRY_TYPE_TRIANGLES_KHR)
            geom[0].geometry().triangles()
                .sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_TRIANGLES_DATA_KHR)
                .vertexFormat(VK_FORMAT_R32G32B32_SFLOAT)
                .vertexData(VkDeviceOrHostAddressConstKHR.calloc(stack).deviceAddress(vertexAddress))
                .vertexStride(12)
                .maxVertex(2)
                .indexType(AS.VK_INDEX_TYPE_NONE_KHR)
        }

    private fun blasBuildInfo(stack: MemoryStack, geom: VkAccelerationStructureGeometryKHR.Buffer) =
        VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack).also { info ->
            info[0].sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
                .type(AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
                .flags(AS.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
                .mode(AS.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
                .geometryCount(1)
                .pGeometries(geom)
        }

    private fun withVulkan(verify: (VulkanContext) -> Unit) {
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
                val layerCount = stack.mallocInt(1)
                assertEquals(VK_SUCCESS, vkEnumerateInstanceLayerProperties(layerCount, null))
                val hasValidation = VkLayerProperties.calloc(layerCount[0]).use { layers ->
                    assertEquals(VK_SUCCESS, vkEnumerateInstanceLayerProperties(layerCount, layers))
                    (0 until layerCount[0]).any { layers[it].layerNameString() == "VK_LAYER_KHRONOS_validation" }
                }

                val debug = VkDebugUtilsMessengerCreateInfoEXT.calloc(stack)
                    .sType(EXTDebugUtils.VK_STRUCTURE_TYPE_DEBUG_UTILS_MESSENGER_CREATE_INFO_EXT)
                    .messageSeverity(EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT)
                    .messageType(EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT or
                        EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT)
                    .pfnUserCallback(callback)
                val validation = VkValidationFeaturesEXT.calloc(stack)
                    .sType(EXTValidationFeatures.VK_STRUCTURE_TYPE_VALIDATION_FEATURES_EXT)
                    .pEnabledValidationFeatures(stack.ints(EXTValidationFeatures.VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT))
                    .pNext(debug.address())
                val app = VkApplicationInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_APPLICATION_INFO)
                    .apiVersion(VK12.VK_API_VERSION_1_2)
                val instanceInfo = VkInstanceCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO)
                    .pApplicationInfo(app)
                if (hasValidation) {
                    instanceInfo.pNext(validation.address())
                        .ppEnabledLayerNames(stack.pointers(stack.UTF8("VK_LAYER_KHRONOS_validation")))
                        .ppEnabledExtensionNames(stack.pointers(stack.UTF8(EXTDebugUtils.VK_EXT_DEBUG_UTILS_EXTENSION_NAME)))
                }
                val pointer = stack.mallocPointer(1)
                assertEquals(VK_SUCCESS, vkCreateInstance(instanceInfo, null, pointer))
                val instance = VkInstance(pointer[0], instanceInfo)
                cleanup.addFirst { vkDestroyInstance(instance, null) }

                val count = stack.mallocInt(1)
                assertEquals(VK_SUCCESS, vkEnumeratePhysicalDevices(instance, count, null))
                val devices = stack.mallocPointer(count[0])
                assertEquals(VK_SUCCESS, vkEnumeratePhysicalDevices(instance, count, devices))
                val required = setOf(
                    AS.VK_KHR_ACCELERATION_STRUCTURE_EXTENSION_NAME,
                    "VK_KHR_deferred_host_operations",
                    KHRBufferDeviceAddress.VK_KHR_BUFFER_DEVICE_ADDRESS_EXTENSION_NAME,
                )
                val physical = (0 until count[0]).map { VkPhysicalDevice(devices[it], instance) }.firstOrNull { candidate ->
                    val extCount = stack.mallocInt(1)
                    vkEnumerateDeviceExtensionProperties(candidate, null as String?, extCount, null)
                    VkExtensionProperties.calloc(extCount[0]).use { props ->
                        vkEnumerateDeviceExtensionProperties(candidate, null as String?, extCount, props)
                        val available = (0 until extCount[0]).map { props[it].extensionNameString() }.toSet()
                        required.all(available::contains)
                    }
                } ?: run {
                    assumeTrue("No Vulkan device with VK_KHR_acceleration_structure", false)
                    return
                }
                vkGetPhysicalDeviceQueueFamilyProperties(physical, count, null)
                val families = VkQueueFamilyProperties.calloc(count[0], stack)
                vkGetPhysicalDeviceQueueFamilyProperties(physical, count, families)
                val family = (0 until count[0]).first { families[it].queueFlags() and VK_QUEUE_GRAPHICS_BIT != 0 }

                val bdaFeature = VkPhysicalDeviceBufferDeviceAddressFeatures.calloc(stack)
                    .sType(VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_BUFFER_DEVICE_ADDRESS_FEATURES)
                    .bufferDeviceAddress(true)
                val asFeature = VkPhysicalDeviceAccelerationStructureFeaturesKHR.calloc(stack)
                    .sType(AS.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ACCELERATION_STRUCTURE_FEATURES_KHR)
                    .accelerationStructure(true)
                    .pNext(bdaFeature.address())
                val queueInfo = VkDeviceQueueCreateInfo.calloc(1, stack)
                    .sType(VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO)
                    .queueFamilyIndex(family)
                    .pQueuePriorities(stack.floats(1f))
                val extPointers = stack.mallocPointer(required.size)
                required.forEachIndexed { idx, name -> extPointers.put(idx, stack.UTF8(name)) }
                val deviceInfo = VkDeviceCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO)
                    .pNext(asFeature.address())
                    .pQueueCreateInfos(queueInfo)
                    .ppEnabledExtensionNames(extPointers)
                assertEquals(VK_SUCCESS, vkCreateDevice(physical, deviceInfo, null, pointer))
                val device = VkDevice(pointer[0], physical, deviceInfo)
                cleanup.addFirst { vkDestroyDevice(device, null) }
                VulkanMemory.createAllocator(device)
                cleanup.addFirst { VulkanMemory.destroyAllocator(device) }
                vkGetDeviceQueue(device, family, 0, pointer)
                val queue = VkQueue(pointer[0], device)

                val poolInfo = VkCommandPoolCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
                    .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                    .queueFamilyIndex(family)
                val poolHandle = stack.mallocLong(1)
                assertEquals(VK_SUCCESS, vkCreateCommandPool(device, poolInfo, null, poolHandle))
                val commandPool = poolHandle[0]
                cleanup.addFirst { vkDestroyCommandPool(device, commandPool, null) }

                val retirements = ArrayList<Runnable>()
                val context = VulkanContext.fromCapturedDevice(
                    physical, device, queue.address(), family,
                    {
                        MemoryStack.stackPush().use { s ->
                            val alloc = VkCommandBufferAllocateInfo.calloc(s)
                                .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                                .commandPool(commandPool).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1)
                            val out = s.mallocPointer(1)
                            assertEquals(VK_SUCCESS, vkAllocateCommandBuffers(device, alloc, out))
                            val cmd = VkCommandBuffer(out[0], device)
                            val begin = VkCommandBufferBeginInfo.calloc(s)
                                .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                                .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)
                            assertEquals(VK_SUCCESS, vkBeginCommandBuffer(cmd, begin))
                            cmd
                        }
                    },
                    { cmd ->
                        MemoryStack.stackPush().use { s ->
                            assertEquals(VK_SUCCESS, vkEndCommandBuffer(cmd))
                            val submit = VkSubmitInfo.calloc(s).sType(VK_STRUCTURE_TYPE_SUBMIT_INFO)
                                .pCommandBuffers(s.pointers(cmd.address()))
                            assertEquals(VK_SUCCESS, vkQueueSubmit(queue, submit, VK_NULL_HANDLE))
                            assertEquals(VK_SUCCESS, vkQueueWaitIdle(queue))
                            vkFreeCommandBuffers(device, commandPool, cmd)
                            val pending = ArrayList(retirements)
                            retirements.clear()
                            pending.forEach(Runnable::run)
                        }
                    },
                    { retirements += it },
                )
                verify(context)
            } finally {
                cleanup.forEach { it() }
                callback.free()
            }
        }
        assertTrue(errors.isEmpty(), errors.joinToString("\n"))
    }
}
