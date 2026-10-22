package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.geometry.GeometryStore
import me.snowmii.lumina.engine.geometry.PackedTrianglesBuilder
import me.snowmii.lumina.engine.geometry.SectionGeometry
import me.snowmii.lumina.vk.VulkanAlignments
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.DeviceBuffer
import org.junit.Assume.assumeTrue
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.*
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.KHRAccelerationStructure.*
import org.lwjgl.vulkan.EXTOpacityMicromap.*
import java.util.Collections
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Exercises the production upload, BLAS, combined TLAS and retirement path with synchronization validation. */
class DynamicSceneVulkanTest {
    @Test
    fun dynamicFramesReplaceWithoutChangingTerrainOwnership() {
        assumeTrue(System.getenv("LUMINA_TEST_VULKAN") == "1")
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
                    .apiVersion(VK13.VK_API_VERSION_1_3)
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
                    .ppEnabledExtensionNames(stack.pointers(stack.UTF8("VK_KHR_acceleration_structure"),
                        stack.UTF8("VK_KHR_deferred_host_operations"), stack.UTF8("VK_KHR_ray_query"),
                        stack.UTF8("VK_EXT_opacity_micromap")))
                assertEquals(VK_SUCCESS, vkCreateDevice(physical, deviceInfo, null, pointer))
                val device = VkDevice(pointer[0], physical, deviceInfo)
                cleanup.addFirst { vkDestroyDevice(device, null) }
                vkGetDeviceQueue(device, family, 0, pointer)
                val queue = VkQueue(pointer[0], device)
                val alignments = VulkanAlignments.query(device, physical)
                BlasSizer.setContext(device, physical, alignments)
                cleanup.addFirst { BlasSizer.clear() }
                val poolInfo = VkCommandPoolCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
                    .queueFamilyIndex(family).flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                assertEquals(VK_SUCCESS, vkCreateCommandPool(device, poolInfo, null, handle))
                val pool = handle[0]
                cleanup.addFirst { vkDestroyCommandPool(device, pool, null) }
                val allocate = VkCommandBufferAllocateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                    .commandPool(pool).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1)
                var overlapSubmissions = false
                val pendingCommands = ArrayList<VkCommandBuffer>()
                val pendingCompletions = ArrayDeque<Runnable>()
                fun completePending() {
                    while (pendingCompletions.isNotEmpty()) pendingCompletions.removeFirst().run()
                    for (command in pendingCommands) vkFreeCommandBuffers(device, pool, command)
                    pendingCommands.clear()
                }
                cleanup.addFirst {
                    vkQueueWaitIdle(queue)
                    completePending()
                }

                val context = VulkanContext.fromCapturedDevice(
                    instance.address(), physical, device, queue.address(), family, 0, family, 0,
                    {
                        MemoryStack.stackPush().use { frameStack ->
                            assertEquals(VK_SUCCESS, vkAllocateCommandBuffers(device, allocate, pointer))
                            val cmd = VkCommandBuffer(pointer[0], device)
                            assertEquals(VK_SUCCESS, vkBeginCommandBuffer(cmd,
                                VkCommandBufferBeginInfo.calloc(frameStack).sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)))
                            cmd
                        }
                    },
                    { submitted ->
                        assertEquals(VK_SUCCESS, vkEndCommandBuffer(submitted))
                        MemoryStack.stackPush().use { frameStack ->
                            val submit = VkSubmitInfo.calloc(1, frameStack)
                            submit[0].sType(VK_STRUCTURE_TYPE_SUBMIT_INFO).pCommandBuffers(frameStack.pointers(submitted.address()))
                            assertEquals(VK_SUCCESS, vkQueueSubmit(queue, submit, 0L))
                        }
                        pendingCommands += submitted
                        if (!overlapSubmissions) assertEquals(VK_SUCCESS, vkQueueWaitIdle(queue))
                    },
                    {
                        pendingCompletions.addLast(it)
                        if (!overlapSubmissions) completePending()
                    },
                )
                me.snowmii.lumina.engine.gi.RrDisocclusionVulkanChecks.runWithInputs(context,
                    { vkFreeCommandBuffers(device, pool, it) },
                    { body ->
                        overlapSubmissions = true
                        try { body() } finally {
                            assertEquals(VK_SUCCESS, vkQueueWaitIdle(queue))
                            overlapSubmissions = false
                            completePending()
                        }
                    })
                // A 32-chunk scene must fit when sparse, without reserving a full cube's TLAS tables.
                val scene = SceneAcceleration(context, persistentArenaBytes = 64L * 1024 * 1024,
                    terrainRecordBudgetNanos = Long.MAX_VALUE, initialTerrainCapacity = 64)
                cleanup.addFirst { scene.close() }
                val dynamicSizing = BlasSizer.queryDynamicSizing(1)
                assertEquals(BlasSizer.querySizing(intArrayOf(1), 0, fastBuild = true), dynamicSizing)
                assertSame(dynamicSizing, BlasSizer.queryDynamicSizing(1))
                assertNotSame(dynamicSizing, BlasSizer.queryDynamicSizing(2))
                BlasSizer.setContext(device, physical, alignments)
                assertNotSame(dynamicSizing, BlasSizer.queryDynamicSizing(1))
                fun packet(dynamic: Boolean, revision: Int, x: Float, z: Float = 0f,
                    emission: Float = if (dynamic) 0f else 1f, layer: Int = 2, extent: Float = 1f): SectionBuildPacket {
                    val vertices = floatArrayOf(x, 0f, z, x + extent, 0f, z, x, extent, z)
                    val packed = PackedTrianglesBuilder(1).apply {
                        appendTri(vertices, floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f), FloatArray(9) { 1f },
                            0, 1, 2, layer == 0, layer == 1, emission, 0, layer == 2)
                    }.buildHw()
                    val accel = packHwSectionAccel(packed)
                    // Terrain packs no vertex alpha; dynamic capture supplies it in frame.w.
                    if (dynamic) accel.attrs[11] = accel.attrs[11] or 0xff000000.toInt()
                    val geometry = SectionGeometry.EMPTY
                    val prepared = prepareBlas(accel)
                    val sizing = if (dynamic) BlasSizer.queryDynamicSizing(prepared.triangleCount) else
                        BlasSizer.querySizing(prepared.geometryCounts, 0)
                            return SectionBuildPacket(7L, GeometryStore.epoch(), 0, 0, 0, accel, prepared,
                        revision.toLong(), revision = revision, sizing = sizing,
                        cost = BlasSizer.computeCost(prepared, accel.attrs.size, sizing),
                        dynamic = dynamic, textureWords = if (dynamic) intArrayOf(1, 1, -1) else null)
                }
                fun sync(terrain: List<SectionBuildPacket>, dynamic: List<SectionBuildPacket>, cameraX: Int = 0, retires: List<Long> = emptyList()) {
                    scene.beginFrame()
                    val buffer = context.allocateRecordingCommandBuffer()
                    assertTrue(scene.sync(terrain, retires, cameraX, 0, 0, 32, buffer, dynamic))
                    scene.markTransactionEnqueued(context.enqueueOnEngineEncoder(buffer))
                    scene.commitUploads()
                }
                fun bufferBytes(handle: Long, offset: Long, size: Int = 88): ByteArray = MemoryStack.stackPush().use { stack ->
                    val readback = DeviceBuffer.create(device, physical, size.toLong(), VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                        VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, false)
                    try {
                        val buffer = context.allocateRecordingCommandBuffer()
                        val before = VkMemoryBarrier.calloc(1, stack)
                        before[0].sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER)
                            .srcAccessMask(VK_ACCESS_MEMORY_WRITE_BIT).dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT)
                        vkCmdPipelineBarrier(buffer, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                            0, before, null, null)
                        val copy = VkBufferCopy.calloc(1, stack)
                        copy[0].srcOffset(offset).dstOffset(0).size(size.toLong())
                        vkCmdCopyBuffer(buffer, handle, readback.handle(), copy)
                        val after = VkMemoryBarrier.calloc(1, stack)
                        after[0].sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER)
                            .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(VK_ACCESS_HOST_READ_BIT)
                        vkCmdPipelineBarrier(buffer, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                            0, after, null, null)
                        context.enqueueOnEngineEncoder(buffer)
                        val host = org.lwjgl.system.MemoryUtil.memAlloc(size)
                        try {
                            readback.read(device, host)
                            return@use ByteArray(size).also { host.get(it) }
                        } finally {
                            org.lwjgl.system.MemoryUtil.memFree(host)
                        }
                    } finally {
                        readback.destroy(device)
                    }
                }
                fun terrainRecord(recordOffset: Long = 0L): ByteArray =
                    bufferBytes(scene.geometryTableHandle(), scene.geometryTableOffset() + recordOffset)
                fun instanceDescriptor(index: Int): ByteArray {
                    val slotIndex = SceneAcceleration::class.java.getDeclaredField("committedFrameSlot")
                        .apply { isAccessible = true }.getInt(scene)
                    val slots = SceneAcceleration::class.java.getDeclaredField("frameSlots")
                        .apply { isAccessible = true }.get(scene) as Array<*>
                    val slot = requireNotNull(slots[slotIndex])
                    val instances = slot.javaClass.getDeclaredField("instancesBuf")
                        .apply { isAccessible = true }.get(slot) as GpuBufferArena.Slice
                    return bufferBytes(instances.handle(), instances.offset + index * 64L).copyOf(64)
                }
                // Initialize every physical table with terrain alone before dynamic entries
                // appear, exercising late allocation of the dynamic suffix on reused slots.
                sync(listOf(packet(false, 1, 0f)), emptyList())
                assertEquals(1, scene.terrainBuildTriangles)
                assertTrue(scene.terrainBuildNanos > 0L)
                repeat(SceneAcceleration.TLAS_RING_SIZE) { sync(emptyList(), emptyList(), cameraX = it + 1) }
                // Deliberately collide IDs: dynamic IDs are never terrain section/group keys.
                sync(listOf(packet(false, 1, 0f)), listOf(packet(true, 1, 2f)))
                assertEquals(0, scene.terrainBuildTriangles)
                assertEquals(0L, scene.terrainBuildNanos)
                assertEquals(setOf(7L), scene.residentKeys())
                assertEquals(2, scene.debugSnapshot().tlasInstanceCount)
                assertTrue(scene.hasDynamicGeometry())
                var terrainKeys = scene.residentKeys()
                val originalTerrainRecord = terrainRecord()
                val directRecord = ByteBuffer.wrap(originalTerrainRecord).order(ByteOrder.nativeOrder())
                assertEquals(0L, directRecord.getLong(0)) // No redundant per-triangle reference upload.
                assertTrue(directRecord.getLong(16) != 0L)
                assertEquals(0L, directRecord.getLong(24)) // No canonical shading upload.
                assertTrue(directRecord.getInt(56) and SceneAcceleration.GEOMETRY_FLAG_DIRECT != 0)
                assertEquals(0, directRecord.getInt(76))
                assertEquals(0L, directRecord.getLong(32))
                scene.pinCommittedScene().use { oldFrame ->
                    sync(emptyList(), listOf(packet(true, 2, 3f)))
                    assertSame(terrainKeys, scene.residentKeys())
                    assertTrue(scene.isResidentUpToDate(7L, 1))
                    assertEquals(3f, scene.debugSnapshot().blases.last().triangleVertices[0])
                    oldFrame.markSubmitted(context.lastSubmittedToken())
                }
                // Revisit every slot, including a camera-origin change. Static metadata
                // must survive dynamic replacement and partial buffer uploads.
                repeat(SceneAcceleration.TLAS_RING_SIZE * 3) { frame ->
                    sync(emptyList(), listOf(packet(true, frame + 10, 3f)), cameraX = frame / 4)
                    assertContentEquals(originalTerrainRecord, terrainRecord())
                }
                // Both rollback paths preserve the shared static owner.
                for (enqueued in listOf(false, true)) {
                    scene.beginFrame()
                    val buffer = context.allocateRecordingCommandBuffer()
                    assertTrue(scene.sync(listOf(packet(false, 2, 10f)), emptyList(), 0, 0, 0, 32,
                        buffer, listOf(packet(true, 3, 11f))))
                    assertEquals(1, scene.terrainBuildTriangles)
                    assertTrue(scene.terrainBuildNanos > 0L)
                    if (enqueued) scene.markTransactionEnqueued(context.enqueueOnEngineEncoder(buffer))
                    scene.abandonUploads()
                    assertSame(terrainKeys, scene.residentKeys())
                    assertTrue(scene.isResidentUpToDate(7L, 1))
                    assertEquals(3f, scene.debugSnapshot().blases.last().triangleVertices[0])
                }
                repeat(SceneAcceleration.TLAS_RING_SIZE) {
                    sync(emptyList(), listOf(packet(true, 30 + it, 3f)))
                    assertContentEquals(originalTerrainRecord, terrainRecord())
                }
                val rigid = packet(true, 50, 0f).copy(dynamicRigid = true,
                    dynamicTransform = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f))
                sync(emptyList(), listOf(rigid))
                val rigidRecord = terrainRecord(scene.dynamicGeometryTableOffset())
                val rigidBlasAddress = scene.dynamicBlasAddress(rigid.key)
                assertTrue(rigidBlasAddress != 0L)
                assertFalse(scene.dynamicInputsChanged(listOf(rigid.copy(dynamicTransform = rigid.dynamicTransform!!.copyOf()))))
                val unchangedBuffer = context.allocateRecordingCommandBuffer()
                assertFalse(scene.sync(emptyList(), emptyList(), 0, 0, 0, 32, unchangedBuffer, listOf(rigid)))
                context.enqueueOnEngineEncoder(unchangedBuffer)
                assertEquals(rigidBlasAddress, scene.dynamicBlasAddress(rigid.key))
                assertTrue(scene.dynamicInputsChanged(listOf(rigid.copy(revision = rigid.revision + 1))))
                assertTrue(scene.dynamicInputsChanged(listOf(rigid.copy(sectionX = 1))))
                assertTrue(scene.dynamicInputsChanged(emptyList()))
                scene.pinCommittedScene().use { priorFrame ->
                    repeat(SceneAcceleration.TLAS_RING_SIZE * 2) { frame ->
                        val transform = rigid.dynamicTransform!!.copyOf().apply { this[3] = frame + 0.5f }
                        sync(emptyList(), listOf(rigid.copy(dynamicTransform = transform)))
                        val reused = terrainRecord(scene.dynamicGeometryTableOffset())
                        assertEquals(rigidBlasAddress, scene.dynamicBlasAddress(rigid.key))
                        // The direct fallback-record pointer survives rigid transforms.
                        assertContentEquals(rigidRecord.copyOfRange(16, 24), reused.copyOfRange(16, 24))
                        assertContentEquals(originalTerrainRecord, terrainRecord())
                    }
                    priorFrame.markSubmitted(context.lastSubmittedToken())
                }
                // Actual deformation changes revision and must replace the GPU payload.
                sync(emptyList(), listOf(packet(true, 51, 1f).copy(dynamicRigid = true,
                    dynamicTransform = rigid.dynamicTransform)))
                assertTrue(rigidBlasAddress != scene.dynamicBlasAddress(rigid.key))
                assertFalse(rigidRecord.copyOfRange(16, 24).contentEquals(
                    terrainRecord(scene.dynamicGeometryTableOffset()).copyOfRange(16, 24)))
                // Empty current frame removes a despawned object and preserves terrain.
                sync(emptyList(), emptyList(), cameraX = 1)
                assertSame(terrainKeys, scene.residentKeys())
                assertFalse(scene.hasDynamicGeometry())
                assertEquals(1, scene.debugSnapshot().tlasInstanceCount)
                scene.pinCommittedScene().use { oldTerrain ->
                    sync(listOf(packet(false, 2, 5f)), emptyList(), cameraX = 1)
                    assertTrue(scene.isResidentUpToDate(7L, 2))
                    // An empty resident replacement bypasses the pending-topology gate and
                    // removes the GPU resident through the build path, with no retire request.
                    val removal = packet(false, 3, 0f).let {
                        it.copy(prepared = prepareBlas(SectionAccelArrays.EMPTY))
                    }
                    val scheduler = AccelerationBuildScheduler()
                    scheduler.offerBuild(removal)
                    val selected = scheduler.schedule(1, 0, 0, 32, null, scene.residentKeys(),
                        scene::isResidentUpToDate, Long.MAX_VALUE, GeometryStore.epoch(), topologyReady = false)
                    assertEquals(listOf(removal), selected.builds)
                    assertTrue(selected.retires.isEmpty())
                    sync(selected.builds, emptyList(), cameraX = 1)
                    assertTrue(scene.residentKeys().isEmpty())
                    oldTerrain.markSubmitted(context.lastSubmittedToken())
                }
                val splitBase = packet(false, 4, 0f)
                val splitAccel = SectionAccelArrays(
                    splitBase.accel.vertices + splitBase.accel.vertices.mapIndexed { index, value ->
                        if (index % 3 == 0) value + 2f else value
                    }.toFloatArray(), splitBase.accel.attrs + splitBase.accel.attrs, 1, 1,
                )
                val splitPrepared = prepareBlas(splitAccel)
                val splitSizing = BlasSizer.querySizing(splitPrepared.geometryCounts, 1)
                sync(listOf(splitBase.copy(accel = splitAccel, prepared = splitPrepared,
                    sizing = splitSizing,
                    cost = BlasSizer.computeCost(splitPrepared, splitAccel.attrs.size,
                        splitSizing))), emptyList(), cameraX = 1)
                val firstGroup = ByteBuffer.wrap(terrainRecord()).order(ByteOrder.nativeOrder())
                val secondGroup = ByteBuffer.wrap(terrainRecord(80L)).order(ByteOrder.nativeOrder())
                assertEquals(0, firstGroup.getInt(76))
                assertEquals(0, secondGroup.getInt(76))
                assertEquals(0L, firstGroup.getLong(32))
                assertEquals(0L, secondGroup.getLong(32))
                assertEquals(0, firstGroup.getInt(48))
                assertEquals(1, secondGroup.getInt(48))
                // Cross a slot-capacity boundary while all three ring slots retain scene snapshots.
                for (batch in (100L until 170L).chunked(SceneAcceleration.MAX_BLAS_BUILDS_PER_FRAME)) {
                    sync(batch.map { packet(false, 1, 0f).copy(key = it) }, emptyList(), cameraX = 1)
                }
                assertEquals(71, scene.residentKeys().size)
                assertEquals(71, scene.debugSnapshot().tlasInstanceCount)
                assertTrue(scene.ready)
                // Growth 144 -> 216 fits the existing 256-slot FIF allocation. Old
                // dynamic descriptors at 144 must not become ghost terrain instances.
                for (batch in (170L until 228L).chunked(SceneAcceleration.MAX_BLAS_BUILDS_PER_FRAME)) {
                    sync(batch.map { packet(false, 1, 0f).copy(key = it) }, listOf(packet(true, 80, 3f)), cameraX = 1)
                }
                repeat(SceneAcceleration.TLAS_RING_SIZE) {
                    sync(emptyList(), listOf(packet(true, 81 + it, 3f)), cameraX = 1)
                    assertTrue(instanceDescriptor(144).any { byte -> byte != 0.toByte() })
                }
                // Unused terrain descriptors before the dynamic suffix must stay initialized too.
                // Poison the gap in every ring slot; full synchronization must clear it.
                repeat(SceneAcceleration.TLAS_RING_SIZE) {
                    val command = context.allocateRecordingCommandBuffer()
                    vkCmdFillBuffer(command, scene.geometryTableHandle(),
                        scene.geometryTableOffset() + 143L * 160L, 160L, -1)
                    context.enqueueOnEngineEncoder(command)
                    val slotIndex = SceneAcceleration::class.java.getDeclaredField("committedFrameSlot")
                        .apply { isAccessible = true }.getInt(scene)
                    val slots = SceneAcceleration::class.java.getDeclaredField("frameSlots")
                        .apply { isAccessible = true }.get(scene) as Array<*>
                    val slot = requireNotNull(slots[slotIndex])
                    slot.javaClass.getDeclaredField("tablesValid").apply { isAccessible = true }.setBoolean(slot, false)
                    sync(emptyList(), listOf(packet(true, 85 + it, 3f)), cameraX = 1)
                }
                repeat(SceneAcceleration.TLAS_RING_SIZE) {
                    assertContentEquals(ByteArray(80), terrainRecord(143L * 160L).copyOf(80))
                    assertContentEquals(ByteArray(80), terrainRecord(143L * 160L + 80L).copyOf(80))
                    sync(emptyList(), listOf(packet(true, 88 + it, 3f)), cameraX = 1)
                }
                sync(listOf(packet(false, 1, 0f).copy(key = 228L)), listOf(packet(true, 90, 3f)), cameraX = 1)
                repeat(SceneAcceleration.TLAS_RING_SIZE) {
                    assertContentEquals(ByteArray(64), instanceDescriptor(144))
                    sync(emptyList(), listOf(packet(true, 91 + it, 3f)), cameraX = 1)
                }
                // Resource/level invalidation can safely retire both snapshots.
                sync(emptyList(), listOf(packet(true, 3, 4f)), cameraX = 1)
                scene.invalidateAll()
                assertFalse(scene.ready)
                assertTrue(scene.residentKeys().isEmpty())
                assertFalse(scene.hasDynamicGeometry())
                // A zero recording target still admits one terrain section, then leaves
                // the other selected packet unacknowledged for the next frame.
                SceneAcceleration(context, persistentArenaBytes = 64L * 1024 * 1024,
                    terrainRecordBudgetNanos = 0L).use { budgeted ->
                    val packets = listOf(packet(false, 1, 0f), packet(false, 1, 2f).copy(key = 8L))
                    var remaining = packets
                    repeat(2) {
                        budgeted.beginFrame()
                        val buffer = context.allocateRecordingCommandBuffer()
                        assertTrue(budgeted.sync(remaining, emptyList(), 0, 0, 0, 32, buffer))
                        budgeted.markTransactionEnqueued(context.enqueueOnEngineEncoder(buffer))
                        budgeted.commitUploads()
                        val built = budgeted.takeRebuiltKeys()
                        assertEquals(1, built.size)
                        remaining = remaining.filter { packet -> built.none { it.key == packet.key } }
                    }
                    assertTrue(remaining.isEmpty())
                    assertEquals(setOf(7L, 8L), budgeted.residentKeys())
                }
                // A full resident arena must still publish retirements. Retrying the
                // deferred build after memory is reclaimed resumes streaming without OOM.
                SceneAcceleration(context, persistentArenaBytes = 64L * 1024 * 1024).use { limited ->
                    fun submit(terrain: List<SectionBuildPacket>, retires: List<Long> = emptyList()) {
                        limited.beginFrame()
                        val buffer = context.allocateRecordingCommandBuffer()
                        limited.sync(terrain, retires, 0, 0, 0, 32, buffer)
                        limited.markTransactionEnqueued(context.enqueueOnEngineEncoder(buffer))
                        limited.commitUploads()
                    }
                    submit(listOf(packet(false, 1, 0f)))
                    val arena = SceneAcceleration::class.java.getDeclaredField("persistentArena")
                        .apply { isAccessible = true }.get(limited) as GpuBufferArena
                    arena.allocate(56L * 1024 * 1024 - arena.liveBytes() - 256L, 64L).use {
                        submit(listOf(packet(false, 1, 2f).copy(key = 8L)), listOf(7L))
                        assertEquals(0, limited.terrainBuildTriangles)
                        assertTrue(limited.residentKeys().isEmpty())
                    }
                    submit(listOf(packet(false, 1, 2f).copy(key = 8L)))
                    assertEquals(1, limited.terrainBuildTriangles)
                    assertEquals(setOf(8L), limited.residentKeys())
                }
                assertTrue(errors.isEmpty(), errors.joinToString("\n"))
            }
        } finally {
            for (release in cleanup) release()
            callback.free()
        }
        assertTrue(errors.isEmpty(), errors.joinToString("\n"))
    }
}
