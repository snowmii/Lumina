package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.engine.TracerTextureArray
import me.snowmii.lumina.engine.accel.SectionAccelArrays
import me.snowmii.lumina.engine.geometry.TriangleRecord
import kotlin.test.Test
import kotlin.test.assertEquals

class LightCatalogTest {
    private fun glowingTriangle(): IntArray {
        val attrs = IntArray(TriangleRecord.UINTS)
        TriangleRecord.write(attrs, 0, TriangleRecord.LAYER_SOLID,
            0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 1f, emissionLevel = 1f)
        return sectionEmissiveQuads(SectionAccelArrays(
            floatArrayOf(0f, 0f, 0.5f, 1f, 0f, 0.5f, 0f, 1f, 0.5f), attrs, 1, 0))
    }

    private fun groupsAt(catalog: LightCatalog, x: Int, y: Int, z: Int): List<Int> {
        val entries = catalog.hashMask + 1
        val found = ArrayList<Int>()
        var link = catalog.hash[LightCatalog.hash(x, y, z) and catalog.hashMask]
        while (link != 0) {
            val entry = entries + (link - 1) * 2
            found += catalog.hash[entry]
            link = catalog.hash[entry + 1]
        }
        return found
    }

    @Test
    fun hashLeadsFromAGlowingBlockToItsOwnGroup() {
        val catalog = LightCatalog.build(
            listOf(LightCatalog.Source(-62_501, -4, 62_501, glowingTriangle())),
            { TracerTextureArray.packSize(16, 16) }, null, LightCatalog.MAX_LIGHTS,
        )
        assertEquals(1, catalog.lightCount)
        val (x, y, z) = catalog.lights.take(3)
        val groups = groupsAt(catalog, x, y, z)
        assertEquals(listOf(0), groups)
        assertEquals(0, catalog.groups[groups[0] * LightCatalog.GROUP_WORDS])
    }
}
