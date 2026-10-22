package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.geometry.SectionGeometry
import me.snowmii.lumina.engine.geometry.TriangleRecord
import me.snowmii.lumina.engine.material.AtlasAlphaMask
import kotlin.random.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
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
        for ((alpha, packed) in listOf(0 to 0, 25 to 0, 26 to 0x55, 255 to 0x55, 256 to 0xAA)) {
            val data = OpacityMicromapData.bakeTriangle(mask { _, _ -> alpha }, uv)
            assertTrue(data.all { it == packed.toByte() }, "alpha=$alpha")
        }
        assertTrue(OpacityMicromapData.bakeTriangle(AtlasAlphaMask.EMPTY, uv).all { it == 0xAA.toByte() })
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
            val data = OpacityMicromapData.bakeTriangle(mask, uv)
            repeat(20000) {
                var b = random.nextFloat()
                var c = random.nextFloat()
                if (b + c > 1f) { b = 1f - b; c = 1f - c }
                val n = 1 shl OpacityMicromapData.LEVEL
                val x = (b * n).toInt()
                val y = (c * n).toInt()
                val upper = b * n - x + c * n - y >= 1f
                val index = microtriangleIndex(x, y, upper, OpacityMicromapData.LEVEL)
                val state = (data[index / 4].toInt() ushr ((index % 4) * 2)) and 3
                if (state < 2) {
                    classified++
                    val u = (uv[0] * (1f - b - c) + uv[2] * b + uv[4] * c) * mask.width
                    val v = (uv[1] * (1f - b - c) + uv[3] * b + uv[5] * c) * mask.height
                    // Texel edges may shift by the bake tolerance.
                    fun nearEdge(t: Float) = minOf(t - kotlin.math.floor(t), kotlin.math.ceil(t) - t) <
                        OpacityMicromapData.TEXEL_TOLERANCE
                    if (nearEdge(u) || nearEdge(v)) return@repeat
                    val alpha = mask.opacity(u.toInt().coerceIn(0, mask.width - 1),
                        v.toInt().coerceIn(0, mask.height - 1))
                    assertTrue(alpha <= 255)
                    assertEquals(if (alpha >= 26) 1 else 0, state)
                }
            }
        }
        assertTrue(classified > 30000, "Samples should bypass shader alpha tests: $classified / 80000")
    }

    @Test
    fun blockFaceCutoutEdgesNeedNoShaderAlphaTest() {
        // A 16-texel sprite on a block face, shrunk toward its centre the way Minecraft bakes UVs.
        val shrink = 4f / 16384f
        val uv = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f).map { it + (0.5f - it) * shrink }.toFloatArray()
        val data = OpacityMicromapData.bakeTriangle(mask { x, y -> if ((x + y) % 2 == 0) 255 else 0 }, uv)
        val n = 1 shl OpacityMicromapData.LEVEL
        for (index in 0 until n * n) assertTrue((data[index / 4].toInt() ushr ((index % 4) * 2)) and 3 < 2, "microtriangle $index")
    }

    @Test
    fun repeatedUvTrianglesShareMicromapsAndGlassStaysUnknown() {
        val attrs = IntArray(TriangleRecord.UINTS * 4)
        for (i in 0..3) {
            val base = i * TriangleRecord.UINTS
            attrs[base + 2] = 1f.toBits()
            attrs[base + 5] = 1f.toBits()
            attrs[base + 6] = if (i < 2) TriangleRecord.LAYER_CUTOUT else TriangleRecord.LAYER_TRANSLUCENT
        }
        // Tiled cutouts need world-position retile, so their exact tests remain shader work.
        attrs[3 * TriangleRecord.UINTS + 6] = TriangleRecord.LAYER_CUTOUT or TriangleRecord.FLAG_TILED
        val fallback = SectionAccelArrays(FloatArray(36), attrs, 0, 4)
        val geometry = SectionGeometry.EMPTY
        val prepared = prepareBlas(fallback)
        val opacity = OpacityMicromapData.bake(prepared, fallback,
            mask { x, _ -> if (x < 8) 255 else 0 })
        assertEquals(1, opacity.triangles.size)
        assertContentEquals(intArrayOf(0, 0, OpacityMicromapData.UNKNOWN, OpacityMicromapData.UNKNOWN), opacity.indices)
        assertContentEquals(intArrayOf(2), opacity.geometryUsage)
    }

    @Test
    fun uniformTrianglesUseSpecialIndicesWithoutAllocatingMicromapData() {
        val attrs = IntArray(TriangleRecord.UINTS)
        attrs[2] = 1f.toBits()
        attrs[5] = 1f.toBits()
        attrs[6] = TriangleRecord.LAYER_CUTOUT
        val fallback = SectionAccelArrays(FloatArray(9), attrs, 0, 1)
        val geometry = SectionGeometry.EMPTY
        val prepared = prepareBlas(fallback)
        for ((alpha, expected) in listOf(0 to -1, 255 to -2, 256 to -3)) {
            val opacity = OpacityMicromapData.bake(prepared, fallback, mask { _, _ -> alpha })
            assertContentEquals(intArrayOf(expected), opacity.indices)
            assertTrue(opacity.triangles.isEmpty())
            assertEquals(0, opacity.geometryUsage.single())
        }
    }

    @Test
    fun sectionWorkersShareBakedUvDataAndAtlasReplacementInvalidatesIt() {
        val attrs = IntArray(TriangleRecord.UINTS).apply {
            this[2] = 1f.toBits()
            this[5] = 1f.toBits()
            this[6] = TriangleRecord.LAYER_CUTOUT
        }
        val fallback = SectionAccelArrays(FloatArray(9), attrs, 0, 1)
        val geometry = SectionGeometry.EMPTY
        val prepared = prepareBlas(fallback)
        val atlas = mask { x, _ -> if (x < 8) 255 else 0 }
        Executors.newFixedThreadPool(4).use { workers ->
            val start = CountDownLatch(1)
            val pending = (0 until 8).map {
                workers.submit<ByteArray> {
                    start.await()
                    OpacityMicromapData.bake(prepared, fallback, atlas).triangles.single()
                }
            }
            start.countDown()
            val results = pending.map { it.get() }
            for (data in results) assertSame(results.first(), data)
            assertContentEquals(OpacityMicromapData.bakeTriangle(atlas,
                floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f)), results.first())
        }
        val replacement = OpacityMicromapData.bake(prepared, fallback, mask { _, _ -> 255 })
        assertContentEquals(intArrayOf(OpacityMicromapData.OPAQUE), replacement.indices)
        assertTrue(replacement.triangles.isEmpty())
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
