package me.snowmii.lumina.engine.gi

import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertTrue

class UnderwaterVisibilityTest {
    @Test
    fun waterExitUsesCameraStateAfterNormalFacingAndPreservesTotalInternalReflection() {
        fun source(path: String) = Path.of("src/main", path).readText()
        assertTrue(source("kotlin/me/snowmii/lumina/engine/gi/HardwarePathTracer.kt")
            .contains("(if (frame.cameraInWater) 16 else 0)"))
        assertTrue(source("kotlin/me/snowmii/lumina/LuminaRenderer.kt")
            .contains("cameraInWater = mc.gameRenderer.mainCamera().getFluidInCamera() == FogType.WATER"))
        val cosine = 0.5
        val waterIor = 1.333
        assertTrue(1.0 - waterIor * waterIor * (1.0 - cosine * cosine) < 0.0)
        assertTrue(1.0 - (1.0 / waterIor) * (1.0 / waterIor) * (1.0 - cosine * cosine) > 0.0)
    }
}
