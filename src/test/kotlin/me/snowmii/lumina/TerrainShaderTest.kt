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
        assertContains(shader, "layout(location = 6) out vec4 luminaPrimaryOptical;")

        val blockShader = requireNotNull(javaClass.getResourceAsStream(
            "/assets/minecraft/shaders/core/block.fsh"
        )).bufferedReader().use { it.readText() }
        assertContains(blockShader, "#include <lumina:terrain_surface.glsl>")
        assertContains(blockShader, "luminaWriteTerrainSurface(texel, luminaTint * ColorModulator, material, luminaViewPosition, texCoord0);")

        val gameRendererMixin = java.nio.file.Files.readString(java.nio.file.Path.of(
            "src/main/java/me/snowmii/lumina/mixin/GameRendererMixin.java"
        ))
        assertContains(gameRendererMixin, "useImprovedTransparency")
        assertContains(gameRendererMixin, "setReturnValue(false)")

        val material = requireNotNull(javaClass.getResourceAsStream(
            "/assets/lumina/shaders/include/material.glsl"
        )).bufferedReader().use { it.readText() }
        val surface = requireNotNull(javaClass.getResourceAsStream(
            "/assets/lumina/shaders/include/terrain_surface.glsl"
        )).bufferedReader().use { it.readText() }
        val bsdf = requireNotNull(javaClass.getResourceAsStream(
            "/assets/lumina/shaders/include/bsdf.glsl"
        )).bufferedReader().use { it.readText() }
        assertContains(material, "material.transmissionWeight = properties.b;")
        assertContains(material, "material.ior = mix(LUMINA_CANONICAL_IOR_MIN, LUMINA_CANONICAL_IOR_MAX, properties.a);")
        assertContains(surface, "clamp(texel.a * tint.a, 0.0, 1.0)")
        assertContains(bsdf, "luminaTranslucentTransmittance")
        assertContains(surface, "luminaDiffuseAlbedo = vec4(0.0, 0.0, 0.0, 1.0);")
        assertContains(surface, "dielectricF0 *= dielectricF0;")
        kotlin.test.assertFalse(surface.contains("normalAvailable"))
        kotlin.test.assertFalse(bsdf.contains("normalAvailable"))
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
