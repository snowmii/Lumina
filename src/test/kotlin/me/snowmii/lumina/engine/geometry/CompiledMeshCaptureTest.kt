package me.snowmii.lumina.engine.geometry

import com.mojang.blaze3d.vertex.BufferBuilder
import com.mojang.blaze3d.vertex.ByteBufferBuilder
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import me.snowmii.lumina.LuminaRenderState
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.SectionCompiler
import java.nio.ByteOrder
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
                        .setLight(LuminaRenderState.packEmissionAndNormal(0xF000F0, 7, 0xABCD))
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
                        false
                    }
                    assertEquals(1, count)
                }
            }
        }
    }

    @Test
    fun thinSheetFlagMarksOnlyFlaggedQuadsOnEveryVertex() {
        ByteBufferBuilder(1024).use { storage ->
            val builder = BufferBuilder(storage, PrimitiveTopology.QUADS, ChunkSectionLayer.SOLID.vertexFormat())
            for (quad in 0..<2) for (corner in 0..<4) {
                builder.addVertex(quad * 8f + corner, 1f, 2f).setColor(255, 255, 255, 255).setUv(0f, 0f)
                    .setLight(LuminaRenderState.packEmissionAndNormal(0xF000F0, 7, 0xABCD))
                    .setNormal(0f, 0f, 1f)
            }
            builder.buildOrThrow().use { mesh ->
                val results = SectionCompiler.Results()
                results.renderedLayers[ChunkSectionLayer.SOLID] = mesh
                walkMeshQuads(results) { _, _, _, positions, _, _, _ -> positions[0] < 1f }
                val format = mesh.drawState().format()
                val light = format.getElement("UV2")!!
                val raw = mesh.vertexBuffer().duplicate().order(ByteOrder.nativeOrder())
                for (vertex in 0..<8) {
                    val bit = raw.getShort(light.offset() + vertex * format.vertexSize + 2).toInt() and THIN_SHEET_UV2_BIT
                    assertEquals(if (vertex < 4) THIN_SHEET_UV2_BIT else 0, bit, "vertex $vertex")
                }
            }
        }
    }

    @Test
    fun meshCaptureRetainsOriginalEpochAndRevision() {
        val epoch = GeometryStore.epoch()
        val revision = GeometryCapture.beginMeshCapture()
        GeometryStore.clear()
        val capture = GeometryCapture.finish()
        assertEquals(epoch, capture.epoch)
        assertEquals(revision, capture.sourceRevision)
        assertEquals(CanonicalCapture.EMPTY, GeometryCapture.finish())
    }
}
