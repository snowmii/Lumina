package me.snowmii.lumina.engine.geometry

import com.mojang.blaze3d.vertex.VertexConsumer
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertSame

class DynamicVertexConsumerTest {
    @Test
    fun completeVerticesReachTheDelegatesBulkPath() {
        val delegated = ArrayList<List<Any?>>()
        val delegate = Proxy.newProxyInstance(
            VertexConsumer::class.java.classLoader, arrayOf(VertexConsumer::class.java),
        ) { proxy, method, arguments ->
            if (method.name == "addVertex" && arguments?.size == 11) delegated += arguments.toList()
            else error("Bulk submission fell back to ${method.name}")
            proxy
        } as VertexConsumer
        var captured = 0
        val consumer = DynamicVertexConsumer(delegate, 3) { _, _, _, _, _ -> captured++ }
        repeat(3) { consumer.addVertex(it.toFloat(), 2f, 3f, 0x7F804020, .1f, .2f, 17, 31, 0f, 1f, 0f) }
        consumer.finish()
        assertEquals(1, captured)
        assertEquals(3, delegated.size)
        assertEquals(listOf(0f, 2f, 3f, 0x7F804020, .1f, .2f, 17, 31, 0f, 1f, 0f), delegated.first())
    }

    private fun sink(): VertexConsumer = Proxy.newProxyInstance(
        VertexConsumer::class.java.classLoader, arrayOf(VertexConsumer::class.java),
    ) { proxy, _, _ -> proxy } as VertexConsumer

    @Test
    fun bulkAndFluentVerticesPreserveFinalUvTintAndAlphaAtDrawBoundary() {
        val captured = ArrayList<List<Any>>()
        val consumer = DynamicVertexConsumer(sink(), 4) { p, uv, rgb, alpha, lights ->
            captured += listOf(p.copyOf(), uv.copyOf(), rgb.copyOf(), alpha.copyOf(), lights.copyOf())
        }
        for (i in 0..2) {
            consumer.addVertex(i.toFloat(), 2f, 3f, 0xFF804020.toInt(), .1f, .2f, 0, 0, 0f, 1f, 0f)
        }
        assertSame(consumer, consumer.addVertex(4f, 5f, 6f).setUv(.8f, .9f).setColor(255, 0, 0, 128))
        assertEquals(0, captured.size)
        consumer.finish()
        consumer.finish()
        assertEquals(1, captured.size)
        assertContentEquals(floatArrayOf(0f, 2f, 3f, 1f, 2f, 3f, 2f, 2f, 3f, 4f, 5f, 6f), captured[0][0] as FloatArray)
        assertContentEquals(floatArrayOf(.1f, .2f, .1f, .2f, .1f, .2f, .8f, .9f), captured[0][1] as FloatArray)
        assertEquals(128f / 255f, (captured[0][2] as FloatArray)[0])
        assertContentEquals(floatArrayOf(1f, 1f, 1f, 128f / 255f), captured[0][3] as FloatArray)
    }

    @Test
    fun consecutiveTrianglesAndIncompleteDrawsDoNotMix() {
        val triangles = ArrayList<FloatArray>()
        val consumer = DynamicVertexConsumer(sink(), 3) { p, _, _, _, _ -> triangles += p.copyOf() }
        repeat(6) { consumer.addVertex(it.toFloat(), 0f, 0f) }
        consumer.finish()
        consumer.addVertex(99f, 0f, 0f)
        consumer.finish()
        repeat(3) { consumer.addVertex((10 + it).toFloat(), 0f, 0f) }
        consumer.finish()
        assertEquals(3, triangles.size)
        assertEquals(listOf(0f, 3f, 10f), triangles.map { it[0] })
    }

    @Test
    fun dynamicVertexConsumerCapturesLightsProperly() {
        val capturedLights = ArrayList<IntArray>()
        val consumer = DynamicVertexConsumer(sink(), 4) { _, _, _, _, lights ->
            capturedLights += lights.copyOf()
        }
        val light1 = (15 shl 4) or 15 // block light 15, intrinsic emission 15
        val light2 = (15 shl 4) or 0  // block light 15, non-emissive
        consumer.addVertex(0f, 0f, 0f, 0xFFFFFFFF.toInt(), 0f, 0f, 0, light1, 0f, 1f, 0f)
        consumer.addVertex(1f, 0f, 0f, 0xFFFFFFFF.toInt(), 1f, 0f, 0, light1, 0f, 1f, 0f)
        consumer.addVertex(1f, 1f, 0f, 0xFFFFFFFF.toInt(), 1f, 1f, 0, light1, 0f, 1f, 0f)
        consumer.addVertex(0f, 1f, 0f, 0xFFFFFFFF.toInt(), 0f, 1f, 0, light1, 0f, 1f, 0f)
        consumer.finish()

        consumer.addVertex(0f, 0f, 0f, 0xFFFFFFFF.toInt(), 0f, 0f, 0, light2, 0f, 1f, 0f)
        consumer.addVertex(1f, 0f, 0f, 0xFFFFFFFF.toInt(), 1f, 0f, 0, light2, 0f, 1f, 0f)
        consumer.addVertex(1f, 1f, 0f, 0xFFFFFFFF.toInt(), 1f, 1f, 0, light2, 0f, 1f, 0f)
        consumer.addVertex(0f, 1f, 0f, 0xFFFFFFFF.toInt(), 0f, 1f, 0, light2, 0f, 1f, 0f)
        consumer.finish()

        assertEquals(2, capturedLights.size)
        val emission1 = ((capturedLights[0][0] and 15) / 15f).coerceIn(0f, 1f)
        val emission2 = ((capturedLights[1][0] and 15) / 15f).coerceIn(0f, 1f)
        assertEquals(1f, emission1)
        assertEquals(0f, emission2)
    }
}
