package me.snowmii.lumina.gi

import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.textures.BindlessTextureRegistry
import me.snowmii.lumina.vk.commands.GpuImage
import me.snowmii.lumina.vk.commands.ImageBinding
import me.snowmii.lumina.vk.commands.clearColorImage
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.commands.transitionToGeneral
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.withTestGpu
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PathIndirectVulkanTest {
    @Test
    fun pathTracerInitializesAllWavefrontPipelinesAndExecutesSkyCache() = withTestGpu { gpu ->
        val ctx = gpu.context
        me.snowmii.lumina.vk.pipeline.TextureTable(ctx, PathTraceLayout.PRESENT_BINDINGS.size, 128, 16).use { table ->
            table.resize(16, 0)
            PathTraceLayout.createDescriptorSet(ctx, table.layout) { table.set }.use { descriptors ->
                val skyPipe = descriptors.createCompute("assets/lumina/shaders/sky_cache_build.spv")
                val neePipe = descriptors.createCompute("assets/lumina/shaders/nee_at_prepare.spv")
                val gridPipe = descriptors.createCompute("assets/lumina/shaders/world_grid_resolve.spv")
                val specMotion = descriptors.createCompute("assets/lumina/shaders/path_specular_motion.spv")
                val camera = descriptors.createCompute("assets/lumina/shaders/path_camera.spv")
                val primary = descriptors.createCompute("assets/lumina/shaders/path_primary.spv")
                val shadow = descriptors.createCompute("assets/lumina/shaders/path_shadow.spv")
                val resolve = descriptors.createCompute("assets/lumina/shaders/path_resolve.spv")
                val rt = if (ctx.rayTracingPipelineEnabled) descriptors.createRayGen("assets/lumina/shaders/path_bounce_rgen.spv", (1 shl 0) or (1 shl 10) or (1 shl 12)) else null
                val rtSer = if (ctx.invocationReorderEnabled) descriptors.createRayGen("assets/lumina/shaders/path_bounce_ser_rgen.spv", (1 shl 0) or (1 shl 10) or (1 shl 12)) else null
                val rtTail = if (ctx.rayTracingPipelineEnabled) descriptors.createRayGen("assets/lumina/shaders/path_bounce_tail_rgen.spv", (1 shl 0) or (1 shl 12)) else null
                try {
                    camera.compile((1 shl 1) or (1 shl 14))
                    primary.compile((1 shl 0) or (1 shl 1))
                    rt?.compile((1 shl 0) or (1 shl 10))
                    rtSer?.compile((1 shl 0) or (1 shl 10))
                    rtTail?.compile(1 shl 0)
                    val skyBuf = DeviceBuffer.createDeviceLocal(ctx.vkDevice, PathTraceLayout.SKY_CACHE_BYTES, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT, false)
                    val readback = DeviceBuffer.createHostVisible(ctx.vkDevice, 64L, VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT, preferCached = true)
                    val dummyImg = GpuImage.create2D(ctx.vkDevice, 1, 1, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, VK10.VK_IMAGE_USAGE_STORAGE_BIT or VK10.VK_IMAGE_USAGE_SAMPLED_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT, arrayView = true)
                    val dummyStorage = DeviceBuffer.createDeviceLocal(ctx.vkDevice, 64L, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or org.lwjgl.vulkan.KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR, true)
                    val tlasSizes = me.snowmii.lumina.vk.accel.tlasSizes(ctx.vkDevice, 0, org.lwjgl.vulkan.KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
                    val tlasBuf = DeviceBuffer.createDeviceLocal(ctx.vkDevice, maxOf(256L, tlasSizes.structure), VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or org.lwjgl.vulkan.KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, true)
                    val tlas = me.snowmii.lumina.vk.accel.AccelerationStructure.create(ctx.vkDevice, tlasBuf, org.lwjgl.vulkan.KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR, tlasBuf.size())
                    try {
                        val b = ImageBinding(dummyImg.view, dummyImg.image, VK10.VK_FORMAT_R16G16B16A16_SFLOAT)
                        val cmd = ctx.allocateRecordingCommandBuffer()
                        cmd.transitionToGeneral(VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT, dummyImg.image)
                        cmd.clearColorImage(dummyImg.image, 0f)
                        cmd.memoryBarrier(VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, ctx.shaderStages, VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT)
                        MemoryStack.stackPush().use { stack ->
                            val settings = stack.calloc(PathTraceDescriptorSet.SETTINGS_SIZE)
                            settings.putFloat(208, 0f).putFloat(212, 0.5f).putFloat(216, 0.866f)
                            settings.putFloat(224, 1f).putFloat(228, 0f).putFloat(232, 0.00465f)
                            descriptors.writeSettings(settings)
                        }
                        val storageMap = PathTraceLayout.STORAGE_BINDINGS.associateWith { id ->
                            StorageBufferBinding(if (id == PathTraceLayout.SKY_CACHE_BINDING) skyBuf.handle() else dummyStorage.handle())
                        }
                        val imageMap = PathTraceLayout.STORAGE_IMAGE_BINDINGS.associateWith { b }
                        descriptors.updateFrameBindings(b, tlas.handle(), dummyStorage.handle(), List(PathTraceLayout.TEXTURE_SLOT_COUNT) { b }, storageMap, imageMap)
                        descriptors.dispatchGroups(cmd, skyPipe, PathTraceLayout.SKY_CACHE_GROUPS_X, PathTraceLayout.SKY_CACHE_GROUPS_Y)
                        cmd.memoryBarrier(VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_SHADER_WRITE_BIT, VK10.VK_ACCESS_TRANSFER_READ_BIT)
                        cmd.copyBuffer(skyBuf.handle(), readback.handle(), 64L)
                        ctx.enqueueOnEngineEncoder(cmd)
                        ctx.waitForDeviceIdle()
                        val floats = readback.mapped().asFloatBuffer()
                        assertTrue(floats.get(0).isFinite() && floats.get(1).isFinite() && floats.get(2).isFinite())
                        assertEquals(432, PathTraceDescriptorSet.SETTINGS_SIZE)
                    } finally {
                        tlas.close(); tlasBuf.close()
                        dummyStorage.close(); dummyImg.close(); readback.close(); skyBuf.close()
                    }
                } finally {
                    rtTail?.close(); rtSer?.close(); rt?.close(); resolve.close(); shadow.close(); primary.close(); camera.close()
                    specMotion.close(); gridPipe.close(); neePipe.close(); skyPipe.close()
                }
            }
        }
    }
}
