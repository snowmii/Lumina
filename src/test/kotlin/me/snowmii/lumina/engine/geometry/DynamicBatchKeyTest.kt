package me.snowmii.lumina.engine.geometry

import me.snowmii.lumina.engine.material.DynamicRayMaterial
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class DynamicBatchKeyTest {
    @Test
    fun rendererKeysNeverHashOrCompareQuadContents() {
        val source = object {
            override fun hashCode(): Int = error("structural source hash")
            override fun equals(other: Any?): Boolean = error("structural source equality")
        }
        val material = DynamicRayMaterial(null)
        val first = DynamicGeometryCapture.BatchKey(0, 0, 0, material, source, 0)
        val equal = DynamicGeometryCapture.BatchKey(0, 0, 0, material, source, 0)
        val otherMaterial = DynamicRayMaterial(null, u0 = 0.5f)
        val entries = hashMapOf(first to 42)
        assertEquals(42, entries[equal])
        assertNotEquals(first, DynamicGeometryCapture.BatchKey(
            0, 0, 0, otherMaterial, source, 0,
        ))
        assertNotEquals(first, DynamicGeometryCapture.BatchKey(0, 0, 0, material, source, 1))
        assertNotEquals(first, DynamicGeometryCapture.BatchKey(0, 0, 0, material, Any(), 0))
        assertNotEquals(first, DynamicGeometryCapture.BatchKey(1, 0, 0, material, source, 0))
    }

    @Test
    fun nonRigidCapturesShareSingleBatchKeyPerMaterialAnchoredToCameraSection() {
        val material = DynamicRayMaterial(null)
        val camSecX = 3
        val camSecY = 4
        val camSecZ = 5
        val key1 = DynamicGeometryCapture.BatchKey(camSecX, camSecY, camSecZ, material)
        val key2 = DynamicGeometryCapture.BatchKey(camSecX, camSecY, camSecZ, material)
        assertEquals(key1, key2)
        assertEquals(key1.hashCode(), key2.hashCode())
    }
}
