package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.engine.accel.SectionAccelArrays
import me.snowmii.lumina.engine.geometry.TriangleRecord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NeeAtCatalogTest {
    private fun triangle(emission: Float = 1f): IntArray {
        val attrs = IntArray(TriangleRecord.UINTS)
        TriangleRecord.write(attrs, 0, TriangleRecord.LAYER_SOLID,
            0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 1f, emissionLevel = emission)
        return sectionNeeAtTriangles(SectionAccelArrays(
            floatArrayOf(0f, 0f, 0.5f, 1f, 0f, 0.5f, 0f, 1f, 0.5f), attrs, 1, 0))
    }

    @Test
    fun captureKeepsExactTriangleAreaAndMappedEmissionSupport() {
        val triangles = triangle(-0.5f)
        assertEquals(NeeAtCatalog.TRIANGLE_WORDS, triangles.size)
        assertEquals(0.5f, Float.fromBits(triangles[15]))
        assertEquals(-0.5f, Float.fromBits(triangles[7]))
        assertTrue(Float.fromBits(triangles[23]) > 0f)
        assertTrue(triangle(0f).isEmpty())
    }

    @Test
    fun catalogKeepsLargeWorldCoordinatesAsIntegersAndFindsNegativeCells() {
        val catalog = NeeAtCatalog.build { consume -> consume(-1_000_001, -4, 1_000_001, triangle()) }
        val words = catalog.words
        assertEquals(-1_000_001, words[0])
        assertEquals(1_000_001, words[2])
        assertEquals(NeeAtCatalog.DISTANT_LIGHTS + 1, catalog.lightCount)
        assertTrue(0 in lights(catalog, -16_000_016, -64, 16_000_016))
    }

    @Test
    fun offsetTrianglesAreListedUnderEveryBlockTheyReach() {
        // A plant quad shifted by its random offset crosses into the next block along x.
        val attrs = IntArray(TriangleRecord.UINTS)
        TriangleRecord.write(attrs, 0, TriangleRecord.LAYER_CUTOUT,
            0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 1f, emissionLevel = 1f)
        val triangles = sectionNeeAtTriangles(SectionAccelArrays(
            floatArrayOf(0.4f, 0f, 0.5f, 1.3f, 0f, 0.5f, 0.4f, 1f, 0.5f), attrs, 1, 0))
        val catalog = NeeAtCatalog.build { consume -> consume(0, 0, 0, triangles) }
        assertTrue(0 in lights(catalog, 0, 0, 0))
        assertTrue(0 in lights(catalog, 1, 0, 0))
    }

    /** Lights in a block's hash chain (collisions included), as the shader's atHitLight walks them. */
    private fun lights(catalog: NeeAtCatalog, x: Int, y: Int, z: Int): List<Int> {
        val heads = catalog.triangleCount * NeeAtCatalog.TRIANGLE_WORDS
        val entries = heads + catalog.hashSize
        val found = ArrayList<Int>()
        var link = catalog.words[heads + (NeeAtCatalog.hash(x, y, z) and (catalog.hashSize - 1))]
        while (link != 0) {
            found += catalog.words[entries + (link - 1) * 2] - 1
            link = catalog.words[entries + (link - 1) * 2 + 1]
        }
        return found
    }

    @Test
    fun everyTriangleRemainsReachableWhenHashBucketsCollide() {
        val source = triangle()
        val catalog = NeeAtCatalog.build { consume ->
            for (x in -40..<40) consume(x, 0, 0, source)
        }
        for (x in -40..<40) assertTrue(x + 40 in lights(catalog, x * 16, 0, 0), "section $x")
        assertTrue(catalog.power.isFinite() && catalog.power > 0f)
    }

    @Test
    fun rebuildRemapsSurvivingLightsAndDropsRemovedOnes() {
        val source = triangle()
        val before = NeeAtCatalog.build { consume -> for (x in 0..<3) consume(x, 0, 0, source) }
        // Reordered sections and one removed: indices move, identity follows the triangle.
        val after = NeeAtCatalog.build { consume -> consume(2, 0, 0, source); consume(0, 0, 0, source) }
        val remap = NeeAtCatalog.remap(before, after)
        val d = NeeAtCatalog.DISTANT_LIGHTS
        assertEquals(listOf(d + 1, NeeAtCatalog.NO_LIGHT, d), remap.toList())
    }
}
