package me.snowmii.lumina

import me.snowmii.lumina.engine.gi.HardwareGiverTakerGiLayout
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Validates mathematical roundtrip preservation of SDR scene radiance through Lumina's
 * inverse-ACES fallback and mc-dlss's forward ACES tonemapper with FP16 intermediate quantization.
 * Note: this test validates the transfer functions; it does not execute DLSS-RR and cannot
 * guarantee exact pixel values after neural denoising.
 */
class SceneRadianceRoundtripTest {

    companion object {
        const val ACES_A = 2.51f
        const val ACES_B = 0.03f
        const val ACES_C = 2.43f
        const val ACES_D = 0.59f
        const val ACES_E = 0.14f
        const val TOLERANCE = 1.5e-3f

        fun srgbToLinear(srgb: Float): Float {
            val clamped = srgb.coerceIn(0f, 1f)
            return if (clamped <= 0.04045f) {
                clamped / 12.92f
            } else {
                ((clamped + 0.055f) / 1.055f).pow(2.4f)
            }
        }

        fun inverseAces(y: Float): Float {
            if (y <= 0f) return 0f
            val clampedY = y.coerceIn(0f, 1f)
            val bMinusDy = ACES_B - ACES_D * clampedY
            val discr = bMinusDy * bMinusDy + 4f * (ACES_A - ACES_C * clampedY) * ACES_E * clampedY
            val denom = bMinusDy + sqrt(max(discr, 0f))
            return if (denom > 1e-7f) (2f * ACES_E * clampedY) / denom else 0f
        }

        fun toHalfFloat(value: Float): Float {
            val f16 = java.lang.Float.floatToFloat16(value)
            return java.lang.Float.float16ToFloat(f16)
        }

        fun forwardAces(color: Float): Float {
            val clamped = max(color, 0f)
            val num = clamped * (ACES_A * clamped + ACES_B)
            val denom = clamped * (ACES_C * clamped + ACES_D) + ACES_E
            return (num / denom).coerceIn(0f, 1f)
        }

        fun linearToSrgb(color: Float): Float {
            val clamped = max(color, 0f)
            return if (clamped <= 0.0031308f) {
                clamped * 12.92f
            } else {
                1.055f * clamped.pow(1f / 2.4f) - 0.055f
            }
        }

        fun roundtrip(srgb: Float, quantizeFp16: Boolean = true): Float {
            val linear = srgbToLinear(srgb)
            val hdrRadiance = inverseAces(linear)
            val intermediate = if (quantizeFp16) toHalfFloat(hdrRadiance) else hdrRadiance
            val tonemapped = forwardAces(intermediate)
            return linearToSrgb(tonemapped)
        }
    }

    @Test
    fun roundtripPreservesKeySdrLevelsWithFp16Quantization() {
        val testPoints = listOf(
            0.0f to "black",
            0.01f to "dark shadow",
            0.5f to "midtones",
            1.0f to "white highlight",
        )

        for ((input, label) in testPoints) {
            val output = roundtrip(input, quantizeFp16 = true)
            val error = abs(output - input)
            assertTrue(
                error <= TOLERANCE,
                "Level '$label' input $input roundtripped to $output (error $error exceeds tolerance $TOLERANCE)"
            )
        }
    }

    @Test
    fun roundtripDenseSweepWithinToleranceWithFp16() {
        val steps = 256
        var maxError = 0f
        for (i in 0..steps) {
            val srgb = i.toFloat() / steps.toFloat()
            val output = roundtrip(srgb, quantizeFp16 = true)
            val error = abs(output - srgb)
            if (error > maxError) {
                maxError = error
            }
            assertTrue(
                error <= TOLERANCE,
                "Sweep at $srgb produced $output (error $error exceeds tolerance $TOLERANCE)"
            )
        }
        assertTrue(maxError < 1.0e-3f, "Maximum error $maxError across 256 SDR levels with FP16 should be < 1e-3")
    }

    @Test
    fun inverseAcesFiniteAndNonNegative() {
        val samplePoints = floatArrayOf(
            -10.0f, -1.0f, -0.001f, 0.0f, 1e-6f, 0.001f, 0.01f,
            0.1f, 0.25f, 0.5f, 0.75f, 0.99f, 1.0f, 1.05f, 2.0f, 100.0f
        )
        for (y in samplePoints) {
            val x = inverseAces(y)
            assertTrue(x.isFinite(), "inverseAces($y) must be finite, got $x")
            assertTrue(x >= 0f, "inverseAces($y) must be non-negative, got $x")
            if (y <= 0f) {
                assertEquals(0f, x, 1e-7f, "inverseAces($y) must be 0 for non-positive input")
            }
        }

        // Verify monotonicity on [0, 1]
        var prev = 0f
        for (i in 0..100) {
            val y = i / 100f
            val x = inverseAces(y)
            assertTrue(x >= prev, "inverseAces must be monotonic: inverseAces($y)=$x < previous $prev")
            prev = x
        }
    }

    @Test
    fun shaderSourceContractsAndSiblingCoefficients() {
        assertEquals(17, HardwareGiverTakerGiLayout.SCENE_COLOR_BINDING)
        assertEquals(22, HardwareGiverTakerGiLayout.DESCRIPTOR_COUNT)

        // 1. Verify bsdf.glsl defines luminaSrgbToLinear
        val bsdfFile = File("src/main/resources/assets/lumina/shaders/include/bsdf.glsl")
        assertTrue(bsdfFile.exists(), "bsdf.glsl must exist")
        val bsdfContent = bsdfFile.readText()
        assertTrue(
            bsdfContent.contains("vec3 luminaSrgbToLinear(vec3 color)"),
            "bsdf.glsl must define canonical vec3 luminaSrgbToLinear"
        )

        // 2. Verify scene_radiance.glsl reuses luminaSrgbToLinear (no duplicate definition)
        val sceneRadFile = File("src/main/resources/assets/lumina/shaders/include/scene_radiance.glsl")
        assertTrue(sceneRadFile.exists(), "scene_radiance.glsl must exist")
        val sceneRadContent = sceneRadFile.readText()
        assertTrue(
            !sceneRadContent.contains("vec3 luminaSrgbToLinear(") && !sceneRadContent.contains("float luminaSrgbToLinear("),
            "scene_radiance.glsl must NOT duplicate luminaSrgbToLinear definition"
        )
        assertTrue(
            sceneRadContent.contains("luminaInverseAces(vec3 y)"),
            "scene_radiance.glsl must provide single vector luminaInverseAces"
        )
        assertTrue(
            !sceneRadContent.contains("float luminaInverseAces("),
            "scene_radiance.glsl must not declare unused scalar overloads"
        )
        assertTrue(
            sceneRadContent.contains("luminaSceneRadiance(vec3 srgb)"),
            "scene_radiance.glsl must declare luminaSceneRadiance"
        )

        // 3. Verify sibling repo native shader mc_dlss_tonemap.comp coefficients
        val nativeTonemapFile = File("../mc-dlss/streamline/native/mc_dlss_tonemap.comp")
        assertTrue(nativeTonemapFile.exists(), "mc_dlss_tonemap.comp must exist in sibling repo")
        val nativeTonemapContent = nativeTonemapFile.readText()
        val coefficients = listOf("2.51", "0.03", "2.43", "0.59", "0.14")
        for (coeff in coefficients) {
            assertTrue(
                nativeTonemapContent.contains(coeff),
                "mc_dlss_tonemap.comp must contain ACES coefficient $coeff"
            )
            assertTrue(
                sceneRadContent.contains(coeff),
                "scene_radiance.glsl must match ACES coefficient $coeff"
            )
        }

        // 4. Verify taker_gi_hw.comp includes bsdf before scene_radiance and uses binding 17
        val takerFile = File("src/main/resources/assets/lumina/shaders/taker_gi_hw.comp")
        val takerContent = takerFile.readText()
        val bsdfIndex = takerContent.indexOf("include/bsdf.glsl")
        val sceneRadIndex = takerContent.indexOf("include/scene_radiance.glsl")
        assertTrue(bsdfIndex >= 0 && sceneRadIndex > bsdfIndex, "taker_gi_hw.comp must include bsdf.glsl before scene_radiance.glsl")
        assertTrue(
            takerContent.contains("layout(set = 0, binding = 17) uniform sampler2D sceneColorTex;"),
            "taker_gi_hw.comp must declare binding 17 sceneColorTex"
        )
        assertTrue(
            takerContent.contains("luminaSceneRadiance"),
            "taker_gi_hw.comp must call luminaSceneRadiance on !hasPrimary"
        )
    }
}
