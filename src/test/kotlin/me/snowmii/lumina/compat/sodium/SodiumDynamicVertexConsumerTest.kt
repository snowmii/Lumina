package me.snowmii.lumina.compat.sodium

import com.mojang.blaze3d.vertex.DefaultVertexFormat
import com.mojang.blaze3d.vertex.VertexConsumer
import net.caffeinemc.mods.sodium.api.vertex.buffer.VertexBufferWriter
import net.caffeinemc.mods.sodium.api.vertex.format.common.EntityVertex
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SodiumDynamicVertexConsumerTest {

    private class MockWriterConsumer : VertexConsumer, VertexBufferWriter {
        var pushedCount = 0
        override fun addVertex(x: Float, y: Float, z: Float): VertexConsumer = this
        override fun setColor(r: Int, g: Int, b: Int, a: Int): VertexConsumer = this
        override fun setColor(color: Int): VertexConsumer = this
        override fun setUv(u: Float, v: Float): VertexConsumer = this
        override fun setUv1(u: Int, v: Int): VertexConsumer = this
        override fun setUv2(u: Int, v: Int): VertexConsumer = this
        override fun setUv3(u: Float, v: Float): VertexConsumer = this
        override fun setNormal(x: Float, y: Float, z: Float): VertexConsumer = this
        override fun setLineWidth(width: Float): VertexConsumer = this

        override fun push(stack: MemoryStack, ptr: Long, count: Int, format: com.mojang.renderpearl.api.vertex.VertexFormat) {
            pushedCount += count
        }
    }

    @Test
    fun `sodium consumer implements VertexBufferWriter and forwards push`() {
        val delegate = MockWriterConsumer()
        val emitted = ArrayList<List<FloatArray>>()
        val consumer = SodiumVertexConsumerFactory.create(delegate, 4) { pos, uv, col, alpha, _ ->
            emitted += listOf(pos.copyOf(), uv.copyOf(), col.copyOf(), alpha.copyOf())
        }

        assertTrue(consumer is VertexBufferWriter)
        val writer = VertexBufferWriter.tryOf(consumer)
        assertNotNull(writer)
        assertTrue(writer.canUseIntrinsics())

        MemoryStack.stackPush().use { stack ->
            val count = 4
            val buffer = stack.malloc(EntityVertex.STRIDE * count)
            val ptr = MemoryUtil.memAddress(buffer)

            for (i in 0 until count) {
                EntityVertex.write(
                    ptr + i * EntityVertex.STRIDE,
                    i * 1.5f, 2.0f, 3.0f,
                    0xFF804020.toInt(),
                    i * 0.25f, 0.75f,
                    0, 0, 0
                )
            }

            writer.push(stack, ptr, count, EntityVertex.FORMAT)
        }

        assertEquals(4, delegate.pushedCount)
        assertEquals(1, emitted.size)

        val pos = emitted[0][0]
        assertEquals(0.0f, pos[0])
        assertEquals(1.5f, pos[3])
        assertEquals(3.0f, pos[6])
        assertEquals(4.5f, pos[9])

        val uvs = emitted[0][1]
        assertEquals(0.0f, uvs[0])
        assertEquals(0.75f, uvs[1])
        assertEquals(0.25f, uvs[2])
        assertEquals(0.75f, uvs[3])

        val colors = emitted[0][2]
        assertEquals(0x20 / 255f, colors[0])
        assertEquals(0x40 / 255f, colors[1])
        assertEquals(0x80 / 255f, colors[2])

        val alphas = emitted[0][3]
        assertEquals(1.0f, alphas[0])
    }
}
