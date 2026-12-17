package me.snowmii.lumina.engine.gi

import com.mojang.blaze3d.buffers.Std140Builder
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import me.snowmii.lumina.engine.HardwareComputePipeline
import me.snowmii.lumina.engine.HardwareRayOutput
import me.snowmii.lumina.engine.HardwareRayTracingPipeline
import me.snowmii.lumina.engine.StorageBufferBinding
import me.snowmii.lumina.engine.TracerTextureArray
import me.snowmii.lumina.engine.accel.RasterInputs
import me.snowmii.lumina.engine.accel.StationaryWorldAnchor
import me.snowmii.lumina.engine.accel.AccelBuilder
import me.snowmii.lumina.engine.accel.features.FeatureScene
import me.snowmii.lumina.engine.accel.terrain.MeshResult
import me.snowmii.lumina.engine.accel.terrain.PackedTrianglesBuilder
import me.snowmii.lumina.engine.accel.terrain.SectionState
import me.snowmii.lumina.engine.accel.terrain.TerrainSections
import me.snowmii.lumina.engine.accel.terrain.packSectionBuild
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.VulkanMemory
import me.snowmii.lumina.vk.withTestGpu
import net.minecraft.SharedConstants
import net.minecraft.core.SectionPos
import net.minecraft.server.Bootstrap
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4f
import org.junit.Assume.assumeTrue
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.util.vma.Vma
import org.lwjgl.util.vma.VmaAllocationCreateInfo
import org.lwjgl.vulkan.KHRRayTracingPipeline
import org.lwjgl.vulkan.VK10.VK_ACCESS_HOST_READ_BIT
import org.lwjgl.vulkan.VK10.VK_ACCESS_INDIRECT_COMMAND_READ_BIT
import org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_READ_BIT
import org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_WRITE_BIT
import org.lwjgl.vulkan.VK10.VK_ACCESS_TRANSFER_READ_BIT
import org.lwjgl.vulkan.VK10.VK_ACCESS_TRANSFER_WRITE_BIT
import org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
import org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT
import org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT
import org.lwjgl.vulkan.VK10.VK_FORMAT_R16G16B16A16_SFLOAT
import org.lwjgl.vulkan.VK10.VK_FORMAT_R16G16_SFLOAT
import org.lwjgl.vulkan.VK10.VK_FORMAT_R32_SFLOAT
import org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_UNORM
import org.lwjgl.vulkan.VK10.VK_FORMAT_R8_UNORM
import org.lwjgl.vulkan.VK10.VK_IMAGE_ASPECT_COLOR_BIT
import org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_GENERAL
import org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL
import org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_UNDEFINED
import org.lwjgl.vulkan.VK10.VK_IMAGE_TILING_OPTIMAL
import org.lwjgl.vulkan.VK10.VK_IMAGE_TYPE_2D
import org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_SAMPLED_BIT
import org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT
import org.lwjgl.vulkan.VK10.VK_IMAGE_VIEW_TYPE_2D_ARRAY
import org.lwjgl.vulkan.VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT
import org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT
import org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
import org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT
import org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_HOST_BIT
import org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT
import org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_TRANSFER_BIT
import org.lwjgl.vulkan.VK10.VK_QUEUE_FAMILY_IGNORED
import org.lwjgl.vulkan.VK10.VK_SAMPLE_COUNT_1_BIT
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO
import org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER
import org.lwjgl.vulkan.VK10.VK_SUCCESS
import org.lwjgl.vulkan.VK10.vkCmdCopyBufferToImage
import org.lwjgl.vulkan.VK10.vkCmdCopyImageToBuffer
import org.lwjgl.vulkan.VK10.vkCmdPipelineBarrier
import org.lwjgl.vulkan.VK10.vkCreateImageView
import org.lwjgl.vulkan.VK10.vkDestroyImageView
import org.lwjgl.vulkan.VkBufferImageCopy
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkImageCreateInfo
import org.lwjgl.vulkan.VkImageMemoryBarrier
import org.lwjgl.vulkan.VkImageViewCreateInfo
import org.lwjgl.vulkan.VkMemoryBarrier
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val CELL_TOLERANCE = 0.1f

class PathIndirectVulkanTest {
    private inner class Harness(val context: VulkanContext, val cleanup: ArrayDeque<() -> Unit>) {
        val device = context.requireVkDevice()
        val inputs = RasterInputs(context, cleanup).also { it.initialize() }
        val materialAtlas = createDiffuseMaterialArray(context, cleanup)
        val textures = TracerTextureArray(
            context,
            PathTraceLayout.DESCRIPTOR_COUNT - PathTraceLayout.OMITTED_BINDINGS.size,
        ).also { tex ->
            cleanup.addFirst { tex.close() }
            tex.setBlockAtlas(inputs.diffuse, RasterInputs.SIZE, RasterInputs.SIZE)
        }
        val output = HardwareRayOutput(context).also { out -> cleanup.addFirst { out.close() } }
        val guideOutputs = mapOf(
            PathTraceLayout.NORMAL_OUTPUT_BINDING to HardwareRayOutput(context, VK_FORMAT_R16G16B16A16_SFLOAT),
            PathTraceLayout.DIFFUSE_OUTPUT_BINDING to HardwareRayOutput(context, VK_FORMAT_R16G16B16A16_SFLOAT),
            PathTraceLayout.SPECULAR_OUTPUT_BINDING to HardwareRayOutput(context, VK_FORMAT_R16G16B16A16_SFLOAT),
            PathTraceLayout.DEPTH_OUTPUT_BINDING to HardwareRayOutput(context, VK_FORMAT_R32_SFLOAT),
            PathTraceLayout.SPECULAR_MOTION_OUTPUT_BINDING to HardwareRayOutput(context, VK_FORMAT_R16G16_SFLOAT),
            PathTraceLayout.SPECULAR_HIT_DISTANCE_BINDING to HardwareRayOutput(context, VK_FORMAT_R16G16B16A16_SFLOAT),
            PathTraceLayout.BIAS_CURRENT_COLOR_OUTPUT_BINDING to HardwareRayOutput(context, VK_FORMAT_R8_UNORM),
        ).also { guides -> cleanup.addFirst { guides.values.forEach { it.close() } } }
        val state = PathTraceState(context).also { st -> cleanup.addFirst { st.close() } }
        val stages = VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or
            if (context.rayTracingPipelineEnabled) KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR else 0
        val wave: PathWave
        val sky: HardwareComputePipeline
        val width = 256
        val height = 256
        val patchSide = 8
        val patchPixels = patchSide * patchSide
        val readback = DeviceBuffer.createHostVisible(
            device, patchPixels * 8L, VK_BUFFER_USAGE_TRANSFER_DST_BIT, preferCached = true,
        ).also { cleanup.addFirst { it.close() } }
        val depthReadback = DeviceBuffer.createHostVisible(
            device, 4L, VK_BUFFER_USAGE_TRANSFER_DST_BIT, preferCached = true,
        ).also { cleanup.addFirst { it.close() } }
        val projection = Matrix4f().perspective((PI / 2.0).toFloat(), 1f, 0.05f, 256f, true)
        val invProj = Matrix4f(projection).invert()
        val settingsBuf = MemoryUtil.memAlloc(HardwareComputePipeline.SETTINGS_SIZE).also { buf ->
            cleanup.addFirst { MemoryUtil.memFree(buf) }
        }

        init {
            assumeTrue(context.rayTracingPipelineEnabled)
            wave = PathWave(
                createPipeline = { shader, source -> createPipeline(shader, source) },
                createRtPipeline = { owner -> HardwareRayTracingPipeline(context, owner, textures) },
                barrier = ::barrier,
                indirectBarrier = ::indirectBarrier,
            ).also { w -> cleanup.addFirst { w.close() } }
            sky = createPipeline("sky_cache_build", wave.bindingOwner).also { s -> cleanup.addFirst { s.close() } }
        }

        fun createPipeline(shader: String, source: HardwareComputePipeline?) = HardwareComputePipeline(
            context = context,
            shaderResource = "assets/lumina/shaders/$shader.spv",
            descriptorCount = PathTraceLayout.DESCRIPTOR_COUNT,
            tlasBinding = 5,
            geometryTableBinding = 7,
            extraStorageBufferBindings = PathTraceLayout.STORAGE_BINDINGS,
            omittedBindings = PathTraceLayout.OMITTED_BINDINGS,
            bindingSource = source,
            textureArray = textures,
        )

        fun barrier(cmd: VkCommandBuffer) = cmd.memoryBarrier(
            stages, stages,
            VK_ACCESS_SHADER_READ_BIT or VK_ACCESS_SHADER_WRITE_BIT,
            VK_ACCESS_SHADER_READ_BIT or VK_ACCESS_SHADER_WRITE_BIT,
        )

        fun indirectBarrier(cmd: VkCommandBuffer) = cmd.memoryBarrier(
            stages, stages or VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
            VK_ACCESS_SHADER_READ_BIT or VK_ACCESS_SHADER_WRITE_BIT,
            VK_ACCESS_SHADER_READ_BIT or VK_ACCESS_SHADER_WRITE_BIT or VK_ACCESS_INDIRECT_COMMAND_READ_BIT,
        )

        fun buildFloorSection(camera: Vec3, geometry: PackedTrianglesBuilder.() -> Unit): Pair<Long, me.snowmii.lumina.engine.accel.TerrainAccel.Bindings> {
            val gpuAccel = AccelBuilder(context).also { cleanup.addFirst { it.close() } }
            val sections = TerrainSections()
            val features = FeatureScene(sections.lightArena.slots)
            val floorSection = SectionPos.asLong(0, 0, 0)
            sections.refresh(floorSection, onlyAir = false)
            val anchor = StationaryWorldAnchor.at(0.0, 0.0, 0.0)
            gpuAccel.resources.reclaimCompleted()
            gpuAccel.readRequests(sections)
            sections.acceptResults()
            assertTrue(gpuAccel.update(sections, anchor, camera, features))
            val packed = PackedTrianglesBuilder(6).apply(geometry).borrowHw()
            val section = requireNotNull(sections.section(floorSection))
            sections.requestHit(section.slot, sections.sceneRevision)
            gpuAccel.resources.reclaimCompleted()
            gpuAccel.readRequests(sections)
            sections.acceptResults()
            assertTrue(gpuAccel.update(sections, anchor, camera, features))
            sections.post(MeshResult(floorSection, section.request, packSectionBuild(floorSection, packed)))
            gpuAccel.resources.reclaimCompleted()
            gpuAccel.readRequests(sections)
            sections.acceptResults()
            assertTrue(gpuAccel.update(sections, anchor, camera, features))
            context.asyncCompute().waitIdle()
            gpuAccel.resources.reclaimCompleted()
            assertTrue(gpuAccel.update(sections, anchor, camera, features))
            assertEquals(SectionState.BUILT, sections.sectionState(floorSection))
            val bindings = requireNotNull(gpuAccel.bindings(anchor)).also { cleanup.addFirst { it.close() } }
            return floorSection to bindings
        }

        fun prepareFrame(
            cmd: VkCommandBuffer,
            bindings: me.snowmii.lumina.engine.accel.TerrainAccel.Bindings,
            view: Matrix4f,
            cameraOffset: Vec3,
            frameSeed: Int,
            flags: Int,
            neeAt: Int,
            neeBufferHandle: Long,
            edits: LongOpenHashSet,
        ): Pair<ImageBinding, Map<Int, ImageBinding>> {
            settingsBuf.clear()
            Std140Builder.intoBuffer(settingsBuf)
                .putVec4(128f, 4f, 3f, 1.5f)
                .putMat4f(view)
                .putMat4f(projection)
                .putIVec4(0, 0, 0, width)
                .putVec4(cameraOffset.x.toFloat(), cameraOffset.y.toFloat(), cameraOffset.z.toFloat(), 1f)
                .putIVec4(1, frameSeed, flags, -1)
                .putVec4(0f, 0f, 0f, 0f)
                .putVec4(0.4f, 0.9f, 0.1f, 1f)
                .putVec4(1f, 0f, 0.01f, 0.02f)
                .putMat4f(Matrix4f())
                .putIVec4(neeAt, 0, 1, state.worldGrid.frame + 1)
                .putMat4f(invProj)
                .putVec4(CELL_TOLERANCE, 1f / RasterInputs.SIZE, 1f / RasterInputs.SIZE, 0f)
                .putIVec4(RasterInputs.SIZE, RasterInputs.SIZE, 32, 1)
                .putVec4(RasterInputs.SIZE.toFloat(), RasterInputs.SIZE.toFloat(), 0f, 0f)
                .get()
            val outImg = output.ensure(width, height)
            output.transitionLayoutIfNeeded(cmd)
            val guides = guideOutputs.mapValues { (_, g) ->
                g.ensure(width, height).also { g.transitionLayoutIfNeeded(cmd) }
            }
            val primaryHits = state.primaryHits(width, height)
            state.worldGrid.prepare(cmd, edits)
            val owner = wave.bindingOwner
            owner.writeSettings(settingsBuf)
            owner.updateFrameBindings(
                outImg,
                tlas = bindings.tlasHandle,
                geometryTable = bindings.geometryTableHandle,
                extraTextures = listOf(state.waterWaves.texture, materialAtlas, inputs.diffuse),
                extraStorageBuffers = mapOf(
                    PathTraceLayout.ACCUMULATION_BINDING to StorageBufferBinding(state.unusedStorage.handle()),
                    PathTraceLayout.SKY_CACHE_BINDING to StorageBufferBinding(state.skyCache.handle()),
                    PathTraceLayout.WORLD_GRID_BINDING to StorageBufferBinding(state.worldGrid.handle()),
                    PathTraceLayout.NEE_AT_STORAGE_BINDING to StorageBufferBinding(neeBufferHandle),
                    PathTraceLayout.STEP_TIMING_BINDING to StorageBufferBinding(state.unusedStorage.handle()),
                    PathTraceLayout.PROXY_REQUEST_BINDING to StorageBufferBinding(
                        bindings.proxyRequestBufferHandle, 0L, bindings.proxyRequestSizeBytes,
                    ),
                    PathTraceLayout.PRIMARY_HIT_BINDING to StorageBufferBinding(primaryHits),
                ),
                extraStorageImages = guides,
            )
            wave.useSettingsOf(owner)
            sky.useSettingsOf(owner)
            return outImg to guides
        }

        fun recordImageReadback(cmd: VkCommandBuffer, outImg: ImageBinding, depthImg: ImageBinding?) {
            MemoryStack.stackPush().use { stack ->
                val count = if (depthImg != null) 2 else 1
                val imgBarrier = VkImageMemoryBarrier.calloc(count, stack)
                val images = if (depthImg != null) listOf(outImg.image, depthImg.image) else listOf(outImg.image)
                for ((idx, img) in images.withIndex()) {
                    imgBarrier[idx].sType(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
                        .image(img)
                        .oldLayout(VK_IMAGE_LAYOUT_GENERAL).newLayout(VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
                        .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                        .srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT).dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT)
                    imgBarrier[idx].subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1)
                }
                vkCmdPipelineBarrier(cmd, stages, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, null, null, imgBarrier)
                val region = VkBufferImageCopy.calloc(1, stack)
                region[0].imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1)
                region[0].imageOffset().set(width / 2 - patchSide / 2, height / 2 - patchSide / 2, 0)
                region[0].imageExtent().set(patchSide, patchSide, 1)
                vkCmdCopyImageToBuffer(cmd, outImg.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, readback.handle(), region)
                if (depthImg != null) {
                    region[0].imageOffset().set(width / 2, height / 2, 0)
                    region[0].imageExtent().set(1, 1, 1)
                    vkCmdCopyImageToBuffer(cmd, depthImg.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, depthReadback.handle(), region)
                }
                for (idx in 0..<count) {
                    imgBarrier[idx].oldLayout(VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL).newLayout(VK_IMAGE_LAYOUT_GENERAL)
                        .srcAccessMask(VK_ACCESS_TRANSFER_READ_BIT).dstAccessMask(VK_ACCESS_SHADER_WRITE_BIT)
                }
                vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, stages, 0, null, null, imgBarrier)
                val hostBarrier = VkMemoryBarrier.calloc(1, stack)
                hostBarrier[0].sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER)
                    .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(VK_ACCESS_HOST_READ_BIT)
                vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, 0, hostBarrier, null, null)
            }
        }

        fun readPatchMeans(): Triple<Float, Float, Float> {
            val bytes = MemoryUtil.memAlloc(patchPixels * 8).order(ByteOrder.nativeOrder())
            return try {
                readback.read(bytes)
                var r = 0.0
                var g = 0.0
                var b = 0.0
                for (p in 0 until patchPixels) {
                    r += halfToFloat(bytes.getShort(p * 8))
                    g += halfToFloat(bytes.getShort(p * 8 + 2))
                    b += halfToFloat(bytes.getShort(p * 8 + 4))
                }
                Triple((r / patchPixels).toFloat(), (g / patchPixels).toFloat(), (b / patchPixels).toFloat())
            } finally {
                MemoryUtil.memFree(bytes)
            }
        }
    }

    @Test
    fun indirectBounceLightsDiffuseSurfaceWithoutNeeAcrossAllRtModes() {
        withTestGpu { gpu ->
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
            val h = Harness(gpu.context, gpu.cleanup)
            val (_, bindings) = h.buildFloorSection(Vec3(4.0, 4.0, 8.0)) {
                val uv = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
                val colors = FloatArray(12) { 1f }
                appendQuad(
                    floatArrayOf(0f, 0f, 0f, 0f, 0f, 16f, 16f, 0f, 16f, 16f, 0f, 0f),
                    uv, colors, true, false, 0f, 0, false, false, 0, 0,
                )
                appendQuad(
                    floatArrayOf(0f, 8f, 0f, 8f, 8f, 0f, 8f, 8f, 16f, 0f, 8f, 16f),
                    uv, colors, true, false, 0f, 0, false, false, 0, 0,
                )
                appendQuad(
                    floatArrayOf(7f, 2f, 0f, 7f, 2f, 16f, 16f, 2f, 16f, 16f, 2f, 0f),
                    uv, colors, false, true, 0f, 0, false, false, 0, 0,
                )
            }

            val lookFloor = Matrix4f().lookAt(0f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, -1f).invert()
            val lookCeiling = Matrix4f().lookAt(0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f).invert()
            val baseSpec = RR_GUIDES_MODE or REFLECTION_ALWAYS_MODE
            data class Case(val label: String, val spec: Int, val view: Matrix4f)
            val cases = listOf(
                Case("floor-Bounce", baseSpec, lookFloor),
                Case("ceiling-Bounce", baseSpec, lookCeiling),
            )
            val results = LinkedHashMap<String, Float>()

            for (c in cases) {
                val cmd = h.context.allocateRecordingCommandBuffer()
                val (outImg, guides) = h.prepareFrame(
                    cmd, bindings, c.view, Vec3(4.0, 4.0, 8.0), 1, 8, 0, h.state.unusedStorage.handle(), LongOpenHashSet(),
                )
                h.sky.dispatchGroups(
                    cmd,
                    (GpuSkyCache.WIDTH + GpuSkyCache.GROUP_X - 1) / GpuSkyCache.GROUP_X,
                    (GpuSkyCache.HEIGHT + GpuSkyCache.GROUP_Y - 1) / GpuSkyCache.GROUP_Y,
                )
                h.barrier(cmd)
                val waveFrame = PathWaveFrame(h.width, h.height, spec = c.spec)
                h.state.recordQueueReset(cmd)
                h.wave.traceCamera(cmd, waveFrame, sample = 0)
                h.wave.tracePrimary(cmd, waveFrame, sample = 0, hasBounces = true)
                h.wave.tracePrimaryShadow(cmd, waveFrame, h.state.shadowDispatchArgsBuffer(), h.state.primaryShadowArgsOffset())
                h.wave.traceBounceHops(cmd, waveFrame, sample = 0, bounceLimit = 4, h.state::hopTraceArgsAddress)
                h.wave.resolve(cmd, waveFrame)
                val depthImg = guides.getValue(PathTraceLayout.DEPTH_OUTPUT_BINDING)
                h.recordImageReadback(cmd, outImg, depthImg)
                bindings.markSubmitted(h.context.enqueueOnEngineEncoder(cmd))

                val rgb = h.readPatchMeans()
                val depthBytes = MemoryUtil.memAlloc(4).order(ByteOrder.nativeOrder())
                val centerDepth = try {
                    h.depthReadback.read(depthBytes)
                    depthBytes.getFloat(0)
                } finally {
                    MemoryUtil.memFree(depthBytes)
                }
                results[c.label] = (rgb.first + rgb.second + rgb.third) / 3f
                assertTrue(centerDepth > 0f, "Case ${c.label} missed scene geometry")
            }

            assertTrue(results.getValue("floor-Bounce") > 0f, "Floor radiance must be positive: $results")
            assertTrue(results.getValue("ceiling-Bounce") > 0f, "Ceiling indirect radiance must be positive: $results")
        }
    }

    @Test
    fun irradianceCacheWarmsUpAndResetsOnEditedSection() {
        withTestGpu { gpu ->
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
            val h = Harness(gpu.context, gpu.cleanup)
            val neePrepare = h.createPipeline("nee_at_prepare", h.wave.bindingOwner).also { h.cleanup.addFirst { it.close() } }
            val worldGridResolve = h.createPipeline("world_grid_resolve", h.wave.bindingOwner).also { h.cleanup.addFirst { it.close() } }
            val (floorSection, bindings) = h.buildFloorSection(Vec3(8.0, 4.0, 8.0)) {
                val uv = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
                val colors = FloatArray(12) { 1f }
                appendQuad(
                    floatArrayOf(0f, 1f, 0f, 0f, 1f, 16f, 16f, 1f, 16f, 16f, 1f, 0f),
                    uv, colors, true, false, 0f, 0, false, false, 0, 0,
                )
                appendQuad(
                    floatArrayOf(0f, 8f, 0f, 8f, 8f, 0f, 8f, 8f, 16f, 0f, 8f, 16f),
                    uv, colors, true, false, 0f, 0, false, false, 0, 0,
                )
                appendQuad(
                    floatArrayOf(7f, 2f, 0f, 7f, 2f, 16f, 16f, 2f, 16f, 16f, 2f, 0f),
                    uv, colors, false, true, 0f, 0, false, false, 0, 0,
                )
            }

            val skyWords = 10 + 256 * 2
            val neeSkyOffset = 16
            val neeWords = neeSkyOffset + skyWords
            val neeBuffer = DeviceBuffer.createDeviceLocal(
                h.device, neeWords * 4L, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK_BUFFER_USAGE_TRANSFER_DST_BIT, false,
            ).also { h.cleanup.addFirst { it.close() } }
            val neeStaging = DeviceBuffer.createHostVisible(h.device, neeWords * 4L, VK_BUFFER_USAGE_TRANSFER_SRC_BIT)
                .also { h.cleanup.addFirst { it.close() } }
            val neeHost = MemoryUtil.memAlloc(neeWords * 4).order(ByteOrder.nativeOrder())
            try {
                repeat(neeWords) { neeHost.putInt(0) }
                neeHost.putInt(9 * 4, neeSkyOffset)
                neeHost.putInt(13 * 4, 10)
                neeHost.flip()
                neeStaging.write(neeHost)
            } finally {
                MemoryUtil.memFree(neeHost)
            }
            run {
                val cmd = h.context.allocateRecordingCommandBuffer()
                MemoryStack.stackPush().use { stack ->
                    val copy = org.lwjgl.vulkan.VkBufferCopy.calloc(1, stack).size(neeWords * 4L)
                    org.lwjgl.vulkan.VK10.vkCmdCopyBuffer(cmd, neeStaging.handle(), neeBuffer.handle(), copy)
                }
                h.barrier(cmd)
                h.context.enqueueOnEngineEncoder(cmd)
            }

            val lookFloor = Matrix4f().lookAt(0f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, -1f).invert()
            val spec = NEE_AT_MODE or BOUNCE_NEE_MODE or RR_GUIDES_MODE or REFLECTION_ALWAYS_MODE

            fun runStep(frameIdx: Int, debugIrradiance: Boolean, edits: LongOpenHashSet, traceBounces: Boolean = true) {
                val flags = 8 or 64 or ((if (debugIrradiance) 6 else 0) shl 8)
                val stepSpec = if (traceBounces) spec else (spec or NO_BOUNCES_MODE)
                val cmd = h.context.allocateRecordingCommandBuffer()
                val (outImg, _) = h.prepareFrame(
                    cmd, bindings, lookFloor, Vec3(8.0, 4.0, 8.0), frameIdx, flags, 1, neeBuffer.handle(), edits,
                )
                neePrepare.useSettingsOf(h.wave.bindingOwner)
                worldGridResolve.useSettingsOf(h.wave.bindingOwner)
                if (frameIdx == 1) {
                    h.sky.dispatchGroups(
                        cmd,
                        (GpuSkyCache.WIDTH + GpuSkyCache.GROUP_X - 1) / GpuSkyCache.GROUP_X,
                        (GpuSkyCache.HEIGHT + GpuSkyCache.GROUP_Y - 1) / GpuSkyCache.GROUP_Y,
                    )
                    h.barrier(cmd)
                    neePrepare.specialization = 5
                    neePrepare.dispatchGroups(cmd, 1, 1, phase = 5)
                    h.barrier(cmd)
                }
                val waveFrame = PathWaveFrame(h.width, h.height, spec = stepSpec)
                h.state.recordQueueReset(cmd)
                h.wave.traceCamera(cmd, waveFrame, sample = 0)
                h.wave.tracePrimary(cmd, waveFrame, sample = 0, hasBounces = traceBounces)
                if (traceBounces) {
                    h.wave.tracePrimaryShadow(cmd, waveFrame, h.state.shadowDispatchArgsBuffer(), h.state.primaryShadowArgsOffset())
                    h.wave.traceBounceHops(cmd, waveFrame, sample = 0, bounceLimit = 4, h.state::hopTraceArgsAddress)
                    if (!debugIrradiance) h.wave.resolve(cmd, waveFrame)
                }
                h.barrier(cmd)
                val bucketGroups = WorldGrid.BUCKETS / WorldGrid.RESOLVE_GROUP_SIZE
                val cellGroups = WorldGrid.CELLS / WorldGrid.RESOLVE_GROUP_SIZE
                for (phase in 0..2) {
                    worldGridResolve.specialization = phase
                    worldGridResolve.dispatchGroups(
                        cmd,
                        if (phase == 0) bucketGroups else cellGroups,
                        1,
                        phase = h.state.worldGrid.frame,
                    )
                    h.barrier(cmd)
                }
                if (debugIrradiance) h.recordImageReadback(cmd, outImg, null)
                bindings.markSubmitted(h.context.enqueueOnEngineEncoder(cmd))
            }

            for (f in 1..20) runStep(f, debugIrradiance = f == 20, edits = LongOpenHashSet())
            val warmRgb = h.readPatchMeans()
            assertTrue(warmRgb.first > 0f && warmRgb.second > 0f && warmRgb.third > 0f, "Expected warm irradiance, got $warmRgb")

            runStep(21, debugIrradiance = false, edits = LongOpenHashSet().apply { add(floorSection) }, traceBounces = false)
            runStep(22, debugIrradiance = true, edits = LongOpenHashSet(), traceBounces = false)
            val resetRgb = h.readPatchMeans()
            assertEquals(0f, resetRgb.first, "Expected cleared irradiance after section edit, got $resetRgb")
            assertEquals(0f, resetRgb.second, "Expected empty cells after section edit, got $resetRgb")
            assertEquals(0f, resetRgb.third, "Expected empty cells after section edit, got $resetRgb")
        }
    }

    private fun createDiffuseMaterialArray(context: VulkanContext, cleanup: ArrayDeque<() -> Unit>): ImageBinding =
        MemoryStack.stackPush().use { stack ->
            val device = context.requireVkDevice()
            val vma = VulkanMemory.allocatorOf(device)
            val format = VK_FORMAT_R8G8B8A8_UNORM
            val info = VkImageCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                .imageType(VK_IMAGE_TYPE_2D).format(format).mipLevels(1).arrayLayers(2)
                .samples(VK_SAMPLE_COUNT_1_BIT).tiling(VK_IMAGE_TILING_OPTIMAL)
                .usage(VK_IMAGE_USAGE_SAMPLED_BIT or VK_IMAGE_USAGE_TRANSFER_DST_BIT)
            info.extent().set(16, 16, 1)
            val handle = stack.mallocLong(1)
            val allocation = stack.mallocPointer(1)
            val placement = VmaAllocationCreateInfo.calloc(stack).requiredFlags(VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)
            assertEquals(VK_SUCCESS, Vma.vmaCreateImage(vma, info, placement, handle, allocation, null))
            val image = handle[0]
            val memory = allocation[0]
            cleanup.addFirst { Vma.vmaDestroyImage(vma, image, memory) }
            val viewInfo = VkImageViewCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                .image(image).viewType(VK_IMAGE_VIEW_TYPE_2D_ARRAY).format(format)
            viewInfo.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(2)
            assertEquals(VK_SUCCESS, vkCreateImageView(device, viewInfo, null, handle))
            val view = handle[0]
            cleanup.addFirst { vkDestroyImageView(device, view, null) }

            val bytesPerLayer = 16 * 16 * 4
            val staging = DeviceBuffer.createHostVisible(device, bytesPerLayer * 2L, VK_BUFFER_USAGE_TRANSFER_SRC_BIT)
            cleanup.addFirst { staging.close() }
            val host = MemoryUtil.memAlloc(bytesPerLayer * 2)
            try {
                repeat(16 * 16) { host.put(128.toByte()).put(128.toByte()).put(255.toByte()).put(255.toByte()) }
                repeat(16 * 16) { host.put(0.toByte()).put(10.toByte()).put(0.toByte()).put(0.toByte()) }
                host.flip()
                staging.write(host)
            } finally {
                MemoryUtil.memFree(host)
            }
            val cmd = context.allocateRecordingCommandBuffer()
            val barrier = VkImageMemoryBarrier.calloc(1, stack)
            barrier[0].sType(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER).image(image)
                .oldLayout(VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK_IMAGE_LAYOUT_GENERAL)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
            barrier[0].subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(2)
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, null, null, barrier)
            val copy = VkBufferImageCopy.calloc(1, stack)
            copy[0].imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(2)
            copy[0].imageExtent().set(16, 16, 1)
            vkCmdCopyBufferToImage(cmd, staging.handle(), image, VK_IMAGE_LAYOUT_GENERAL, copy)
            barrier[0].oldLayout(VK_IMAGE_LAYOUT_GENERAL).srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                .dstAccessMask(VK_ACCESS_SHADER_READ_BIT)
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, null, null, barrier)
            context.enqueueOnEngineEncoder(cmd)
            ImageBinding(view, image, format)
        }

    private fun halfToFloat(bits: Short): Float {
        val h = bits.toInt() and 0xFFFF
        val sign = (h ushr 15) shl 31
        val exp = (h ushr 10) and 0x1F
        val mant = h and 0x3FF
        return when (exp) {
            0 -> if (mant == 0) java.lang.Float.intBitsToFloat(sign)
                 else (if (sign != 0) -1f else 1f) * mant * Math.scalb(1f, -24)
            31 -> java.lang.Float.intBitsToFloat(sign or 0x7F800000 or (mant shl 13))
            else -> java.lang.Float.intBitsToFloat(sign or ((exp + 112) shl 23) or (mant shl 13))
        }
    }
}
