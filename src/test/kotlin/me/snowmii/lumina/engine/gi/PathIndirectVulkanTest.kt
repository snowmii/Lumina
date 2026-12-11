package me.snowmii.lumina.engine.gi

import com.mojang.blaze3d.buffers.Std140Builder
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

class PathIndirectVulkanTest {
    @Test
    fun indirectBounceLightsDiffuseSurfaceWithoutNeeAcrossAllRtModes() {
        withTestGpu { gpu ->
            val context = gpu.context
            val cleanup = gpu.cleanup
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
            val device = context.requireVkDevice()
            val inputs = RasterInputs(context, cleanup)
            inputs.initialize()
            val materialAtlas = createDiffuseMaterialArray(context, cleanup)
            val textures = TracerTextureArray(
                context,
                PathTraceLayout.DESCRIPTOR_COUNT - PathTraceLayout.OMITTED_BINDINGS.size,
            )
            cleanup.addFirst { textures.close() }
            textures.setBlockAtlas(inputs.diffuse, RasterInputs.SIZE, RasterInputs.SIZE)

            val output = HardwareRayOutput(context)
            cleanup.addFirst { output.close() }
            val guideOutputs = mapOf(
                PathTraceLayout.NORMAL_OUTPUT_BINDING to HardwareRayOutput(context, VK_FORMAT_R16G16B16A16_SFLOAT),
                PathTraceLayout.DIFFUSE_OUTPUT_BINDING to HardwareRayOutput(context, VK_FORMAT_R16G16B16A16_SFLOAT),
                PathTraceLayout.SPECULAR_OUTPUT_BINDING to HardwareRayOutput(context, VK_FORMAT_R16G16B16A16_SFLOAT),
                PathTraceLayout.DEPTH_OUTPUT_BINDING to HardwareRayOutput(context, VK_FORMAT_R32_SFLOAT),
                PathTraceLayout.SPECULAR_MOTION_OUTPUT_BINDING to HardwareRayOutput(context, VK_FORMAT_R16G16_SFLOAT),
                PathTraceLayout.SPECULAR_HIT_DISTANCE_BINDING to HardwareRayOutput(context, VK_FORMAT_R16G16B16A16_SFLOAT),
                PathTraceLayout.BIAS_CURRENT_COLOR_OUTPUT_BINDING to HardwareRayOutput(context, VK_FORMAT_R8_UNORM),
            )
            cleanup.addFirst { guideOutputs.values.forEach { it.close() } }

            val state = PathTraceState(context)
            cleanup.addFirst { state.close() }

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

            val stages = VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or
                if (context.rayTracingPipelineEnabled) KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR else 0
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

            assumeTrue(context.rayTracingPipelineEnabled)
            val wave = PathWave(
                createPipeline = { shader, source -> createPipeline(shader, source) },
                createRtPipeline = { owner -> HardwareRayTracingPipeline(context, owner, textures) },
                barrier = ::barrier,
                indirectBarrier = ::indirectBarrier,
            )
            cleanup.addFirst { wave.close() }
            val sky = createPipeline("sky_cache_build", wave.bindingOwner)
            cleanup.addFirst { sky.close() }

            val gpu = AccelBuilder(context)
            cleanup.addFirst { gpu.close() }
            val sections = TerrainSections()
            val features = FeatureScene()
            val floorSection = SectionPos.asLong(0, 0, 0)
            sections.refresh(floorSection, onlyAir = false)
            val anchor = StationaryWorldAnchor.at(0.0, 0.0, 0.0)
            gpu.beginFrame(sections)
            gpu.readRequests(sections)
            sections.acceptResults()
            assertTrue(gpu.update(sections, anchor, Vec3(8.0, 4.0, 8.0), features))

            val packedRoom = PackedTrianglesBuilder(6).apply {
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
            }.borrowHw()
            val section = requireNotNull(sections.section(floorSection))
            sections.requestHit(section.slot, sections.sceneRevision)
            gpu.beginFrame(sections)
            gpu.readRequests(sections)
            sections.acceptResults()
            assertTrue(gpu.update(sections, anchor, Vec3(4.0, 4.0, 8.0), features))
            sections.post(MeshResult(floorSection, section.request, packSectionBuild(floorSection, packedRoom)))
            gpu.beginFrame(sections)
            gpu.readRequests(sections)
            sections.acceptResults()
            assertTrue(gpu.update(sections, anchor, Vec3(4.0, 4.0, 8.0), features))
            assertEquals(SectionState.BUILT, sections.sectionState(floorSection))

            val width = 256
            val height = 256
            val patchSide = 8
            val patchPixels = patchSide * patchSide
            val readback = DeviceBuffer.createHostVisible(
                device, patchPixels * 8L, VK_BUFFER_USAGE_TRANSFER_DST_BIT, preferCached = true,
            )
            cleanup.addFirst { readback.close() }
            val depthReadback = DeviceBuffer.createHostVisible(
                device, 4L, VK_BUFFER_USAGE_TRANSFER_DST_BIT, preferCached = true,
            )
            cleanup.addFirst { depthReadback.close() }

            val lookFloor = Matrix4f().lookAt(0f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, -1f).invert()
            val lookCeiling = Matrix4f().lookAt(0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f).invert()
            val projection = Matrix4f().perspective((PI / 2.0).toFloat(), 1f, 0.05f, 256f, true)
            val invProj = Matrix4f(projection).invert()
            val settingsBuf = MemoryUtil.memAlloc(HardwareComputePipeline.SETTINGS_SIZE)
            cleanup.addFirst { MemoryUtil.memFree(settingsBuf) }

            val bindings = requireNotNull(gpu.bindings(anchor))
            cleanup.addFirst { bindings.close() }

            val baseSpec = RR_GUIDES_MODE or REFLECTION_ALWAYS_MODE
            data class Case(val label: String, val spec: Int, val view: Matrix4f)
            val cases = listOf(
                Case("floor-Bounce", baseSpec, lookFloor),
                Case("ceiling-Bounce", baseSpec, lookCeiling),
            )
            val results = LinkedHashMap<String, Float>()

            for (c in cases) {
                var lastMean = 0f
                run {
                    settingsBuf.clear()
                    Std140Builder.intoBuffer(settingsBuf)
                        .putVec4(128f, 4f, 3f, 1.5f)
                        .putMat4f(c.view)
                        .putMat4f(projection)
                        .putIVec4(0, 0, 0, width)
                        .putVec4(4f, 4f, 8f, 1f)
                        .putIVec4(1, 1, 8, -1)
                        .putVec4(0f, 0f, 0f, 0f)
                        .putVec4(0.4f, 0.9f, 0.1f, 1f)
                        .putVec4(1f, 0f, 0.01f, 0.02f)
                        .putMat4f(Matrix4f())
                        .putIVec4(0, 5, 3, 0)
                        .putMat4f(Matrix4f())
                        .putMat4f(invProj)
                        .putVec4(0f, 0f, 0f, 0f)
                        .get()
                    val cmd = context.allocateRecordingCommandBuffer()
                    val outImg = output.ensure(width, height)
                    output.transitionLayoutIfNeeded(cmd)
                    val guides = guideOutputs.mapValues { (_, g) ->
                        g.ensure(width, height).also { g.transitionLayoutIfNeeded(cmd) }
                    }
                    val primaryHits = state.primaryHits(width, height)
                    state.worldGrid.prepare(cmd)
                    val owner = wave.bindingOwner
                    owner.writeSettings(settingsBuf)
                    owner.updateFrameBindings(
                        outImg,
                        tlas = bindings.tlasHandle,
                        geometryTable = bindings.geometryTableHandle,
                        geometryTableOffset = bindings.geometryTableOffset,
                        geometryTableSize = bindings.geometryTableSize,
                        extraTextures = listOf(materialAtlas, inputs.diffuse),
                        extraStorageBuffers = mapOf(
                            PathTraceLayout.ACCUMULATION_BINDING to StorageBufferBinding(state.unusedStorage.handle()),
                            PathTraceLayout.SKY_CACHE_BINDING to StorageBufferBinding(state.skyCache.handle()),
                            PathTraceLayout.WORLD_GRID_BINDING to StorageBufferBinding(state.worldGrid.handle()),
                            PathTraceLayout.NEE_AT_STORAGE_BINDING to StorageBufferBinding(state.unusedStorage.handle()),
                            PathTraceLayout.SHARC_STORAGE_BINDING to StorageBufferBinding(state.unusedStorage.handle()),
                            PathTraceLayout.PROXY_REQUEST_BINDING to StorageBufferBinding(
                                bindings.proxyRequestBufferHandle, 0L, bindings.proxyRequestSizeBytes,
                            ),
                            PathTraceLayout.PRIMARY_HIT_BINDING to StorageBufferBinding(primaryHits),
                        ),
                        extraStorageImages = guides,
                    )
                    wave.useSettingsOf(owner)
                    sky.useSettingsOf(owner)
                    sky.dispatchGroups(
                        cmd,
                        (GpuSkyCache.WIDTH + GpuSkyCache.GROUP_X - 1) / GpuSkyCache.GROUP_X,
                        (GpuSkyCache.HEIGHT + GpuSkyCache.GROUP_Y - 1) / GpuSkyCache.GROUP_Y,
                    )
                    barrier(cmd)
                    val waveFrame = PathWaveFrame(width, height, spec = c.spec)
                    state.recordQueueReset(cmd)
                    wave.traceCamera(cmd, waveFrame, sample = 0)
                    wave.tracePrimary(cmd, waveFrame, sample = 0, hasBounces = true)
                    wave.traceBounces(cmd, waveFrame, sample = 0, state.bounceTraceArgsAddress())
                    wave.traceReflections(cmd, waveFrame, sample = 0, state.reflectionTraceArgsAddress())

                    val depthImg = guides.getValue(PathTraceLayout.DEPTH_OUTPUT_BINDING)
                    MemoryStack.stackPush().use { stack ->
                        val imgBarrier = VkImageMemoryBarrier.calloc(2, stack)
                        for ((idx, img) in listOf(outImg.image, depthImg.image).withIndex()) {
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
                        region[0].imageOffset().set(width / 2, height / 2, 0)
                        region[0].imageExtent().set(1, 1, 1)
                        vkCmdCopyImageToBuffer(cmd, depthImg.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, depthReadback.handle(), region)
                        for (idx in 0..1) {
                            imgBarrier[idx].oldLayout(VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL).newLayout(VK_IMAGE_LAYOUT_GENERAL)
                                .srcAccessMask(VK_ACCESS_TRANSFER_READ_BIT).dstAccessMask(VK_ACCESS_SHADER_WRITE_BIT)
                        }
                        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, stages, 0, null, null, imgBarrier)
                        val hostBarrier = VkMemoryBarrier.calloc(1, stack)
                        hostBarrier[0].sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER)
                            .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(VK_ACCESS_HOST_READ_BIT)
                        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, 0, hostBarrier, null, null)
                    }
                    bindings.markSubmitted(context.enqueueOnEngineEncoder(cmd))

                    val bytes = MemoryUtil.memAlloc(patchPixels * 8).order(ByteOrder.nativeOrder())
                    try {
                        readback.read(bytes)
                        var sum = 0.0
                        for (p in 0 until patchPixels) {
                            val r = halfToFloat(bytes.getShort(p * 8))
                            val g = halfToFloat(bytes.getShort(p * 8 + 2))
                            val b = halfToFloat(bytes.getShort(p * 8 + 4))
                            sum += (r + g + b) / 3.0
                        }
                        lastMean = (sum / patchPixels).toFloat()
                    } finally {
                        MemoryUtil.memFree(bytes)
                    }
                }
                val depthBytes = MemoryUtil.memAlloc(4).order(ByteOrder.nativeOrder())
                val centerDepth = try {
                    depthReadback.read(depthBytes)
                    depthBytes.getFloat(0)
                } finally {
                    MemoryUtil.memFree(depthBytes)
                }
                results[c.label] = lastMean
                assertTrue(centerDepth > 0f, "Case ${c.label} missed scene geometry")
            }

            val floorBounce = results.getValue("floor-Bounce")
            val ceilingBounce = results.getValue("ceiling-Bounce")
            assertTrue(floorBounce > 0f, "Floor radiance must be positive: $results")
            assertTrue(ceilingBounce > 0f, "Ceiling indirect radiance must be positive: $results")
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
