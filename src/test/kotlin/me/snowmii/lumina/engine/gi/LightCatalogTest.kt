package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.engine.accel.MAX_EMITTER_BOOST
import me.snowmii.lumina.engine.accel.SectionAccelArrays
import me.snowmii.lumina.engine.accel.compensateSmallEmitters
import me.snowmii.lumina.engine.accel.sectionEmitters
import me.snowmii.lumina.engine.geometry.TriangleRecord
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class LightCatalogTest {

    /** Up-facing triangle at height [y] over cell (x, z), section-local. */
    private fun accel(vararg triangles: Triple<FloatArray, Float, Int>): SectionAccelArrays {
        val vertices = FloatArray(triangles.size * 9)
        val attrs = IntArray(triangles.size * TriangleRecord.UINTS)
        triangles.forEachIndexed { t, (v, emission, _) ->
            v.copyInto(vertices, t * 9)
            TriangleRecord.write(attrs, t * TriangleRecord.UINTS, TriangleRecord.LAYER_SOLID,
                0f, 0f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, emissionLevel = emission)
        }
        return SectionAccelArrays(vertices, attrs, triangles.size, 0)
    }

    // Top face of the block at (3, 4, 5): counter-clockwise from above, so its winding normal points up.
    private val glowstoneTop = floatArrayOf(3f, 5f, 5f, 3f, 5f, 6f, 4f, 5f, 6f)
    // Torch-like sliver inside the block at (7, 1, 2), facing +x.
    private val torchSide = floatArrayOf(7.5625f, 1f, 2.4375f, 7.5625f, 1.625f, 2.4375f, 7.5625f, 1.625f, 2.5625f)

    @Test
    fun emissiveTrianglesBecomeTheCellBehindTheirFace() {
        val emitters = sectionEmitters(accel(
            Triple(glowstoneTop, 1f, 0),
            Triple(torchSide, 14f / 15f, 0),
            Triple(floatArrayOf(0f, 1f, 0f, 0f, 1f, 1f, 1f, 1f, 1f), 0f, 0), // not emissive
        ))
        assertEquals(4, emitters.size)
        val glowstone = 3 + 4 * 16 + 5 * 256
        val torch = 7 + 1 * 16 + 2 * 256
        assertEquals(torch or (14 shl 12), emitters[0])
        assertEquals(glowstone or (15 shl 12), emitters[2])
        // Glowstone top: x 0..16, y 16..16, z 0..16 sixteenths of its cell.
        assertEquals(bounds(0, 16, 0, 16, 16, 16), emitters[3])
        assertEquals(bounds(9, 0, 7, 9, 10, 9), emitters[1])
    }

    @Test
    fun smallEmittersCarryAFullBlocksFluxAndFullCubesStayAsTheyAre() {
        val arrays = accel(
            Triple(glowstoneTop, 1f, 0),
            Triple(torchSide, 14f / 15f, 0),
            // Lantern-sized box face: 6/16 x 7/16 x 6/16, side at x = 5/16.
            Triple(floatArrayOf(10.3125f, 0f, 3.3125f, 10.3125f, 0.4375f, 3.3125f, 10.3125f, 0.4375f, 3.6875f), 1f, 0),
            Triple(floatArrayOf(10.6875f, 0f, 3.3125f, 10.6875f, 0.4375f, 3.6875f, 10.6875f, 0.4375f, 3.3125f), 1f, 0),
        )
        compensateSmallEmitters(arrays.vertices, arrays.attrs, arrays.triangleCount)
        fun level(t: Int) = Float.fromBits(arrays.attrs[t * TriangleRecord.UINTS + 7])
        assertEquals(1f, level(0)) // glowstone: on the cell boundary
        assertEquals(14f / 15f * MAX_EMITTER_BOOST, level(1)) // a single sliver: tiny box, capped
        // Lantern: box 0.375 x 0.4375 x 0.375 -> area 0.9375, boost 6.4.
        assertEquals(6.4f, level(2), 1.0e-3f)
        assertEquals(level(2), level(3))
    }

    private fun bounds(minX: Int, minY: Int, minZ: Int, maxX: Int, maxY: Int, maxZ: Int) =
        minX or (minY shl 5) or (minZ shl 10) or (maxX shl 15) or (maxY shl 20) or (maxZ shl 25)

    @Test
    fun indicesStayStableAndTheGpuWordsMatchTheShaderLookups() {
        val catalog = LightCatalog()
        val sectionA = intArrayOf(0 or (15 shl 12), 1, 1 or (7 shl 12), 2)          // (0,0,0) and (1,0,0)
        val sectionB = intArrayOf(5 or (14 shl 12), 3)                              // section (-1, -4, 2): (-11, -64, 32)
        catalog.rebuild { visit -> visit(0, 0, 0, sectionA); visit(-1, -4, 2, sectionB) }
        assertEquals(3, catalog.count)
        assertEquals(15L + 7 + 14, catalog.totalPower)
        assertLookups(catalog, mapOf(Triple(0, 0, 0) to 0, Triple(1, 0, 0) to 1, Triple(-11, -64, 32) to 2))

        // Light (1,0,0) goes out: the others keep their index, the freed one has no power.
        val version = catalog.version
        catalog.rebuild { visit -> visit(0, 0, 0, intArrayOf(0 or (15 shl 12), 1)); visit(-1, -4, 2, sectionB) }
        assertEquals(version + 1, catalog.version)
        assertEquals(15L + 14, catalog.totalPower)
        assertLookups(catalog, mapOf(Triple(0, 0, 0) to 0, Triple(-11, -64, 32) to 2))
        val words = IntArray(catalog.wordCount()).also { catalog.write(it, 0) }
        assertContentEquals(doubleArrayOf(15.0 / 29, 0.0, 14.0 / 29), aliasProbabilities(words, catalog.count), 1.0e-6)

        // A new light reuses the freed index; an unchanged scene changes nothing.
        catalog.rebuild { visit -> visit(0, 0, 0, intArrayOf(0 or (15 shl 12), 1, 2 or (3 shl 12), 4)); visit(-1, -4, 2, sectionB) }
        assertLookups(catalog, mapOf(Triple(0, 0, 0) to 0, Triple(2, 0, 0) to 1, Triple(-11, -64, 32) to 2))
        val settled = catalog.version
        catalog.rebuild { visit -> visit(0, 0, 0, intArrayOf(0 or (15 shl 12), 1, 2 or (3 shl 12), 4)); visit(-1, -4, 2, sectionB) }
        assertEquals(settled, catalog.version)
    }

    /** Exact per-light probability of luminaGlobalLightSample's alias lookup (uniform slot, then threshold). */
    private fun aliasProbabilities(words: IntArray, count: Int): DoubleArray {
        val p = DoubleArray(count)
        for (i in 0..<count) {
            val threshold = Float.fromBits(words[count * 4 + i * 2]).toDouble().coerceIn(0.0, 1.0)
            p[i] += threshold / count
            p[words[count * 4 + i * 2 + 1]] += (1 - threshold) / count
        }
        return p
    }

    private fun assertContentEquals(expected: DoubleArray, actual: DoubleArray, tolerance: Double) {
        assertEquals(expected.size, actual.size)
        for (i in expected.indices) assertEquals(expected[i], actual[i], tolerance)
    }

    /** Mirrors luminaFindBlockLight and luminaLoadBlockLight. */
    private fun assertLookups(catalog: LightCatalog, expected: Map<Triple<Int, Int, Int>, Int>) {
        val words = IntArray(catalog.wordCount()).also { catalog.write(it, 0) }
        val hash = catalog.count * 6
        val mask = catalog.hashSize() - 1
        for ((cell, index) in expected) {
            var slot = LightCatalog.blockHash(cell.first, cell.second, cell.third) and mask
            var found = -1
            while (words[hash + slot] != 0) {
                val light = words[hash + slot] - 1
                val y = words[light * 4 + 1].toShort().toInt()
                if (words[light * 4] == cell.first && y == cell.second && words[light * 4 + 2] == cell.third) {
                    found = light
                    break
                }
                slot = (slot + 1) and mask
            }
            assertEquals(index, found, "light at $cell")
        }
    }
}
