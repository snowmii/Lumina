package me.snowmii.lumina

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import java.nio.file.Files
import java.nio.file.Path

class Slice8CutoverTest {
    private fun source(path: String) = Files.readString(Path.of(path))

    @Test
    fun rendererUsesOnlyGiverTakerFinalTrace() {
        val renderer = source("src/main/kotlin/me/snowmii/lumina/LuminaRenderer.kt")
        assertFalse(renderer.contains("HardwareRayTracer"))
        assertFalse(renderer.contains("private val rayScene"))
        assertFalse(renderer.contains("rayScene.upload"))
        assertFalse(renderer.contains("rayScene.capture"))
        assertFalse(renderer.contains("traceSunVisibility"))
        assertFalse(renderer.contains("traceEmissive"))
        assertFalse(renderer.contains("traceAmbient"))
        assertContains(renderer, "HardwareRayAcceleration.prepare")
        assertContains(renderer, "HardwareGiverTakerGi.render")
        assertContains(renderer, "giverEnabled = LuminaConfig.giverEnabled")
        assertContains(renderer, "blockLightIntensity = LuminaConfig.blockLightIntensityMultiplier.toFloat()")
        assertContains(renderer, "accelMaxDistance = LuminaConfig.accelBlockRadius.toFloat()")
    }

    @Test
    fun configMigratesLegacyAmbientDepthAndWritesCutoverControls() {
        val config = source("src/main/kotlin/me/snowmii/lumina/LuminaConfig.kt")
        assertContains(config, "takerMaxBounces = 2")
        assertContains(config, "giverMaxBounces = 4")
        assertContains(config, "giverEnabled = true")
        assertContains(config, "json.get(\"giverEnabled\")")
        assertContains(config, "addProperty(\"giverEnabled\", giverEnabled)")
        assertContains(config, "json.get(\"ambientMaxBounces\")")
        assertContains(config, "takerMaxBounces = it.coerceIn(1, 8)")
        assertContains(config, "giverMaxBounces = it.coerceIn(1, 8)")
        assertFalse(config.contains("giverRaysPerEntry"))
        assertFalse(config.contains("giverMaxAge"))
    }

    @Test
    fun primaryGiverCanBeDisabledWithoutDisablingTakerTrace() {
        val renderer = source("src/main/kotlin/me/snowmii/lumina/engine/HardwareGiverTakerGi.kt")
        assertContains(renderer, "if (frame.giverEnabled)")
        assertContains(renderer, "giver.dispatchGroups")
        assertContains(renderer, "taker.dispatch(commandBuffer, frame.width, frame.height)")
    }

    @Test
    fun transportShadersConsumeFrameLightingAndDistanceSettings() {
        val giver = source("src/main/resources/assets/lumina/shaders/giver_gi_hw.comp")
        val taker = source("src/main/resources/assets/lumina/shaders/taker_gi_hw.comp")
        listOf(giver, taker).forEach {
            assertContains(it, "float blockLightIntensity = max(cameraOffset.w, 0.0);")
            assertContains(it, "float maxDistance = max(traceParams.x, 0.001);")
            assertFalse(it.contains("256.0"))
        }
        assertContains(giver, "sourceTrianglePoint")
    }

    @Test
    fun visibleSourcesUseMrtEmissionAndScaledMirrorRadiance() {
        val giver = source("src/main/resources/assets/lumina/shaders/giver_gi_hw.comp")
        val taker = source("src/main/resources/assets/lumina/shaders/taker_gi_hw.comp")
        val query = source("src/main/resources/assets/lumina/shaders/include/rt_query.glsl")
        assertFalse(taker.contains("luminaPrimarySurfaceFromBlasEx"))
        assertFalse(taker.contains("luminaSurfaceDirectBrightness("))
        assertContains(taker, "primaryMaterialTexel.rgb * specularTexel.a * blockLightIntensity;")
        assertContains(query, "eventSurface.emissionRadiance * blockLightIntensity")
        assertContains(taker, "terminal = path.emissiveRadiance")
        assertContains(giver, "vec3 throughput = source.radiance.xyz")
        assertContains(giver, "luminaEvaluateBsdf(material, receiverNormal, outgoing, incoming)")
        assertContains(giver, "max(dot(receiverNormal, incoming), 0.0)")
    }

    @Test
    fun sunVisibilityUsesAcceptedSortedDirectedPathWalker() {
        val query = source("src/main/resources/assets/lumina/shaders/include/rt_query.glsl")

        assertContains(query, "void luminaRayQueryDirectedPathSun(")
        assertContains(query, "luminaRayQueryDirectedPathSun(worldOrigin, direction, maxDistance, throughput)")
    }

    @Test
    fun giverLaunchesOnlyFromPrimaryTriangleSources() {
        val giver = source("src/main/resources/assets/lumina/shaders/giver_gi_hw.comp")
        assertContains(giver, "LuminaPrimarySource source")
        assertContains(giver, "luminaSampleCosineHemisphere")
        assertFalse(giver.contains("LuminaSecondaryGiverPoint"))
        assertFalse(giver.contains("luminaAppendSecondaryGiver"))
    }

    @Test
    fun directSunNeverSuppressesTaker() {
        val shared = source("src/main/resources/assets/lumina/shaders/include/giver_taker_gi.glsl")
        val sun = source("src/main/resources/assets/lumina/shaders/sun_visibility_gi_hw.comp")
        val taker = source("src/main/resources/assets/lumina/shaders/taker_gi_hw.comp")
        assertFalse(shared.contains("LUMINA_DIRECT_SUN_BIT"))
        assertFalse(shared.contains("luminaMarkDirectSun"))
        assertFalse(taker.contains("luminaHasDirectSun"))
        assertContains(sun, "luminaAccumulate(pixelIndex, directSun);")
        assertContains(taker, "LuminaBsdfSample primarySample")
    }

    @Test
    fun softwarePathIsDisabledAtCutover() {
        val lumina = source("src/main/kotlin/me/snowmii/lumina/Lumina.kt")
        assertContains(lumina, "fun wantsHardwareRays(): Boolean = LuminaConfig.enabled")
        assertContains(lumina, "fun wantsSoftwareRays(): Boolean = false")
    }
}
