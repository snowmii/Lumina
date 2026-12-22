package me.snowmii.lumina.scene.features

import me.snowmii.lumina.scene.MeshBucketBuilder
import me.snowmii.lumina.scene.TriangleRecord
import net.minecraft.util.LightCoordsUtil
import org.joml.Matrix4f
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CaptureVertexConsumerTest {
    private class Quad(val argb: Int, val light: Int)

    private fun records(lightIsOwnGlow: Boolean, vararg quads: Quad): List<IntArray> {
        val builder = MeshBucketBuilder()
        val consumer = FeatureCapture.CaptureVertexConsumer(
            builder, TriangleRecord.LAYER_CUTOUT, nonOpaque = true, Matrix4f(), 0f, lightIsOwnGlow,
        )
        val corners = listOf(1f to 0f, 1f to 1f, 0f to 1f, 0f to 0f)
        quads.forEachIndexed { i, quad ->
            for ((x, y) in corners) consumer.addVertex(x, y, i.toFloat()).setUv(x, 1f - y).setColor(quad.argb).setLight(quad.light)
        }
        consumer.finish()
        val mesh = builder.build()
        val bytes = ByteBuffer.allocate(mesh.recordCount * TriangleRecord.BYTES).order(ByteOrder.LITTLE_ENDIAN)
        mesh.writeRecords(bytes)
        val words = IntArray(bytes.capacity() / 4) { bytes.getInt(it * 4) }
        return words.toList().chunked(TriangleRecord.BYTES / 4) { it.toIntArray() }
    }

    @Test
    fun everyParticleKeepsItsOwnColourAndGlow() {
        val red = 0xFFFF0000.toInt()
        val blue = 0xFF0000FF.toInt()
        val (first, second) = records(true, Quad(red, LightCoordsUtil.pack(15, 0)), Quad(blue, LightCoordsUtil.pack(0, 15)))
        assertEquals(0xFF, TriangleRecord.tint(first, 0) and 0xFFFFFF)
        assertEquals(0xFF0000, TriangleRecord.tint(second, 0) and 0xFFFFFF)
        assertTrue(TriangleRecord.emission(first, 0) > 0f)
        assertEquals(0f, TriangleRecord.emission(second, 0))
    }

    @Test
    fun torchlightOnAMobDoesNotMakeItGlow() {
        val (mob) = records(false, Quad(-1, LightCoordsUtil.pack(15, 0)))
        assertEquals(0f, TriangleRecord.emission(mob, 0))
    }
}
