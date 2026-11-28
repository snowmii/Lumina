package me.snowmii.lumina.engine.accel

import com.mojang.blaze3d.vertex.VertexConsumer
import me.snowmii.lumina.SelfMode
import me.snowmii.lumina.engine.HardwareRayPipeline
import me.snowmii.lumina.engine.StorageBufferBinding
import me.snowmii.lumina.engine.TracerTextureArray
import me.snowmii.lumina.engine.geometry.DirectFeatureSink
import me.snowmii.lumina.engine.geometry.PackedTrianglesBuilder
import me.snowmii.lumina.engine.geometry.captureChestModel
import me.snowmii.lumina.engine.gi.PathTraceLayout
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.GpuMemoryExhaustedException
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.VulkanMemory
import net.minecraft.SharedConstants
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.server.Bootstrap
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.entity.ChestBlockEntity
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
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class LazyOnDemandBlasVulkanTest {
    @Test
    fun expandedGpuPoseMatchesVanillaPackedRecords() {
        assumeTrue(System.getenv("LUMINA_TEST_VULKAN") == "1")
        withVulkan { context, _ -> checkGpuPoseParity(context) }
    }

    @Test
    fun visibleProxyRequestsARealBlas() {
        assumeTrue(System.getenv("LUMINA_TEST_VULKAN") == "1")
        withVulkan(::checkProxyRealization)
    }

    private fun checkProxyRealization(context: VulkanContext, holdCompletions: (Boolean) -> Unit) {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        val visible = SectionPos.asLong(0, 0, 0)
        val occluded = SectionPos.asLong(0, 0, -1)
        val device = context.requireVkDevice()
        val cleanup = ArrayDeque<() -> Unit>()
        try {
            val inputs = RasterInputs(context, cleanup)
            inputs.initialize()
            val materialAtlas = inputs.diffuseArrayView()
            val storageBindings = setOf(PathTraceLayout.PROXY_REQUEST_BINDING, 28)
            val textureBindings = setOf(PathTraceLayout.TEXTURE_SAMPLER_BINDING, PathTraceLayout.MATERIAL_ATLAS_BINDING)
            val omittedBindings = (1..28).toSet() - setOf(4, 5, 7) - textureBindings - storageBindings
            val textures = TracerTextureArray(context, 29 - omittedBindings.size)
            cleanup.addFirst { textures.close() }
            textures.setBlockAtlas(inputs.diffuse)
            val resultBytes = 5 * 4 * Float.SIZE_BYTES
            val distance = DeviceBuffer.createHostVisible(device, resultBytes.toLong(),
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
            cleanup.addFirst { distance.close() }
            HardwareRayPipeline(context, "lazy_on_demand_blas_test.spv", 29, 5, 7,
                storageBindings, emptySet(), omittedBindings, textureArray = textures).use { pipeline ->
                var failNextTlas = false
                TerrainGpu(context) {
                    if (failNextTlas) {
                        failNextTlas = false
                        throw GpuMemoryExhaustedException("Injected before TLAS table allocation")
                    }
                }.use { gpu ->
                    val sections = TerrainSections()
                    val features = FeatureScene()
                    sections.refresh(visible, onlyAir = false)
                    sections.refresh(occluded, onlyAir = false)

                    fun frame(anchorX: Int = 0, visibleFeatures: Boolean = true,
                        selfMode: SelfMode = SelfMode.LIGHTING_ONLY, beforeBuild: () -> Unit = {}): StationaryWorldAnchor {
                        val anchor = StationaryWorldAnchor.at(anchorX * SectionPos.SECTION_SIZE.toDouble(), 0.0, 0.0)
                        gpu.beginFrame(sections)
                        gpu.readRequests(sections)
                        sections.acceptResults()
                        beforeBuild()
                        assertTrue(gpu.update(sections, anchor, Vec3.ZERO, features,
                            worldFeaturesVisible = visibleFeatures, selfMode = selfMode))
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
                            extraTextures = listOf(materialAtlas),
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
                        hits().take(expected.size).forEachIndexed { i, value ->
                            assertEquals(expected[i], value, 0.001f, "Hit component $i")
                        }
                    }

                    fun terrainGeometry(includeOpaque: Boolean) = PackedTrianglesBuilder(4).apply {
                        val uv = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
                        val colors = FloatArray(12) { 1f }
                        if (includeOpaque) {
                            appendQuad(floatArrayOf(0f, 0f, 8f, 6f, 0f, 8f, 6f, 6f, 8f, 0f, 6f, 8f), uv, colors,
                                true, false, 2f, 0, false, false, 0, 0)
                        }
                        appendQuad(floatArrayOf(8f, 0f, 8f, 14f, 0f, 8f, 14f, 6f, 8f, 8f, 6f, 8f), uv, colors,
                            false, false, 4f, 0, true, false, 0, 0)
                    }.buildHw()
                    val packed = terrainGeometry(includeOpaque = true)
                    val terrainSlotBytes = TerrainLayout.INSTANCE_BYTES + TerrainLayout.TERRAIN_GEOMETRY_BYTES

                    trace(frame())
                    assertTrue(hits().all { it == -1f })
                    val firstSlot = requireNotNull(gpu.committed)
                    assertEquals(2 * terrainSlotBytes, firstSlot.metadataBytes)

                    frame()
                    assertEquals(SectionState.REQUESTED, sections.sectionState(visible))
                    assertEquals(SectionState.PROXY, sections.sectionState(occluded))
                    sections.post(MeshResult(visible, requireNotNull(sections.section(visible)).request,
                        packSectionBuild(visible, packed)))
                    holdCompletions(true)
                    val visibleAnchor = frame()
                    assertEquals(SectionState.BUILT, sections.sectionState(visible))
                    val secondSlot = requireNotNull(gpu.committed)
                    assertNotSame(firstSlot, secondSlot)
                    assertEquals(2 * terrainSlotBytes, secondSlot.metadataBytes)
                    val waiting = requireNotNull(sections.section(occluded))
                    sections.requestHit(waiting.slot, sections.sceneRevision)
                    val cutoutOnly = terrainGeometry(includeOpaque = false)
                    sections.post(MeshResult(occluded, waiting.request, packSectionBuild(occluded, cutoutOnly)))
                    frame()
                    assertEquals(SectionState.REQUESTED, waiting.state)
                    holdCompletions(false)
                    trace(visibleAnchor)
                    checkHits()
                    trace(frame(anchorX = 1), anchorX = 1)
                    checkHits()
                    assertEquals(SectionState.BUILT, waiting.state)
                    assertSame(firstSlot, gpu.committed)
                    assertEquals(2 * terrainSlotBytes, firstSlot.metadataBytes)
                    frame(anchorX = 1)
                    assertSame(secondSlot, gpu.committed)
                    assertEquals(2 * terrainSlotBytes, secondSlot.metadataBytes)

                    val front = requireNotNull(sections.section(visible))
                    assertEquals(0, front.slot)
                    assertEquals(1, waiting.slot)
                    sections.markSlotDirty(waiting)
                    frame(anchorX = 1)
                    assertSame(firstSlot, gpu.committed)
                    assertEquals(terrainSlotBytes, firstSlot.metadataBytes)
                    assertTrue(firstSlot.dirtySlots.isEmpty)
                    assertTrue(secondSlot.dirtySlots[waiting.slot])

                    sections.markSlotDirty(front)
                    frame(anchorX = 1)
                    assertSame(secondSlot, gpu.committed)
                    assertEquals(2 * terrainSlotBytes, secondSlot.metadataBytes)
                    assertTrue(secondSlot.dirtySlots.isEmpty)
                    assertTrue(firstSlot.dirtySlots[front.slot])

                    sections.refresh(visible, onlyAir = true)
                    trace(frame(anchorX = 1), anchorX = 1)
                    assertEquals(0, waiting.slot)
                    assertEquals(terrainSlotBytes, firstSlot.metadataBytes)
                    assertTrue(hits().take(8).all { it == -1f })
                    assertEquals(28f, hits()[8], 0.001f)
                    assertEquals(4f, hits()[11], 0.001f)

                    sections.refresh(visible, onlyAir = false)
                    frame(anchorX = 1)
                    assertSame(secondSlot, gpu.committed)
                    assertEquals(2 * terrainSlotBytes, secondSlot.metadataBytes)
                    sections.refresh(visible, onlyAir = true)
                    frame(anchorX = 1)
                    assertSame(firstSlot, gpu.committed)
                    assertEquals(0L, firstSlot.metadataBytes)

                    sections.refresh(occluded, onlyAir = true)
                    trace(frame())
                    assertTrue(hits().all { it == -1f })

                    sections.refresh(visible, onlyAir = false)
                    val section = requireNotNull(sections.section(visible))
                    val chest = ChestBlockEntity(BlockPos(4, 2, 12), Blocks.CHEST.defaultBlockState())
                    val otherChest = ChestBlockEntity(BlockPos(12, 2, 12), Blocks.CHEST.defaultBlockState())
                    val changingChest = ChestBlockEntity(BlockPos(14, 2, 12), Blocks.CHEST.defaultBlockState())
                    val descriptorGrowth = TracerTextureArrayGrowth(context, textures, inputs.diffuse, inputs.depth)
                    cleanup.addFirst { descriptorGrowth.close() }
                    var chestMesh = captureChestModel(descriptorGrowth.index)
                    val whiteChestMesh = captureChestModel(TracerTextureArray.WHITE_TEXTURE_INDEX)
                    var gameTime = 0L
                    fun observeChests() {
                        features.updateBlockEntity(chest, gameTime, visible = true) { chestMesh }
                        features.updateBlockEntity(otherChest, gameTime, visible = true) { whiteChestMesh }
                        gameTime++
                    }
                    fun tail() = requireNotNull(gpu.committed).features
                    fun triangles(instance: FeatureInstance) = instance.blas.geometries.sumOf { it.triangleCount }
                    val chestBucket = chestMesh.buckets.values.single()
                    val chestTriangles = chestBucket.quadCount * 2 + chestBucket.tailCount
                    fun checkChestHit(instanceId: Int) {
                        val hit = hits().slice(12..15)
                        assertTrue(hit[0] > 0f)
                        assertEquals(1f, hit[1])
                        assertEquals(0f, hit[2])
                        assertEquals(instanceId.toFloat(), hit[3])
                    }

                    sections.requestHit(section.slot, sections.sceneRevision)
                    sections.post(MeshResult(visible, section.request, packSectionBuild(visible, packed)))
                    observeChests()
                    trace(frame())
                    assertEquals(2 * chestTriangles, triangles(tail().single()))
                    assertEquals(2, requireNotNull(section.blas).geometries.size)
                    checkChestHit(sections.instanceCount)

                    observeChests()
                    trace(frame(anchorX = 1), anchorX = 1)
                    val settledWorld = tail().single()
                    assertEquals(SectionPos.asLong(1, 0, 0), settledWorld.key)
                    assertEquals(2 * chestTriangles, triangles(settledWorld))
                    assertTrue(settledWorld.blas.geometries.all { it.flags == TerrainLayout.INDEXED_TEXTURE_FLAG })
                    assertEquals(sections.instanceCount + 1, gpu.committed?.count)
                    checkChestHit(sections.instanceCount)
                    frame(anchorX = 1)
                    assertSame(settledWorld.blas, tail().single().blas)
                    val terrainBlas = requireNotNull(section.blas)
                    val terrainRevision = sections.sceneRevision
                    val emissiveRevision = sections.emissiveRevision
                    val settledVisualRevision = gpu.visualRevision

                    features.markBlockEntityDirty(chest)
                    chestMesh = captureChestModel(descriptorGrowth.index, 0.5f)
                    observeChests()
                    features.updateBlockEntity(changingChest, gameTime, visible = true, volatile = true) { whiteChestMesh }
                    val changingAnchor = frame(anchorX = 1)
                    var world = tail().single()
                    assertNotSame(settledWorld.blas, world.blas)
                    assertEquals(3 * chestTriangles, triangles(world))
                    val buildToken = context.lastSubmittedToken()
                    assertTrue(context.isComplete(buildToken))
                    assertTrue(gpu.visualRevision > settledVisualRevision)

                    holdCompletions(true)
                    try {
                        trace(changingAnchor, anchorX = 1)
                        val traceToken = context.lastSubmittedToken()
                        assertTrue(!context.isComplete(traceToken))
                        features.invalidateTextures(descriptorGrowth.closeAndGrow())
                        for (openness in listOf(1f, 0f)) {
                            chestMesh = captureChestModel(TracerTextureArray.WHITE_TEXTURE_INDEX, openness)
                            observeChests()
                            frame(anchorX = 1)
                            val rebuiltWorld = tail().single()
                            assertNotSame(world.blas, rebuiltWorld.blas)
                            assertEquals(3 * chestTriangles, triangles(rebuiltWorld))
                            world = rebuiltWorld
                        }
                    } finally {
                        holdCompletions(false)
                    }
                    descriptorGrowth.assertReused()
                    trace(frame(anchorX = 1), anchorX = 1)
                    checkChestHit(sections.instanceCount)
                    assertEquals(SectionState.BUILT, section.state)
                    assertEquals(terrainBlas, section.blas)
                    assertEquals(terrainRevision, sections.sceneRevision)
                    assertEquals(emissiveRevision, sections.emissiveRevision)

                    sections.refresh(visible, onlyAir = true)
                    for (entity in listOf(chest, otherChest, changingChest)) {
                        features.updateBlockEntity(entity, gameTime++, visible = false) { null }
                    }
                    fun emitCard(sink: VertexConsumer, x: Float, y: Float, z: Float) {
                        sink.addVertex(x - 1f, y - 1f, z).setUv(0f, 0f)
                        sink.addVertex(x + 1f, y - 1f, z).setUv(1f, 0f)
                        sink.addVertex(x + 1f, y + 1f, z).setUv(1f, 1f)
                        sink.addVertex(x - 1f, y + 1f, z).setUv(0f, 1f)
                    }
                    fun card(x: Float, y: Float, z: Float) = DirectFeatureSink().run {
                        beginOwner()
                        emitCard(select(TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX, cutout = false), x, y, z)
                        requireNotNull(endOwner())
                    }
                    val still = captureFixtureEntity(2.0, 4.0, 14.0)
                    val stillCard = card(2f, 4f, 14f)
                    val moving = captureFixtureEntity(10.0, 4.0, 12.0)
                    val viewer = captureFixtureEntity(4.0, 2.0, 18.0)
                    trace(frame {
                        repeat(SharedConstants.TICKS_PER_SECOND + 1) { features.updateEntity(still, visible, gameTime++) { stillCard } }
                        features.updateEntity(moving, visible, gameTime++) { card(10f, 4f, 12f) }
                        features.updateViewer(viewer, visible) {
                            DirectFeatureSink().run {
                                beginOwner()
                                emitCard(select(TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX, cutout = false), 4f, 2f, 18f)
                                emitCard(select(TracerTextureArray.WHITE_TEXTURE_INDEX, cutout = true,
                                    flags = TerrainLayout.VIEWER_HEAD_FLAG), 7f, 2f, 18f)
                                requireNotNull(endOwner())
                            }
                        }
                    })
                    val entityHits = hits()
                    assertEquals(6f, entityHits[4], 0.001f, "Settled entity")
                    assertEquals(8f, entityHits[8], 0.001f, "Changing entity")
                    assertEquals(-1f, entityHits[0], "Viewer is invisible to the camera ray")
                    assertEquals(0f, entityHits[16], "Viewer blocks the shadow ray")
                    assertEquals(0f, entityHits[17], "Viewer head blocks the shadow ray")
                    assertEquals(-1f, entityHits[18], "Viewer head is hidden from the camera")
                    assertEquals(2f, entityHits[19], 0.001f, "Viewer head is visible to bounced light")
                    assertEquals(0, sections.instanceCount)
                    assertEquals(3, gpu.committed?.count)

                    val viewerBlases = requireNotNull(gpu.committed).features.map { it.blas }
                    val lightingRevision = gpu.visualRevision
                    trace(frame(selfMode = SelfMode.FULL))
                    val full = hits()
                    assertEquals(2f, full[0], 0.001f, "Viewer body becomes camera-visible")
                    assertEquals(0f, full[16])
                    assertEquals(0f, full[17])
                    assertEquals(-1f, full[18])
                    assertEquals(2f, full[19], 0.001f)
                    assertEquals(viewerBlases, requireNotNull(gpu.committed).features.map { it.blas })
                    assertTrue(gpu.visualRevision > lightingRevision)

                    trace(frame(selfMode = SelfMode.HIDDEN))
                    val hiddenSelf = hits()
                    assertEquals(-1f, hiddenSelf[0])
                    assertEquals(-1f, hiddenSelf[16])
                    assertEquals(-1f, hiddenSelf[17])
                    assertEquals(-1f, hiddenSelf[18])
                    assertEquals(-1f, hiddenSelf[19])
                    assertEquals(1, gpu.committed?.count)

                    trace(frame(visibleFeatures = false))
                    val hidden = hits()
                    assertEquals(-1f, hidden[4])
                    assertEquals(-1f, hidden[8])
                    assertEquals(0f, hidden[16])
                    assertEquals(2, gpu.committed?.count)
                    trace(frame())
                    assertEquals(6f, hits()[4], 0.001f)
                    assertEquals(3, gpu.committed?.count)

                    val oldSlot = gpu.committed
                    val oldDepth = hits()[8]
                    val oldRevision = gpu.visualRevision
                    val anchor = StationaryWorldAnchor.at(0.0, 0.0, 0.0)
                    failNextTlas = true
                    assertFailsWith<GpuMemoryExhaustedException> {
                        frame { features.updateEntity(moving, visible, gameTime++) { card(10f, 4f, 9f) } }
                    }
                    assertSame(oldSlot, gpu.committed)
                    trace(anchor)
                    assertEquals(oldDepth, hits()[8], 0.001f)
                    trace(frame())
                    assertNotSame(oldSlot, gpu.committed)
                    assertEquals(11f, hits()[8], 0.001f)
                    assertTrue(gpu.visualRevision > oldRevision)

                    failNextTlas = true
                    assertFailsWith<GpuMemoryExhaustedException> {
                        frame { features.invalidateTextures(intArrayOf(descriptorGrowth.index)) }
                    }
                    assertEquals(null, gpu.bindings(anchor)?.use { it.tlasHandle })
                    trace(frame())
                    assertEquals(11f, hits()[8], 0.001f)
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
                    .runtimeDescriptorArray(true).shaderSampledImageArrayNonUniformIndexing(true)
                    .descriptorBindingPartiallyBound(true).descriptorBindingSampledImageUpdateAfterBind(true)
                    .descriptorBindingVariableDescriptorCount(true)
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
