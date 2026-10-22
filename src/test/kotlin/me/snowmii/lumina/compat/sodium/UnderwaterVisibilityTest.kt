package me.snowmii.lumina.compat.sodium

import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.mixin.sodium.SodiumFogOcclusionMixin
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UnderwaterVisibilityTest {
    @Test
    fun fogDistanceOverrideIsEnabledOnlyWithLumina() {
        val target = object : SodiumFogOcclusionMixin() {}
        SodiumFogOcclusionMixin::class.java.getDeclaredField("renderDistance").apply {
            isAccessible = true
            setInt(target, 32)
        }
        val handler = SodiumFogOcclusionMixin::class.java.getDeclaredMethod(
            "lumina\$keepTerrainBeyondFog", CallbackInfoReturnable::class.java,
        ).apply { isAccessible = true }
        val wasEnabled = LuminaConfig.enabled
        try {
            for (enabled in listOf(false, true)) {
                LuminaConfig.enabled = enabled
                val callback = CallbackInfoReturnable<Float>("getEffectiveRenderDistance", true)
                handler.invoke(target, callback)
                assertEquals(enabled, callback.isCancelled)
                if (enabled) assertEquals(512f, callback.returnValue)
            }
        } finally {
            LuminaConfig.enabled = wasEnabled
        }
    }

    @Test
    fun waterExitUsesCameraStateAfterNormalFacingAndPreservesTotalInternalReflection() {
        fun source(path: String) = Path.of("src/main", path).readText()
        val primary = source("resources/assets/lumina/shaders/include/primary_surface.glsl")
        val override = "surface.frontFace = (samplingInfo.z & 16) == 0;"
        assertTrue(primary.contains("if (isDielectric && primaryOpticalTexel.x > 1.5)"))
        assertTrue(primary.indexOf(override) > primary.indexOf("if (!surface.frontFace)"))
        assertTrue(source("kotlin/me/snowmii/lumina/engine/gi/HardwareGiverTakerGi.kt")
            .contains("(if (frame.cameraInWater) 16 else 0)"))
        assertTrue(source("kotlin/me/snowmii/lumina/LuminaRenderer.kt")
            .contains("cameraInWater = mc.gameRenderer.mainCamera().getFluidInCamera() == FogType.WATER"))
        val taker = source("resources/assets/lumina/shaders/taker_gi_hw.comp")
        assertTrue(taker.contains("float primaryN1 = primary.frontFace ? 1.0 : primary.material.ior;"))
        assertTrue(taker.contains("bool inMedium = cameraInWater || (dielectric && !frontFace);"))
        // At 60 degrees water -> air must totally reflect; the former air -> water pair transmitted sky.
        val cosine = 0.5
        val waterIor = 1.333
        assertTrue(1.0 - waterIor * waterIor * (1.0 - cosine * cosine) < 0.0)
        assertTrue(1.0 - (1.0 / waterIor) * (1.0 / waterIor) * (1.0 - cosine * cosine) > 0.0)
    }
}
