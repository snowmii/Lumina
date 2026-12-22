package me.snowmii.lumina.gi

import me.snowmii.lumina.scene.EmitterFace
import me.snowmii.lumina.scene.EmissiveQuads
import me.snowmii.lumina.scene.SectionEmitters
import me.snowmii.lumina.scene.SurfaceLight
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.withTestGpu
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import org.joml.Vector2f
import org.joml.Vector3f
import org.lwjgl.vulkan.VK10
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LightSamplingVulkanTest {
    @Test
    fun staticAndDynamicLightsAllocateDistinctIdsAndDeduplicateByHash() {
        val sink = SceneLightSink()
        val face = EmitterFace(
            Vector3f(0f, 0f, 0f), Vector3f(1f, 0f, 0f), Vector3f(0f, 1f, 0f),
            Vector2f(0f, 0f), Vector2f(1f, 0f), Vector2f(0f, 1f),
            emission = 15f, tint = 0xFFFFFFFF.toInt(), texture = TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX,
            flags = EmissiveQuads.TERRAIN_TEX,
        )
        val pos = BlockPos(1, 2, 3)
        val secKey = SectionPos.asLong(0, 0, 0)
        val base1 = sink.putTerrainSection(secKey, SectionEmitters(listOf(SurfaceLight(pos, listOf(face)))))
        assertTrue(base1 > 0)
        assertEquals(1, sink.terrainArena.sections.size)
        val dyn1 = sink.putDynamicEmitter(42L, pos, listOf(face))
        val dyn2 = sink.putDynamicEmitter(42L, pos, listOf(face))
        assertEquals(dyn1, dyn2)
        assertTrue(dyn1 in 10 until (1 shl 16))
        sink.dynamicEmitters.dirtyIds.clear()
        assertEquals(dyn1, sink.putDynamicEmitter(42L, pos, listOf(face)))
        assertTrue(sink.dynamicEmitters.dirtyIds.isEmpty())
        sink.removeDynamicEmitter(42L)
        assertTrue(sink.dynamicEmitters.activeIds.isEmpty)
        sink.removeTerrainSection(secKey)
        assertTrue(sink.terrainArena.sections.isEmpty())
    }

    @Test
    fun worldGridClearsAndLightSamplingShaderCompiles() = withTestGpu { gpu ->
        val ctx = gpu.context
        WorldGrid(ctx).use { grid ->
            assertTrue(WorldGrid.BYTE_SIZE > 0L)
            assertEquals(65536, WorldGrid.CELLS)
            val cmd = ctx.allocateRecordingCommandBuffer()
            grid.prepare(cmd)
            assertEquals(1, grid.frame)
            cmd.memoryBarrier(
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT,
            )
            ctx.enqueueOnEngineEncoder(cmd)
            ctx.waitForDeviceIdle()
        }
        DeviceBuffer.createDeviceLocal(ctx.vkDevice, PathTraceLayout.SKY_CACHE_BYTES, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false).use { sky ->
            assertTrue(sky.size() == (256 * 129 + 2) * 16L)
        }
        me.snowmii.lumina.textures.BindlessTextureRegistry(ctx, PathTraceLayout.PRESENT_BINDINGS.size, 128, TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX).use { tex ->
            PathTraceLayout.createDescriptorSet(ctx, tex.layout) { tex.set }.use { ds ->
                val pipeline = ds.createCompute("light_sampling_test.spv")
                pipeline.close()
            }
        }
    }
}
