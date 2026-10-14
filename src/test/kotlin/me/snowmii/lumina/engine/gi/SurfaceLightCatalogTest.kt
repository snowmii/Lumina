package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.engine.accel.SectionAccelArrays
import me.snowmii.lumina.engine.accel.sectionEmitterSurfaces
import me.snowmii.lumina.engine.geometry.TriangleRecord
import me.snowmii.lumina.engine.material.AtlasAlphaMask
import me.snowmii.lumina.engine.material.SurfaceEmissionAtlas
import net.minecraft.core.BlockPos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SurfaceLightCatalogTest {
    private fun face(cell: Int = 0, emission: Float = -1f): IntArray = intArrayOf(cell) +
        floatArrayOf(0f, 1f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 1f, 1f, emission).map { it.toRawBits() }

    private fun build(atlas: SurfaceEmissionAtlas, alpha: AtlasAlphaMask, records: IntArray = face()): IntArray =
        SurfaceLightCatalog().build(2, mapOf(BlockPos.asLong(0, 0, 0) to 0, BlockPos.asLong(1, 0, 0) to 1), atlas, alpha) {
            it(0, 0, 0, records)
        }

    private fun alpha(width: Int, height: Int, value: Int = 255) =
        AtlasAlphaMask(width, height, IntArray((width * height + 1) / 2) { value or (value shl 16) })

    private fun probabilities(words: IntArray, descriptor: Int): List<Float> =
        (0..<words[descriptor + 10]).map {
            Float.fromBits(words[descriptor + 13 + it * 3 + 2])
        }

    @Test
    fun aliasPicksAndUploadedPdfAgreeIncludingDarkAndClippedTexels() {
        for (pixels in listOf(byteArrayOf(0, 64, 0, -1), byteArrayOf(0, 0, 0, -1))) {
            val records = face()
            records[10] = 0.125f.toRawBits()
            records[12] = 0.875f.toRawBits()
            val words = build(SurfaceEmissionAtlas(4, 1, pixels), alpha(4, 1), records)
            val descriptor = words[words[0] + 9]
            val p = probabilities(words, descriptor)
            val aliasBase = descriptor + 13
            val actual = DoubleArray(p.size)
            for (i in p.indices) {
                val threshold = Float.fromBits(words[aliasBase + i * 3]).toDouble()
                val alternate = words[aliasBase + i * 3 + 1]
                assertTrue(threshold in 0.0..1.0)
                assertTrue(alternate in p.indices)
                actual[i] += threshold / p.size
                actual[alternate] += (1.0 - threshold) / p.size
            }
            assertEquals(1.0, actual.sum(), 1e-12)
            for (i in p.indices) {
                assertEquals(p[i].toDouble(), actual[i], 1e-7)
                assertEquals(actual[i].toFloat(), Float.fromBits(words[aliasBase + i * 3 + 2]))
                if (p[i] == 0f) assertEquals(0.0, actual[i])
            }
        }
    }

    @Test
    fun darkTexelsHaveZeroMassAndRepeatedTexturesShareOneCdf() {
        val pixels = byteArrayOf(0, 64, 0, 0, -128, 0, 0, -1)
        val words = build(SurfaceEmissionAtlas(4, 2, pixels), alpha(4, 2), face() + face(1))
        assertEquals(1, words[1]); assertEquals(1, words[3])
        val first = words[words[0] + 9]
        assertEquals(first, words[words[2] + 9])
        val p = probabilities(words, first)
        assertEquals(1f, p.sum(), 1e-6f)
        for (i in listOf(0, 2, 3, 5, 6)) assertEquals(0f, p[i])
        assertEquals(64f / 447f, p[1], 1e-6f)
        assertEquals(128f / 447f, p[4], 1e-6f)
        assertEquals(255f / 447f, p[7], 1e-6f)
        // Independent alias inversion: no selected bin has zero probability.
        for (i in 0..<10000) {
            val u = i / 10000f * p.size
            val bin = u.toInt()
            val selected = if (u - bin < Float.fromBits(words[first + 13 + bin * 3])) bin
                else words[first + 14 + bin * 3]
            assertTrue(p[selected] > 0f)
        }
    }

    @Test
    fun uniformClippedMapsNeedNoTexelTable() {
        val records = face()
        records[10] = 0.125f.toRawBits()
        records[12] = 0.875f.toRawBits()
        val words = build(SurfaceEmissionAtlas(4, 1, ByteArray(4) { -1 }), alpha(4, 1), records)
        val texture = words[words[0] + 9]
        assertTrue(texture < 0) // inline flag skips even the texture descriptor on the GPU
        val descriptor = texture and Int.MAX_VALUE
        assertEquals(0, words[descriptor + 10])
        assertEquals(13, words.size - descriptor)
        assertEquals(1f, Float.fromBits(words[descriptor + 11]))
    }

    @Test
    fun precomputedFaceAliasesAndInverseUvAgreeForSkewedFaces() {
        val second = face(emission = 2f)
        second[4] = 2f.toRawBits() // U = (2,0,0)
        second[7] = 0.5f.toRawBits() // V = (0.5,0,1), skewed and twice the area
        val words = build(SurfaceEmissionAtlas(1, 1, byteArrayOf(-1)), alpha(1, 1), face(emission = 1f) + second)
        val base = words[0]
        assertEquals(2, words[1])
        val actual = DoubleArray(2)
        for (i in 0..1) {
            val threshold = Float.fromBits(words[base + i * 22 + 20]).toDouble()
            val alternate = words[base + i * 22 + 21]
            actual[i] += threshold / 2
            actual[alternate] += (1 - threshold) / 2
        }
        assertEquals(0.2, actual[0], 1e-7)
        assertEquals(0.8, actual[1], 1e-7)
        for (i in 0..1) {
            val face = base + i * 22
            assertEquals(actual[i].toFloat(), Float.fromBits(words[face + 10]))
            val d = DoubleArray(3) { axis -> 0.3 * Float.fromBits(words[face + 3 + axis]) + 0.7 * Float.fromBits(words[face + 6 + axis]) }
            assertEquals(0.3, d.indices.sumOf { d[it] * Float.fromBits(words[face + 14 + it]) }, 1e-6)
            assertEquals(0.7, d.indices.sumOf { d[it] * Float.fromBits(words[face + 17 + it]) }, 1e-6)
        }
    }

    @Test
    fun clippedTexelAreaAndOpacityEnterTheProposalMass() {
        val records = face(emission = 1f)
        records[10] = 0.125f.toRawBits()
        records[12] = 0.75f.toRawBits()
        val mask = alpha(4, 1)
        mask.words[0] = 255 // second texel transparent
        val words = build(SurfaceEmissionAtlas(4, 1, ByteArray(4)), mask, records)
        val p = probabilities(words, words[words[0] + 9])
        assertEquals(3, p.size)
        assertEquals(1f / 3f, p[0], 1e-6f) // half-width first texel
        assertEquals(0f, p[1])
        assertEquals(2f / 3f, p[2], 1e-6f)
    }

    @Test
    fun atlasReplacementCannotReuseOldTexelWeightsAndDarkOrHugeMapsFallBack() {
        val catalog = SurfaceLightCatalog()
        fun rebuild(atlas: SurfaceEmissionAtlas) = catalog.build(1, mapOf(BlockPos.asLong(0, 0, 0) to 0), atlas, alpha(2, 1)) {
            it(0, 0, 0, face())
        }
        val a = rebuild(SurfaceEmissionAtlas(2, 1, byteArrayOf(-1, 0)))
        val b = rebuild(SurfaceEmissionAtlas(2, 1, byteArrayOf(0, -1)))
        assertEquals(listOf(1f, 0f), probabilities(a, a[a[0] + 9]))
        assertEquals(listOf(0f, 1f), probabilities(b, b[b[0] + 9]))
        assertEquals(0, rebuild(SurfaceEmissionAtlas(2, 1, byteArrayOf(0, 0)))[1])
        assertEquals(0, build(SurfaceEmissionAtlas(128, 128, ByteArray(128 * 128)), alpha(128, 128), face(emission = 1f))[1])
    }

    @Test
    fun pairedQuadTrianglesProduceOneAffineFaceAndDegenerateUvProducesNone() {
        val vertices = floatArrayOf(0f, 1f, 0f, 0f, 1f, 1f, 1f, 1f, 1f,
            1f, 1f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)
        val attrs = IntArray(2 * TriangleRecord.UINTS)
        // Mirrored UVs exercise the full affine solve rather than an assumed world-axis orientation.
        TriangleRecord.write(attrs, 0, TriangleRecord.LAYER_SOLID, 1f, 0f, 1f, 1f, 0f, 1f, 0f, 1f, 0f, emissionLevel = -1f)
        TriangleRecord.write(attrs, TriangleRecord.UINTS, TriangleRecord.LAYER_SOLID, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 1f, 0f, emissionLevel = -1f)
        val arrays = SectionAccelArrays(vertices, attrs, 2, 0)
        val faces = sectionEmitterSurfaces(arrays)
        assertEquals(15, faces.size)
        assertEquals(0, faces[0])
        assertEquals(1f, Float.fromBits(faces[1]))
        assertEquals(-1f, Float.fromBits(faces[4]))
        attrs.fill(0, 0, 6); attrs.fill(0, TriangleRecord.UINTS, TriangleRecord.UINTS + 6)
        assertTrue(sectionEmitterSurfaces(arrays).isEmpty())
    }
}
