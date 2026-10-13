package me.snowmii.lumina.compat.sodium

import me.snowmii.lumina.engine.geometry.emptySectionCapture
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexEncoder
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.impl.CompactChunkVertex
import net.minecraft.core.Direction
import org.lwjgl.system.MemoryUtil
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SodiumSectionCaptureTest {
    @Test
    fun `decode Sodium encoder output with negative and fractional positions and UV bias`() {
        val quad = ChunkVertexEncoder.Vertex.uninitializedQuad()
        for (i in quad.indices) {
            quad[i].apply {
                x = -1.25f + i
                y = 16.5f
                z = 0.125f
                u = if (i < 2) 0f else 1f
                v = if (i % 2 == 0) 0.25f else 0.75f
                color = 0xff804020.toInt()
                ao = 1f
            }
        }
        val buffer = MemoryUtil.memAlloc(CompactChunkVertex.STRIDE * 4).order(ByteOrder.nativeOrder())
        try {
            CompactChunkVertex().encoder.write(MemoryUtil.memAddress(buffer), 5, quad, 255)
            // Lumina's emission occupies spare bits; it must not affect any axis.
            for (i in quad.indices) {
                val offset = i * CompactChunkVertex.STRIDE
                buffer.putInt(offset, buffer.getInt(offset) or (3 shl 30))
                buffer.putInt(offset + 4, buffer.getInt(offset + 4) or (3 shl 30))
            }
            val vertices = FloatArray(12)
            val uvs = FloatArray(8)
            val colors = FloatArray(12)
            SodiumSectionCapture.decodeQuad(buffer, 0, vertices, uvs, colors)
            assertEquals(15, SodiumSectionCapture.decodeEmission(buffer, 0))
            for (i in quad.indices) {
                assertEquals(quad[i].x, vertices[i * 3])
                assertEquals(quad[i].y, vertices[i * 3 + 1])
                assertEquals(quad[i].z, vertices[i * 3 + 2])
                assertEquals(quad[i].u, uvs[i * 2])
                assertEquals(quad[i].v, uvs[i * 2 + 1])
                assertEquals(32f / 255f, colors[i * 3])
                assertEquals(64f / 255f, colors[i * 3 + 1])
                assertEquals(128f / 255f, colors[i * 3 + 2])
            }
        } finally {
            MemoryUtil.memFree(buffer)
        }
    }

    @Test
    fun `directional visibility regions are combined in Lumina direction layout`() {
        val visibility = SodiumSectionCapture.decodeConnectivity(longArrayOf(1L shl 5, 1L shl (5 * 8)))
        val downToEast = 1L shl (Direction.DOWN.ordinal * 6 + Direction.EAST.ordinal)
        val eastToDown = 1L shl (Direction.EAST.ordinal * 6 + Direction.DOWN.ordinal)
        assertEquals(downToEast or eastToDown, visibility)
    }

    @Test
    fun `empty build removes geometry and retains complete air connectivity`() {
        val capture = emptySectionCapture(7, 12)
        assertTrue(capture.fallback.isEmpty())
        assertEquals((1L shl 36) - 1, capture.connectivity)
        assertEquals(7, capture.epoch)
        assertEquals(12, capture.canonical.sourceRevision)
    }
}
