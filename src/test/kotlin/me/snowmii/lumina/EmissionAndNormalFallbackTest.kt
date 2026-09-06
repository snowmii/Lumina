package me.snowmii.lumina

import org.joml.Vector3f
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EmissionAndNormalFallbackTest {

    private data class EmissionCase(
        val name: String,
        val packedLight: Int,
        val emission: Int,
        val expectedSky: Int,
        val expectedBlock: Int,
        val expectedEmission: Int,
    )

    @Test
    fun emissionPackingCases() {
        val cases = listOf(
            EmissionCase("neighbor sky14 block6 emission0", (14 shl 20) or (6 shl 4), 0, 14, 6, 0),
            EmissionCase("lantern sky0 block15 emission15", (0 shl 20) or (15 shl 4), 15, 0, 15, 15),
            EmissionCase("emissive quad override sky12 block3", (12 shl 20) or (3 shl 4), maxOf(0, 15), 12, 3, 15),
            EmissionCase("stale nibble cleared to 0", (10 shl 20) or (5 shl 4) or 0xB, 0, 10, 5, 0),
            EmissionCase("stale nibble replaced by 15", (10 shl 20) or (5 shl 4) or 0xB, 15, 10, 5, 15),
            EmissionCase("out-of-range negative clamped to 0", (8 shl 20) or (4 shl 4), -5, 8, 4, 0),
            EmissionCase("out-of-range above 15 clamped to 15", (8 shl 20) or (4 shl 4), 25, 8, 4, 15),
        )
        for (c in cases) {
            val result = LuminaRenderState.packEmission(c.packedLight, c.emission)
            assertEquals(c.expectedSky, (result ushr 20) and 0xF, "${c.name}: sky bits")
            assertEquals(c.expectedBlock, (result ushr 4) and 0xF, "${c.name}: block bits")
            assertEquals(c.expectedEmission, result and 0xF, "${c.name}: emission nibble")
        }
    }

    @Test
    fun backFacingNormalFallbackSourceGuardAndNumeric() {
        val shaderFile = File("src/main/resources/assets/lumina/shaders/include/bsdf.glsl")
        val content = shaderFile.readText()
        val guardRegex = Regex("""if\s*\((.*?dot\(hit\.shadingNormal,\s*n\)\s*<=\s*0\.0\s*\|\|\s*dot\(hit\.shadingNormal,\s*outgoingDirection\)\s*<=\s*0\.0.*?)\)\s*hit\.shadingNormal\s*=\s*n;""")
        assertTrue(guardRegex.containsMatchIn(content), "GLSL bsdf.glsl must declare geometric fallback for back-facing mapped normals")

        val rasterContent = File("src/main/resources/assets/lumina/shaders/include/terrain_surface.glsl").readText()
        val rasterGuardRegex = Regex("""if\s*\(dot\(normal,\s*geometricNormal\)\s*<=\s*0\.0\s*\|\|\s*dot\(normal,\s*V\)\s*<=\s*0\.0\)\s*\{\s*normal\s*=\s*geometricNormal;\s*}""")
        assertTrue(rasterGuardRegex.containsMatchIn(rasterContent), "Raster normals must fall back to geometry, not flip")

        fun applyGuard(n: Vector3f, mapped: Vector3f, outgoing: Vector3f): Vector3f {
            val s = Vector3f(mapped)
            return if (s.dot(n) <= 0f || s.dot(outgoing) <= 0f) Vector3f(n) else s
        }

        val n = Vector3f(0f, 1f, 0f)
        val view = Vector3f(0.5f, 0.866f, 0f).normalize()

        // 1. Valid normal front-facing geometry and view: preserved unchanged
        val valid = Vector3f(0.2f, 0.98f, 0f).normalize()
        val resValid = applyGuard(n, valid, view)
        assertEquals(valid.x, resValid.x, 1e-6f)
        assertEquals(valid.y, resValid.y, 1e-6f)

        // 2. Back-facing to geometry: falls back to n
        val backGeom = Vector3f(0.1f, -0.99f, 0f).normalize()
        assertEquals(n, applyGuard(n, backGeom, view))

        // 3. Grazing view where mapped normal is back-facing to outgoing direction (nDotV <= 0 while nDotGeo > 0)
        val grazingView = Vector3f(0.999f, 0.045f, 0f).normalize()
        val tiltedMapped = Vector3f(-0.3f, 0.954f, 0f).normalize()
        assertTrue(tiltedMapped.dot(n) > 0f)
        assertTrue(tiltedMapped.dot(grazingView) <= 0f)
        assertEquals(n, applyGuard(n, tiltedMapped, grazingView))

        // 4. Boundary at 0.0: falls back to n
        assertEquals(n, applyGuard(n, Vector3f(1f, 0f, 0f), view))
    }
}
