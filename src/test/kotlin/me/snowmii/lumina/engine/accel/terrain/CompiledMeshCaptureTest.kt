package me.snowmii.lumina.engine.accel.terrain

import com.mojang.blaze3d.vertex.BufferBuilder
import com.mojang.blaze3d.vertex.ByteBufferBuilder
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import me.snowmii.lumina.engine.accel.terrain.walkMeshQuads
import me.snowmii.lumina.engine.material.Emission
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.SectionCompiler
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class CompiledMeshCaptureTest {
    @Test
    fun finishedMeshPreservesGeometryUvsTintAndEncodedEmissionAcrossLayers() {
        val vertices = floatArrayOf(2f, 3f, 4f, 3f, 3f, 4f, 3f, 4f, 4f, 2f, 4f, 4f)
        val uvs = floatArrayOf(.2f, .3f, .4f, .3f, .4f, .5f, .2f, .5f)
        for (layer in ChunkSectionLayer.entries) {
            ByteBufferBuilder(1024).use { storage ->
                val builder = BufferBuilder(storage, PrimitiveTopology.QUADS, layer.vertexFormat())
                for (corner in 0..<4) {
                    builder.addVertex(vertices[corner * 3], vertices[corner * 3 + 1], vertices[corner * 3 + 2])
                        .setColor(64, 128, 192, 255).setUv(uvs[corner * 2], uvs[corner * 2 + 1])
                        .setLight(Emission.packVertexLight(0xF000F0, 7))
                        .setNormal(0f, 0f, 1f)
                }
                builder.buildOrThrow().use { mesh ->
                    val results = SectionCompiler.Results()
                    results.renderedLayers[layer] = mesh
                    var count = 0
                    walkMeshQuads(results) { actualLayer, opaque, translucent, positions, texture, colors, emission ->
                        count++
                        assertEquals(layer, actualLayer)
                        assertEquals(layer == ChunkSectionLayer.SOLID, opaque)
                        assertEquals(layer == ChunkSectionLayer.TRANSLUCENT, translucent)
                        assertContentEquals(vertices, positions)
                        assertContentEquals(uvs, texture)
                        assertContentEquals(FloatArray(12) { (it % 3 + 1) * 64f / 255f }, colors)
                        assertEquals(7, emission)
                    }
                    assertEquals(1, count)
                }
            }
        }
    }
}
