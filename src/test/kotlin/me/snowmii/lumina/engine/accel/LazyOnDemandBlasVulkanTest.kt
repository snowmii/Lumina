package me.snowmii.lumina.engine.accel

import com.mojang.blaze3d.vertex.VertexConsumer
import me.snowmii.lumina.engine.HardwareComputePipeline
import me.snowmii.lumina.engine.StorageBufferBinding
import me.snowmii.lumina.engine.TracerTextureArray
import me.snowmii.lumina.engine.accel.features.DirectFeatureSink
import me.snowmii.lumina.engine.accel.features.FeatureMaterial
import me.snowmii.lumina.engine.accel.features.FeatureScene
import me.snowmii.lumina.engine.accel.features.appendChestModel
import me.snowmii.lumina.engine.accel.features.checkGpuPoseParity
import me.snowmii.lumina.engine.accel.terrain.MeshResult
import me.snowmii.lumina.engine.accel.terrain.PackedTrianglesBuilder
import me.snowmii.lumina.engine.accel.terrain.SectionState
import me.snowmii.lumina.engine.accel.terrain.TerrainSections
import me.snowmii.lumina.engine.accel.terrain.packSectionBuild
import me.snowmii.lumina.engine.gi.PathTraceLayout
import me.snowmii.lumina.setting.SelfMode
import me.snowmii.lumina.vk.TestGpu
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.GpuMemoryExhaustedException
import me.snowmii.lumina.vk.withTestGpu
import net.minecraft.SharedConstants
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.server.Bootstrap
import net.minecraft.world.phys.Vec3
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10.VK_ACCESS_HOST_READ_BIT
import org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_WRITE_BIT
import org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
import org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
import org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_HOST_BIT
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER
import org.lwjgl.vulkan.VK10.vkCmdPipelineBarrier
import org.lwjgl.vulkan.VkMemoryBarrier
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LazyOnDemandBlasVulkanTest {
    @Test
    fun expandedGpuPoseMatchesVanillaPackedRecords() {
        withTestGpu { checkGpuPoseParity(it.context) }
    }

    @Test
    fun visibleProxyRequestsARealBlas() {
        withTestGpu(::checkProxyRealization)
    }

    private fun checkProxyRealization(shared: TestGpu) {
        val context = shared.context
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
            textures.setBlockAtlas(inputs.diffuse, RasterInputs.SIZE, RasterInputs.SIZE)
            val resultBytes = 5 * 4 * Float.SIZE_BYTES
            val distance = DeviceBuffer.createHostVisible(device, resultBytes.toLong(),
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
            cleanup.addFirst { distance.close() }
            HardwareComputePipeline(context, "lazy_on_demand_blas_test.spv", 29, 5, 7,
                storageBindings, emptySet(), omittedBindings, textureArray = textures).use { pipeline ->
                var failNextTlas = false
                AccelBuilder(context) {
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

                    fun trace(anchor: StationaryWorldAnchor, anchorX: Int = 0, phase: Int = anchorX) =
                        requireNotNull(gpu.bindings(anchor)).use { bindings ->
                        val command = context.allocateRecordingCommandBuffer()
                        bindings.clearProxyRequests(command)
                        pipeline.updateFrameBindings(inputs.depth,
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
                        pipeline.dispatchGroups(command, 1, 1, phase)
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
                    }.borrowHw()
                    val packed = terrainGeometry(includeOpaque = true)

                    trace(frame())
                    assertTrue(hits().all { it == -1f })

                    frame()
                    assertEquals(SectionState.REQUESTED, sections.sectionState(visible))
                    assertEquals(SectionState.PROXY, sections.sectionState(occluded))
                    sections.post(MeshResult(visible, requireNotNull(sections.section(visible)).request,
                        packSectionBuild(visible, packed)))
                    shared.holdCompletions(true)
                    val visibleAnchor = frame()
                    assertEquals(SectionState.BUILT, sections.sectionState(visible))
                    val waiting = requireNotNull(sections.section(occluded))
                    sections.requestHit(waiting.slot, sections.sceneRevision)
                    val cutoutOnly = terrainGeometry(includeOpaque = false)
                    sections.post(MeshResult(occluded, waiting.request, packSectionBuild(occluded, cutoutOnly)))
                    frame()
                    assertEquals(SectionState.REQUESTED, waiting.state)
                    shared.holdCompletions(false)
                    trace(visibleAnchor)
                    checkHits()
                    trace(frame(anchorX = 1), anchorX = 1)
                    checkHits()
                    assertEquals(SectionState.BUILT, waiting.state)
                    frame(anchorX = 1)

                    val frontSection = requireNotNull(sections.section(visible))
                    frontSection.rayHitSeen = false
                    waiting.rayHitSeen = false
                    assertFalse(sections.isFeatureReachable(4, 4, 4))
                    assertFalse(sections.isFeatureReachable(4, 4, -12))
                    trace(frame(anchorX = 1), anchorX = 1)
                    frame(anchorX = 1)
                    assertTrue(sections.isFeatureReachable(4, 4, 4))
                    assertFalse(sections.isFeatureReachable(4, 4, -12))

                    val front = requireNotNull(sections.section(visible))
                    sections.markSlotDirty(waiting)
                    frame(anchorX = 1)

                    sections.markSlotDirty(front)
                    frame(anchorX = 1)

                    sections.refresh(visible, onlyAir = true)
                    trace(frame(anchorX = 1), anchorX = 1)
                    assertTrue(hits().take(8).all { it == -1f })
                    assertEquals(28f, hits()[8], 0.001f)
                    assertEquals(4f, hits()[11], 0.001f)

                    sections.refresh(visible, onlyAir = false)
                    frame(anchorX = 1)
                    sections.refresh(visible, onlyAir = true)
                    frame(anchorX = 1)

                    sections.refresh(occluded, onlyAir = true)
                    trace(frame())
                    assertTrue(hits().all { it == -1f })

                    sections.refresh(visible, onlyAir = false)
                    val section = requireNotNull(sections.section(visible))
                    val chest = BlockPos(4, 2, 12)
                    val otherChest = BlockPos(12, 2, 12)
                    val changingChest = BlockPos(14, 2, 12)
                    val descriptorGrowth = TracerTextureArrayGrowth(context, textures, inputs.diffuse, inputs.depth)
                    cleanup.addFirst { descriptorGrowth.close() }
                    var chestTexture = descriptorGrowth.index
                    var chestOpenness = 0f
                    fun observeChests(changing: Boolean = false) = features.record(visible) { stream, _ ->
                        appendChestModel(stream, chest, chestTexture, chestOpenness)
                        appendChestModel(stream, otherChest, TracerTextureArray.WHITE_TEXTURE_INDEX)
                        if (changing) appendChestModel(stream, changingChest, TracerTextureArray.WHITE_TEXTURE_INDEX)
                    }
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
                    checkChestHit(sections.instanceCount)

                    observeChests()
                    trace(frame(anchorX = 1), anchorX = 1)
                    checkChestHit(sections.instanceCount)
                    frame(anchorX = 1)
                    val terrainRevision = sections.sceneRevision
                    val lightIds = sections.lightArena.slots.active.toIntArray()
                    val settledVisualRevision = gpu.visualRevision

                    chestOpenness = 0.5f
                    observeChests(changing = true)
                    val changingAnchor = frame(anchorX = 1)
                    val buildToken = context.lastSubmittedToken()
                    assertTrue(context.isComplete(buildToken))
                    assertTrue(gpu.visualRevision > settledVisualRevision)

                    shared.holdCompletions(true)
                    try {
                        trace(changingAnchor, anchorX = 1)
                        val traceToken = context.lastSubmittedToken()
                        assertTrue(!context.isComplete(traceToken))
                        features.retireTextures(descriptorGrowth.closeAndGrow())
                        chestTexture = TracerTextureArray.WHITE_TEXTURE_INDEX
                        for (openness in listOf(1f, 0f)) {
                            chestOpenness = openness
                            observeChests()
                            frame(anchorX = 1)
                        }
                    } finally {
                        shared.holdCompletions(false)
                    }
                    descriptorGrowth.assertReused()
                    trace(frame(anchorX = 1), anchorX = 1)
                    checkChestHit(sections.instanceCount)
                    assertEquals(SectionState.BUILT, section.state)
                    assertEquals(terrainRevision, sections.sceneRevision)
                    assertContentEquals(lightIds, sections.lightArena.slots.active.toIntArray())

                    sections.refresh(visible, onlyAir = true)
                    fun emitCard(sink: VertexConsumer, x: Float, y: Float, z: Float) {
                        sink.addVertex(x - 1f, y - 1f, z).setUv(0f, 0f)
                        sink.addVertex(x + 1f, y - 1f, z).setUv(1f, 0f)
                        sink.addVertex(x + 1f, y + 1f, z).setUv(1f, 1f)
                        sink.addVertex(x - 1f, y + 1f, z).setUv(0f, 1f)
                    }
                    fun observeCards(movingZ: Float) = features.record(visible) { stream, _ ->
                        DirectFeatureSink().run {
                            beginOwner(stream, 0, 0, 0)
                            emitCard(select(FeatureMaterial(TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX, false)), 2f, 4f, 14f)
                            emitCard(select(FeatureMaterial(TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX, false)), 10f, 4f, movingZ)
                            endOwner()
                        }
                    }
                    trace(frame {
                        observeCards(movingZ = 12f)
                        DirectFeatureSink().run {
                            beginOwner(features.viewerBody, 0, 0, 0)
                            emitCard(select(FeatureMaterial(TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX, false)), 4f, 2f, 18f)
                            endOwner()
                        }
                    })
                    val entityHits = hits()
                    assertEquals(6f, entityHits[4], 0.001f, "Settled entity")
                    assertEquals(8f, entityHits[8], 0.001f, "Changing entity")
                    assertEquals(-1f, entityHits[0], "Viewer is invisible to the camera ray")
                    assertEquals(0f, entityHits[16], "Viewer blocks the shadow ray")

                    val lightingRevision = gpu.visualRevision
                    trace(frame(selfMode = SelfMode.FULL))
                    val full = hits()
                    assertEquals(2f, full[0], 0.001f, "Viewer body becomes camera-visible")
                    assertEquals(0f, full[16])
                    assertTrue(gpu.visualRevision > lightingRevision)

                    trace(frame(selfMode = SelfMode.HIDDEN))
                    val hiddenSelf = hits()
                    assertEquals(-1f, hiddenSelf[0])
                    assertEquals(-1f, hiddenSelf[16])

                    trace(frame(visibleFeatures = false))
                    val hidden = hits()
                    assertEquals(-1f, hidden[4])
                    assertEquals(-1f, hidden[8])
                    assertEquals(0f, hidden[16])
                    trace(frame())
                    assertEquals(6f, hits()[4], 0.001f)

                    val oldDepth = hits()[8]
                    val oldRevision = gpu.visualRevision
                    val anchor = StationaryWorldAnchor.at(0.0, 0.0, 0.0)
                    failNextTlas = true
                    assertFailsWith<GpuMemoryExhaustedException> {
                        frame { observeCards(movingZ = 9f) }
                    }
                    trace(anchor)
                    assertEquals(oldDepth, hits()[8], 0.001f)
                    trace(frame())
                    assertEquals(11f, hits()[8], 0.001f)
                    assertTrue(gpu.visualRevision > oldRevision)

                    failNextTlas = true
                    assertFailsWith<GpuMemoryExhaustedException> {
                        frame { features.retireTextures(intArrayOf(descriptorGrowth.index)) }
                    }
                    assertEquals(null, gpu.bindings(anchor)?.use { it.tlasHandle })
                    trace(frame())
                    assertEquals(11f, hits()[8], 0.001f)

                    features.clear(visible)
                    sections.refresh(visible, onlyAir = false)
                    val opaqueSection = requireNotNull(sections.section(visible))
                    sections.requestHit(opaqueSection.slot, sections.sceneRevision)
                    sections.post(MeshResult(visible, opaqueSection.request, packSectionBuild(visible, packed)))
                    sections.refresh(occluded, onlyAir = false)
                    val farther = SectionPos.asLong(0, 0, -2)
                    sections.refresh(farther, onlyAir = false)

                    trace(frame(), phase = -1)
                    assertEquals(0f, hits()[0], "Built terrain blocks the shadow ray")
                    val blockedAnchor = frame()
                    assertEquals(SectionState.PROXY, sections.sectionState(occluded))
                    assertEquals(SectionState.PROXY, sections.sectionState(farther))

                    opaqueSection.rayHitSeen = false
                    trace(blockedAnchor, phase = -2)
                    assertEquals(1f, hits()[1], "The secondary traversal ignores unresolved terrain")
                    assertEquals(12f, hits()[4], 0.001f, "The secondary traversal still sees built terrain")
                    val secondaryAnchor = frame()
                    assertFalse(opaqueSection.rayHitSeen, "A secondary hit does not touch terrain residency")
                    assertEquals(SectionState.PROXY, sections.sectionState(occluded))
                    assertEquals(SectionState.PROXY, sections.sectionState(farther))

                    trace(secondaryAnchor, phase = -3)
                    assertEquals(1f, hits()[0], "Secondary shadow rays ignore proxies")
                    val shadowAnchor = frame()
                    assertEquals(SectionState.PROXY, sections.sectionState(occluded))
                    assertEquals(SectionState.PROXY, sections.sectionState(farther))

                    trace(shadowAnchor, phase = -4)
                    assertEquals(1f, hits()[0], "Primary shadow requests preserve visibility")
                    frame()
                    val requested = requireNotNull(sections.section(occluded))
                    assertEquals(SectionState.REQUESTED, requested.state)
                    assertEquals(SectionState.PROXY, sections.sectionState(farther))

                    sections.refresh(occluded, onlyAir = true)
                    sections.refresh(occluded, onlyAir = false)
                    trace(frame(), phase = -5)
                    assertEquals(1f, hits()[0], "The camera ray reaches the nearest proxy")
                    frame()
                    assertEquals(SectionState.REQUESTED, sections.sectionState(occluded))
                    assertEquals(SectionState.PROXY, sections.sectionState(farther))
                }
            }
        } finally {
            cleanup.forEach { it() }
        }
    }
}
