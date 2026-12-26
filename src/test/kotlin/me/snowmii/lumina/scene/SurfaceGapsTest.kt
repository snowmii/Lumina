package me.snowmii.lumina.scene

import me.snowmii.lumina.materials.MAX_RELIEF_DEPTH
import me.snowmii.lumina.scene.terrain.OpacityMicromapData
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SurfaceGapsTest {
    private fun constant(file: String, name: String): Float {
        val glsl = checkNotNull(javaClass.getResource("/assets/lumina/shaders/include/$file")).readText()
        return checkNotNull(Regex("\\b$name = ([0-9.]+)").find(glsl)).groupValues[1].toFloat()
    }

    @Test
    fun `shaders and meshes measure with the same numbers`() {
        assertEquals(RAY_ORIGIN_EPSILON, constant("core/math.glsl", "RAY_ORIGIN_EPSILON"))
        assertEquals(MAX_RELIEF_DEPTH, constant("scene/query.glsl", "MAX_RELIEF_DEPTH"))
        assertEquals(TerrainLayout.REPEAT_V_SCALE, constant("scene/geometry.glsl", "REPEAT_V_SCALE"))
        assertEquals(TerrainLayout.UNLIT_FLAG.toFloat(), constant("scene/geometry.glsl", "GEOM_UNLIT"))
    }

    @Test
    fun `the graphics card and the shader find the same pixels solid`() {
        val solid = constant("scene/geometry.glsl", "CUTOUT_ALPHA") * 255f
        assertTrue(solid <= OpacityMicromapData.ALPHA_CUTOFF && solid > OpacityMicromapData.ALPHA_CUTOFF - 1)
    }
}
