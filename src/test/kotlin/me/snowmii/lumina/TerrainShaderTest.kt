package me.snowmii.lumina

import kotlin.test.Test
import kotlin.test.assertContains

class TerrainShaderTest {
    @Test
    fun `terrain emits shared texture-backed material guides`() {
        val shader = requireNotNull(javaClass.getResourceAsStream(
            "/assets/minecraft/shaders/core/terrain.fsh"
        )).bufferedReader().use { it.readText() }

        assertContains(shader, "#include <lumina:terrain_surface.glsl>")
        assertContains(shader, "luminaWriteTerrainSurface(texel, luminaTint, material, luminaViewPosition, texCoord0);")
        assertContains(shader, "layout(location = 5) out vec4 luminaPrimaryMaterial;")

        val blockShader = requireNotNull(javaClass.getResourceAsStream(
            "/assets/minecraft/shaders/core/block.fsh"
        )).bufferedReader().use { it.readText() }
        assertContains(blockShader, "#include <lumina:terrain_surface.glsl>")
        assertContains(blockShader, "luminaWriteTerrainSurface(texel, luminaTint * ColorModulator, material, luminaViewPosition, texCoord0);")
    }

    @Test
    fun `preview composites final path radiance without albedo division`() {
        val preview = requireNotNull(javaClass.getResourceAsStream(
            "/assets/lumina/shaders/pt_preview.fsh"
        )).bufferedReader().use { it.readText() }

        assertContains(preview, "mix(scene, linearToSrgb(aces(radiance)), coverage)")
        kotlin.test.assertFalse(preview.contains("/ material"))
    }
}
