package me.snowmii.lumina.gi

import me.snowmii.lumina.scene.EmitterFace
import me.snowmii.lumina.scene.EmissiveQuads
import me.snowmii.lumina.scene.LightOwner
import me.snowmii.lumina.scene.SectionEmitters
import me.snowmii.lumina.scene.SurfaceLight
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.withTestGpu
import net.minecraft.core.BlockPos
import org.joml.Vector2f
import org.joml.Vector3f
import org.lwjgl.vulkan.VK10
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LightSamplingVulkanTest {
    private fun lamp(owner: LightOwner, at: BlockPos) = SurfaceLight(
        owner, at,
        listOf(
            EmitterFace(
                Vector3f(0f, 0f, 0f), Vector3f(1f, 0f, 0f), Vector3f(0f, 1f, 0f),
                Vector2f(0f, 0f), Vector2f(1f, 0f), Vector2f(0f, 1f),
                emission = 15f, tint = -1, texture = EmissiveQuads.TERRAIN_TEX, flags = 0,
            ),
        ),
    )

    private fun SceneLightSink.identity(): Pair<Int, Int> {
        val id = numbers.slots.active.getInt(0)
        return id to numbers.slots.generation(id)
    }

    @Test
    fun aLightIsStillItselfAfterMovingOrGoingDark() {
        val sink = SceneLightSink()
        val mob = LightOwner(LightOwner.Kind.ENTITY, 42L)
        fun show(vararg lights: SurfaceLight) = sink.putMoving(SectionEmitters(lights.toList()))
        assertTrue(show(lamp(mob, BlockPos(1, 2, 3))) > 0)
        val first = sink.identity()
        show(lamp(mob, BlockPos(2, 2, 3)))
        assertEquals(first, sink.identity())
        show()
        assertTrue(sink.numbers.slots.active.isEmpty)
        show(lamp(mob, BlockPos(9, 2, 3)))
        assertEquals(first, sink.identity())
    }

    @Test
    fun aPushedLampThatLandsIsStillTheSameLight() {
        val sink = SceneLightSink()
        val lamp = SectionEmitters(listOf(lamp(LightOwner(LightOwner.Kind.BLOCK, 7L), BlockPos.ZERO)))
        sink.putMoving(lamp)
        val pushed = sink.identity()
        sink.putTerrainSection(0L, lamp)
        sink.putMoving(SectionEmitters(emptyList()))
        assertEquals(pushed, sink.identity())
        assertEquals(1, sink.numbers.slots.active.size)
        assertTrue(sink.numbers.slots.drainDarkened().isEmpty())
        sink.removeTerrainSection(0L)
        assertTrue(sink.numbers.slots.active.isEmpty)
    }

    @Test
    fun aNumberGivenToAnotherLightIsNotMistakenForTheOldOne() {
        val sink = SceneLightSink()
        val seen = HashMap<Pair<Int, Int>, LightOwner>()
        for (i in 0L..<500L) {
            val owner = LightOwner(LightOwner.Kind.ENTITY, i)
            sink.putMoving(SectionEmitters(listOf(lamp(owner, BlockPos.ZERO))))
            assertEquals(owner, seen.getOrPut(sink.identity()) { owner })
        }
        assertTrue(sink.numbers.slots.end < 100)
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
