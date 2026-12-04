package me.snowmii.lumina.engine.gi

import com.mojang.blaze3d.buffers.Std140Builder
import me.snowmii.lumina.engine.HardwareRayOutput
import me.snowmii.lumina.engine.HardwareRayPipeline
import me.snowmii.lumina.engine.HardwareRayTracingPipeline
import me.snowmii.lumina.engine.StorageBufferBinding
import me.snowmii.lumina.engine.TracerTextureArray
import me.snowmii.lumina.engine.accel.BlasSizer
import me.snowmii.lumina.engine.accel.FeatureScene
import me.snowmii.lumina.engine.accel.MeshResult
import me.snowmii.lumina.engine.accel.RasterInputs
import me.snowmii.lumina.engine.accel.SectionState
import me.snowmii.lumina.engine.accel.StationaryWorldAnchor
import me.snowmii.lumina.engine.accel.TerrainGpu
import me.snowmii.lumina.engine.accel.TerrainSections
import me.snowmii.lumina.engine.accel.packSectionBuild
import me.snowmii.lumina.engine.geometry.PackedTrianglesBuilder
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.device.BufferSlice
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.device.ImageBinding
import me.snowmii.lumina.vk.device.VulkanContext
import me.snowmii.lumina.vk.memory.VulkanMemory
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
import org.lwjgl.vulkan.EXTDebugUtils
import org.lwjgl.vulkan.EXTRayTracingInvocationReorder
import org.lwjgl.vulkan.EXTShaderAtomicFloat
import org.lwjgl.vulkan.EXTValidationFeatures
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.KHRRayQuery
import org.lwjgl.vulkan.KHRRayTracingPipeline
import org.lwjgl.vulkan.KHRSynchronization2
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VK11
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkApplicationInfo
import org.lwjgl.vulkan.VkBufferImageCopy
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
import org.lwjgl.vulkan.VkExtensionProperties
import org.lwjgl.vulkan.VkImageCreateInfo
import org.lwjgl.vulkan.VkImageMemoryBarrier
import org.lwjgl.vulkan.VkImageViewCreateInfo
import org.lwjgl.vulkan.VkInstance
import org.lwjgl.vulkan.VkInstanceCreateInfo
import org.lwjgl.vulkan.VkMemoryBarrier
import org.lwjgl.vulkan.VkPhysicalDevice
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructureFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2
import org.lwjgl.vulkan.VkPhysicalDeviceRayQueryFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceRayTracingInvocationReorderFeaturesEXT
import org.lwjgl.vulkan.VkPhysicalDeviceRayTracingPipelineFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceShaderAtomicFloatFeaturesEXT
import org.lwjgl.vulkan.VkPhysicalDeviceSynchronization2FeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features
import org.lwjgl.vulkan.VkQueue
import org.lwjgl.vulkan.VkQueueFamilyProperties
import org.lwjgl.vulkan.VkSubmitInfo
import org.lwjgl.vulkan.VkValidationFeaturesEXT
import java.nio.ByteOrder
import java.util.Collections
import kotlin.math.PI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PathIndirectVulkanTest {
    @Test
    fun indirectBounceLightsDiffuseSurfaceWithoutNeeAcrossAllRtModes() {
        assumeTrue(System.getenv("LUMINA_TEST_VULKAN") == "1")
        withVulkan { context, cleanup ->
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

            fun createPipeline(shader: String, source: HardwareRayPipeline?) = HardwareRayPipeline(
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
            val sharcResolve = createPipeline("sharc_resolve", wave.bindingOwner)
            cleanup.addFirst { sharcResolve.close() }

            val gpu = TerrainGpu(context)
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
            val settingsBuf = MemoryUtil.memAlloc(HardwareRayPipeline.SETTINGS_SIZE)
            cleanup.addFirst { MemoryUtil.memFree(settingsBuf) }

            val bindings = requireNotNull(gpu.bindings(anchor))
            cleanup.addFirst { bindings.close() }
            val sharc = state.sharcForFrame(true)

            val baseSpec = GUIDE_RAYS_MODE
            data class Case(val label: String, val preferSer: Boolean, val spec: Int, val view: Matrix4f, val frames: Int)
            val cases = listOf(
                Case("floor-RQ", false, baseSpec, lookFloor, 1),
                Case("floor-SER", true, baseSpec, lookFloor, 1),
                Case("ceiling-RQ", false, baseSpec, lookCeiling, 1),
                Case("ceiling-SER", true, baseSpec, lookCeiling, 1),
                Case("ceiling-SER-sharc", true, baseSpec or SHARC_MODE, lookCeiling, 8),
            )
            val results = LinkedHashMap<String, Float>()

            for (c in cases) {
                var lastMean = 0f
                for (f in 0 until c.frames) {
                    settingsBuf.clear()
                    Std140Builder.intoBuffer(settingsBuf)
                        .putVec4(128f, 4f, 3f, 1.5f)
                        .putMat4f(c.view)
                        .putMat4f(projection)
                        .putIVec4(0, 0, 0, width)
                        .putVec4(4f, 4f, 8f, 1f)
                        .putIVec4(1, f + 1, 8, -1)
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
                    state.clearPrimaryHitsIfNeeded(cmd)
                    val sharcChanged = sharc?.prepare(cmd) ?: 0
                    val owner = wave.bindingOwner
                    owner.writeSettings(settingsBuf)
                    owner.updateFrameBindings(
                        null, null, outImg,
                        tlas = bindings.tlasHandle,
                        geometryTable = bindings.geometryTableHandle,
                        geometryTableOffset = bindings.geometryTableOffset,
                        geometryTableSize = bindings.geometryTableSize,
                        extraTextures = listOf(materialAtlas, inputs.diffuse),
                        extraStorageBuffers = mapOf(
                            PathTraceLayout.ACCUMULATION_BINDING to StorageBufferBinding(state.unusedStorage.handle()),
                            PathTraceLayout.SKY_CACHE_BINDING to StorageBufferBinding(state.skyCache.handle()),
                            PathTraceLayout.NEE_AT_STORAGE_BINDING to StorageBufferBinding(state.unusedStorage.handle()),
                            PathTraceLayout.SHARC_STORAGE_BINDING to StorageBufferBinding(sharc?.handle() ?: state.unusedStorage.handle()),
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
                    val queues = PathQueues(primaryHits, state.primaryHitsAddress(), state.pathListHeaders(width, height))
                    wave.traceCamera(cmd, waveFrame, sample = 0)
                    wave.tracePaths(cmd, waveFrame, sample = 0, bounceLimit = 4, subsurface = false, queues = queues, preferSer = c.preferSer)
                    wave.resolve(cmd, waveFrame, sample = 0)
                    if (c.spec and SHARC_MODE != 0 && sharc != null) {
                        sharcResolve.useSettingsOf(owner)
                        sharcResolve.dispatchGroups(cmd, SharcCache.CAPACITY / SharcCache.RESOLVE_GROUP_SIZE, 1, phase = sharcChanged)
                        barrier(cmd)
                    }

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

            val floorRq = results.getValue("floor-RQ")
            val ceilingRq = results.getValue("ceiling-RQ")
            assertTrue(floorRq > 0f, "Floor radiance must be positive: $results")
            assertTrue(ceilingRq > 0f, "Ceiling indirect radiance must be positive: $results")
            val floorSer = results.getValue("floor-SER")
            assertTrue(
                floorSer > floorRq * 0.5f && floorSer < floorRq * 2f,
                "floor-SER diverged from floor-RQ ($floorRq): $results",
            )
            for (label in listOf("ceiling-SER", "ceiling-SER-sharc")) {
                val value = results.getValue(label)
                assertTrue(
                    value > ceilingRq * 0.5f && value < ceilingRq * 2f,
                    "$label diverged from ceiling-RQ ($ceilingRq): $results",
                )
            }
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

    private fun withVulkan(verify: (VulkanContext, ArrayDeque<() -> Unit>) -> Unit) {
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
                    .messageType(
                        EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT or
                            EXTDebugUtils.VK_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT,
                    )
                    .pfnUserCallback(callback)
                val validation = VkValidationFeaturesEXT.calloc(stack)
                    .sType(EXTValidationFeatures.VK_STRUCTURE_TYPE_VALIDATION_FEATURES_EXT)
                    .pEnabledValidationFeatures(
                        stack.ints(EXTValidationFeatures.VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT),
                    )
                    .pNext(debug.address())
                val app = VkApplicationInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_APPLICATION_INFO)
                    .apiVersion(VK12.VK_API_VERSION_1_2)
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
                    .sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ACCELERATION_STRUCTURE_FEATURES_KHR)
                    .pNext(rayQuery.address())
                val features = VkPhysicalDeviceFeatures2.calloc(stack)
                    .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2).pNext(acceleration.address())
                val physical = (0 until count[0]).map { VkPhysicalDevice(physicals[it], instance) }.first {
                    VK11.vkGetPhysicalDeviceFeatures2(it, features)
                    rayQuery.rayQuery() && acceleration.accelerationStructure()
                }

                vkEnumerateDeviceExtensionProperties(physical, null as String?, count, null)
                val supportedExts = VkExtensionProperties.calloc(count[0]).use { extProps ->
                    vkEnumerateDeviceExtensionProperties(physical, null as String?, count, extProps)
                    (0 until count[0]).map { extProps[it].extensionNameString() }.toSet()
                }
                val hasRtPipeline = "VK_KHR_ray_tracing_pipeline" in supportedExts
                val hasSer = hasRtPipeline && "VK_EXT_ray_tracing_invocation_reorder" in supportedExts

                vkGetPhysicalDeviceQueueFamilyProperties(physical, count, null)
                val families = VkQueueFamilyProperties.calloc(count[0], stack)
                vkGetPhysicalDeviceQueueFamilyProperties(physical, count, families)
                val family = (0 until count[0]).first { families[it].queueFlags() and VK_QUEUE_COMPUTE_BIT != 0 }

                val atomicFloat = VkPhysicalDeviceShaderAtomicFloatFeaturesEXT.calloc(stack)
                    .sType(EXTShaderAtomicFloat.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_ATOMIC_FLOAT_FEATURES_EXT)
                    .shaderBufferFloat32AtomicAdd(true)
                val features12 = VkPhysicalDeviceVulkan12Features.calloc(stack)
                    .sType(VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES).bufferDeviceAddress(true)
                    .runtimeDescriptorArray(true).shaderSampledImageArrayNonUniformIndexing(true)
                    .descriptorBindingPartiallyBound(true).descriptorBindingSampledImageUpdateAfterBind(true)
                    .descriptorBindingVariableDescriptorCount(true).pNext(atomicFloat.address())
                val synchronization2 = VkPhysicalDeviceSynchronization2FeaturesKHR.calloc(stack)
                    .sType(KHRSynchronization2.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SYNCHRONIZATION_2_FEATURES_KHR)
                    .synchronization2(true).pNext(features12.address())
                var nextChain = synchronization2.address()
                if (hasRtPipeline) {
                    val rtPipeFeat = VkPhysicalDeviceRayTracingPipelineFeaturesKHR.calloc(stack)
                        .sType(KHRRayTracingPipeline.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_RAY_TRACING_PIPELINE_FEATURES_KHR)
                        .rayTracingPipeline(true)
                        .rayTracingPipelineTraceRaysIndirect(true)
                        .pNext(nextChain)
                    nextChain = rtPipeFeat.address()
                }
                if (hasSer) {
                    val serFeat = VkPhysicalDeviceRayTracingInvocationReorderFeaturesEXT.calloc(stack)
                        .sType(EXTRayTracingInvocationReorder.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_RAY_TRACING_INVOCATION_REORDER_FEATURES_EXT)
                        .rayTracingInvocationReorder(true)
                        .pNext(nextChain)
                    nextChain = serFeat.address()
                }
                rayQuery.pNext(nextChain)

                val exts = mutableListOf(
                    "VK_KHR_acceleration_structure",
                    "VK_KHR_deferred_host_operations",
                    "VK_KHR_ray_query",
                    "VK_KHR_push_descriptor",
                    "VK_KHR_synchronization2",
                    "VK_EXT_shader_atomic_float",
                )
                if (hasRtPipeline) exts += "VK_KHR_ray_tracing_pipeline"
                if (hasSer) exts += "VK_EXT_ray_tracing_invocation_reorder"
                val extPtrs = stack.mallocPointer(exts.size)
                exts.forEachIndexed { i, name -> extPtrs.put(i, stack.UTF8(name)) }

                val queues = VkDeviceQueueCreateInfo.calloc(1, stack)
                queues[0].sType(VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO).queueFamilyIndex(family)
                    .pQueuePriorities(stack.floats(1f))
                val deviceInfo = VkDeviceCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO)
                    .pEnabledFeatures(VkPhysicalDeviceFeatures.calloc(stack).shaderInt64(true))
                    .pNext(acceleration.address()).pQueueCreateInfos(queues)
                    .ppEnabledExtensionNames(extPtrs)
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
                val transientBuffers = ArrayList<DeviceBuffer>()
                cleanup.addFirst { transientBuffers.forEach { it.close() } }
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
                            assertEquals(
                                VK_SUCCESS,
                                vkBeginCommandBuffer(
                                    command,
                                    VkCommandBufferBeginInfo.calloc(frame).sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO),
                                ),
                            )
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
                        finish()
                    },
                    transientUploader = { data, _, _ ->
                        val size = data.remaining().toLong()
                        val buf = DeviceBuffer.createHostVisible(
                            device, size,
                            VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT or VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
                        )
                        buf.write(data)
                        transientBuffers += buf
                        BufferSlice(buf.handle(), 0L, size)
                    },
                )
                verify(context, cleanup)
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
