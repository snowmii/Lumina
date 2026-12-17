package me.snowmii.lumina.engine.material.opacity

import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.accel.terrain.SectionAccelArrays
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class OpacityMicromapDataTest {
    @Test
    fun birdCurveCoversEveryMicrotriangleExactlyOnce() {
        assertEquals(0, microtriangleIndex(0, 0, false, 1))
        assertEquals(1, microtriangleIndex(0, 0, true, 1))
        assertEquals(2, microtriangleIndex(1, 0, false, 1))
        assertEquals(3, microtriangleIndex(0, 1, false, 1))
        for (level in 0..6) {
            val n = 1 shl level
            val indices = ArrayList<Int>()
            for (y in 0 until n) for (x in 0 until n - y) {
                indices += microtriangleIndex(x, y, false, level)
                if (x + y < n - 1) indices += microtriangleIndex(x, y, true, level)
            }
            assertEquals((0 until n * n).toList(), indices.sorted())
        }
    }

    @Test
    fun cutoutThresholdAndAnimatedAlphaRemainExact() {
        val uv = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f)
        for ((alpha, packed) in listOf(0 to 0, 127 to 0, 128 to 0x55, 255 to 0x55, 256 to 0xAA)) {
            val data = OpacityMicromapData.bakeTriangle(mask { _, _ -> alpha }, uv, LEVEL)
            assertTrue(data.all { it == packed.toByte() }, "alpha=$alpha")
        }
        assertTrue(OpacityMicromapData.bakeTriangle(AtlasAlphaMask.EMPTY, uv, LEVEL).all { it == 0xAA.toByte() })
    }

    @Test
    fun classifiedMicrotrianglesNeverChangeCoverageAcrossRotatedAndMirroredUvs() {
        val mask = mask { x, y -> if (x == 5 && y == 6) 256 else if ((x / 4 + y / 4) % 2 == 0) 255 else 0 }
        val random = Random(811)
        val permutations = listOf(
            floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f),
            floatArrayOf(1f, 1f, 1f, 0f, 0f, 1f),
            floatArrayOf(0.1f, 0.2f, 0.9f, 0.15f, 0.3f, 0.8f),
            floatArrayOf(-0.1f, 0.1f, 1.1f, 0.2f, 0.5f, 1.2f),
        )
        var classified = 0
        for (uv in permutations) {
            val data = OpacityMicromapData.bakeTriangle(mask, uv, LEVEL)
            repeat(20000) {
                var b = random.nextFloat()
                var c = random.nextFloat()
                if (b + c > 1f) { b = 1f - b; c = 1f - c }
                val n = 1 shl LEVEL
                val x = (b * n).toInt()
                val y = (c * n).toInt()
                val upper = b * n - x + c * n - y >= 1f
                val index = microtriangleIndex(x, y, upper, LEVEL)
                val state = (data[index / 4].toInt() ushr ((index % 4) * 2)) and 3
                if (state < 2) {
                    classified++
                    val u = (uv[0] * (1f - b - c) + uv[2] * b + uv[4] * c) * mask.width
                    val v = (uv[1] * (1f - b - c) + uv[3] * b + uv[5] * c) * mask.height
                    fun nearEdge(t: Float, size: Int) = minOf(t - kotlin.math.floor(t), kotlin.math.ceil(t) - t) <
                        OpacityMicromapData.texelTolerance(size)
                    if (nearEdge(u, mask.width) || nearEdge(v, mask.height)) return@repeat
                    val alpha = mask.opacity(u.toInt().coerceIn(0, mask.width - 1),
                        v.toInt().coerceIn(0, mask.height - 1))
                    assertTrue(alpha <= 255)
                    assertEquals(if (alpha >= OpacityMicromapData.CUTOUT_OPACITY) 1 else 0, state)
                }
            }
        }
        assertTrue(classified > 0)
    }

    @Test
    fun blockFaceCutoutEdgesNeedNoShaderAlphaTest() {
        val uv = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f)
        val checkerboard = mask { x, y -> if ((x + y) % 2 == 0) 255 else 0 }
        val level = OpacityMicromapData.levelFor(checkerboard, uv, DEVICE_MAX_LEVEL)
        val data = OpacityMicromapData.bakeTriangle(checkerboard, uv, level)
        val n = 1 shl level
        for (index in 0 until n * n) assertTrue((data[index / 4].toInt() ushr ((index % 4) * 2)) and 3 < 2, "microtriangle $index")
    }

    @Test
    fun glassTrianglesStayUnknown() {
        val attrs = IntArray(TriangleRecord.UINTS * 3)
        for (i in 0..2) {
            val layer = if (i == 2) TriangleRecord.LAYER_TRANSLUCENT else TriangleRecord.LAYER_CUTOUT
            writeRecord(attrs, i * TriangleRecord.UINTS, layer)
        }
        val fallback = SectionAccelArrays(FloatArray(27), attrs, 0, 3)
        val opacity = OpacityMicromapData.bake(fallback,
            mask { x, _ -> if (x < 8) 255 else 0 }, DEVICE_MAX_LEVEL)
        assertEquals(OpacityMicromapData.UNKNOWN, opacity.indices[2], "translucent glass")
    }

    @Test
    fun uniformOnlyPacketsSkipOpacityMicromaps() {
        val attrs = IntArray(TriangleRecord.UINTS)
        writeRecord(attrs, 0, TriangleRecord.LAYER_CUTOUT)
        val fallback = SectionAccelArrays(FloatArray(9), attrs, 0, 1)
        // A null-micromap special-index buffer faulted NVIDIA BLAS builds; these fall back to the shader alpha test.
        for (alpha in listOf(0, 255, 256)) {
            assertSame(OpacityMicromapData.EMPTY, OpacityMicromapData.bake(fallback, mask { _, _ -> alpha }, DEVICE_MAX_LEVEL))
        }
    }

    @Test
    fun concurrentSectionBakesAgreeAndAtlasReplacementInvalidatesThem() {
        val attrs = IntArray(TriangleRecord.UINTS).apply {
            writeRecord(this, 0, TriangleRecord.LAYER_CUTOUT)
        }
        val fallback = SectionAccelArrays(FloatArray(9), attrs, 0, 1)
        val atlas = mask { x, _ -> if (x < 8) 255 else 0 }
        Executors.newFixedThreadPool(4).use { workers ->
            val start = CountDownLatch(1)
            val pending = (0 until 8).map {
                workers.submit<Int> {
                    start.await()
                    OpacityMicromapData.bake(fallback, atlas, DEVICE_MAX_LEVEL).indices.single()
                }
            }
            start.countDown()
            for (future in pending) assertEquals(0, future.get())
            val uv = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f)
            val expected = OpacityMicromapData.bakeTriangle(atlas, uv, OpacityMicromapData.levelFor(atlas, uv, DEVICE_MAX_LEVEL))
            assertContentEquals(expected, atlas.opacityRegistry(DEVICE_MAX_LEVEL).snapshot().triangles.single())
        }
        val replacement = OpacityMicromapData.bake(fallback, mask { _, _ -> 255 }, DEVICE_MAX_LEVEL)
        assertSame(OpacityMicromapData.EMPTY, replacement)
    }

    @Test
    fun sharedAtlasRegistryKeepsStableIndicesAcrossSections() {
        val atlas = mask { x, _ -> if (x < 8) 255 else 0 }
        val firstAttrs = IntArray(TriangleRecord.UINTS).apply {
            TriangleRecord.write(this, 0, TriangleRecord.LAYER_CUTOUT, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 1f)
        }
        val secondAttrs = IntArray(TriangleRecord.UINTS * 2).apply {
            TriangleRecord.write(this, 0, TriangleRecord.LAYER_CUTOUT, 1f, 1f, 1f, 0f, 0f, 1f, 0f, 0f, 1f)
            TriangleRecord.write(this, TriangleRecord.UINTS, TriangleRecord.LAYER_CUTOUT, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 1f)
        }
        val first = OpacityMicromapData.bake(SectionAccelArrays(FloatArray(9), firstAttrs, 0, 1), atlas, DEVICE_MAX_LEVEL)
        val second = OpacityMicromapData.bake(SectionAccelArrays(FloatArray(18), secondAttrs, 0, 2), atlas, DEVICE_MAX_LEVEL)

        assertEquals(0, first.indices[0])
        assertEquals(1, first.layout.requiredTriangles)
        assertEquals(1, second.indices[0])
        assertEquals(0, second.indices[1])
        assertEquals(2, second.layout.requiredTriangles)
        assertSame(first.layout.registry, second.layout.registry)
        assertEquals(2, atlas.opacityRegistry(DEVICE_MAX_LEVEL).snapshot().triangleCount)
    }

    private companion object {
        const val LEVEL = 5
        const val DEVICE_MAX_LEVEL = 12
    }

    private fun writeRecord(attrs: IntArray, base: Int, layer: Int) {
        TriangleRecord.write(attrs, base, layer, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 1f)
    }

    private fun mask(alpha: (Int, Int) -> Int): AtlasAlphaMask {
        val words = IntArray(128)
        for (y in 0..15) for (x in 0..15) {
            val pixel = y * 16 + x
            words[pixel / 2] = words[pixel / 2] or (alpha(x, y) shl ((pixel % 2) * 16))
        }
        return AtlasAlphaMask(16, 16, words)
    }
}
