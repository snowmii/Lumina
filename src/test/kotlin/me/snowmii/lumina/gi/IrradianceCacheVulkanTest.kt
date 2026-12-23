package me.snowmii.lumina.gi

import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.accel.AccelerationStructure
import me.snowmii.lumina.vk.accel.tlasSizes
import me.snowmii.lumina.vk.commands.GpuImage
import me.snowmii.lumina.vk.commands.ImageBinding
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.commands.transitionToGeneral
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.pipeline.TextureTable
import me.snowmii.lumina.vk.withTestGpu
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRAccelerationStructure.*
import org.lwjgl.vulkan.VK10.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class IrradianceCacheVulkanTest {
    @Test
    fun patchesThatLearnFromEachOtherKeepTheTrueBrightness() = withTestGpu { gpu ->
        val links = averageOfEachLink(gpu.context, TEACH_CHAIN to 1500)
        links.forEachIndexed { link, brightness -> assertEquals(1f, brightness, 0.05f, "link $link of ${links.toList()}") }
    }

    @Test
    fun aPatchThatIsReadButNoLongerTaughtIsForgotten() = withTestGpu { gpu ->
        assertEquals(List(LINKS) { 0f }, averageOfEachLink(gpu.context, TEACH_CHAIN to 100, READ to 60).toList())
    }

    @Test
    fun changingSizeNeverMakesAPatchSlowerToNoticeADimmedLight() = withTestGpu { gpu ->
        val (resized, _, unchanged) = averageOfEachLink(gpu.context, TEACH_BRIGHT to 200, TEACH_DIM to 32)
        assertTrue(resized <= unchanged, "resized $resized, unchanged $unchanged")
    }

    private fun averageOfEachLink(ctx: VulkanContext, vararg phases: Pair<Int, Int>): FloatArray {
        val storage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
        val reportBytes = PATCHES * LINKS * 4L
        val average = FloatArray(LINKS)
        TextureTable(ctx, PathTraceLayout.PRESENT_BINDINGS.size, 128, 16).use { textures ->
            textures.resize(16, 0)
            PathTraceLayout.createDescriptorSet(ctx, textures.layout) { textures.set }.use { set ->
                val stage = set.createCompute("irradiance_cache_test.spv")
                val update = set.createCompute("assets/lumina/shaders/irradiance_cache_update.spv")
                val cells = SurfaceCells.irradiance(ctx)
                val report = DeviceBuffer.createDeviceLocal(ctx.vkDevice, reportBytes, storage or VK_BUFFER_USAGE_TRANSFER_SRC_BIT, false)
                val readback = DeviceBuffer.createHostVisible(ctx.vkDevice, reportBytes, VK_BUFFER_USAGE_TRANSFER_DST_BIT, preferCached = true)
                val image = GpuImage.create2D(
                    ctx.vkDevice, 1, 1, VK_FORMAT_R16G16B16A16_SFLOAT,
                    VK_IMAGE_USAGE_STORAGE_BIT or VK_IMAGE_USAGE_SAMPLED_BIT, arrayView = true,
                )
                val sizes = tlasSizes(ctx.vkDevice, 0, VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
                val tlasBuffer = DeviceBuffer.createDeviceLocal(
                    ctx.vkDevice, maxOf(256L, sizes.structure), storage or VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, true,
                )
                val tlas = AccelerationStructure.create(ctx.vkDevice, tlasBuffer, VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR, tlasBuffer.size())
                try {
                    val binding = ImageBinding(image.view, image.image, VK_FORMAT_R16G16B16A16_SFLOAT)
                    MemoryStack.stackPush().use { stack ->
                        set.writeSettings(stack.calloc(PathTraceDescriptorSet.SETTINGS_SIZE).putFloat(CACHE_TOLERANCE_OFFSET, 0.1f))
                    }
                    set.updateFrameBindings(
                        binding, tlas.handle(), report.handle(), List(PathTraceLayout.TEXTURE_SLOT_COUNT) { binding },
                        PathTraceLayout.STORAGE_BINDINGS.associateWith {
                            StorageBufferBinding(if (it == PathTraceLayout.IRRADIANCE_CACHE_BINDING) cells.handle else report.handle())
                        },
                        PathTraceLayout.STORAGE_IMAGE_BINDINGS.associateWith { binding },
                    )
                    val cmd = ctx.allocateRecordingCommandBuffer()
                    cmd.transitionToGeneral(VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT, image.image)
                    val access = VK_ACCESS_SHADER_READ_BIT or VK_ACCESS_SHADER_WRITE_BIT
                    for (mode in phases.flatMap { (mode, frames) -> List(frames) { mode } }) {
                        cells.prepare(cmd)
                        set.dispatchGroups(cmd, stage, PATCHES / SurfaceCells.GROUP_SIZE, LINKS, (mode shl MODE_SHIFT) or cells.frame)
                        cmd.memoryBarrier(ctx.shaderStages, ctx.shaderStages, access, access)
                        set.dispatchGroups(cmd, update, SurfaceCells.BUCKETS / SurfaceCells.GROUP_SIZE, 1, cells.frame)
                        cmd.memoryBarrier(ctx.shaderStages, ctx.shaderStages, access, access)
                    }
                    set.dispatchGroups(cmd, stage, PATCHES / SurfaceCells.GROUP_SIZE, LINKS, READ shl MODE_SHIFT)
                    cmd.memoryBarrier(ctx.shaderStages, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT)
                    cmd.copyBuffer(report.handle(), readback.handle(), reportBytes)
                    ctx.enqueueOnEngineEncoder(cmd)
                    ctx.waitForDeviceIdle()
                    val learned = readback.mapped().asFloatBuffer()
                    for (link in 0..<LINKS) average[link] = (0..<PATCHES).sumOf { learned.get(link * PATCHES + it).toDouble() }.toFloat() / PATCHES
                } finally {
                    tlas.close(); tlasBuffer.close(); image.close(); readback.close(); report.close(); cells.close()
                    update.close(); stage.close()
                }
            }
        }
        return average
    }

    private companion object {
        const val PATCHES = 1024
        const val LINKS = 5
        const val MODE_SHIFT = 28
        const val TEACH_CHAIN = 0
        const val READ = 1
        const val TEACH_BRIGHT = 2
        const val TEACH_DIM = 3
        const val CACHE_TOLERANCE_OFFSET = 384
    }
}
