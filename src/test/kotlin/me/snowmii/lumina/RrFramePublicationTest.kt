package me.snowmii.lumina

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

class RrFramePublicationTest {
    @Test
    fun copiedGuidesReturnToEngineLayoutAfterAllReadersFinish() {
        val file = File("src/main/kotlin/me/snowmii/lumina/engine/HardwareRayOutput.kt")
        val source = (if (file.exists()) file else File("src/main/kotlin/me/snowmii/lumina/engine/pipeline/HardwareRayOutput.kt")).readText()
        assertTrue(source.contains("postBarriers[1].newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)"))
        assertTrue(!source.contains("VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL"))
        assertTrue(source.contains("VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT"))
    }

    @Test
    fun failedDispatchCannotPublishOrCompositeStaleColor() {
        // GPU-free wiring guard: renderProfiled cannot be invoked without a live Minecraft renderer.
        val source = File("src/main/kotlin/me/snowmii/lumina/LuminaRenderer.kt").readText()
            .substringAfter("private fun renderProfiled() {")
            .substringBefore("fun markSectionUncompiled")
        assertTrue(source.trimStart().startsWith("Lumina.guides = null"))
        val failedDispatch = source.indexOf("if (!giUsed) return")
        assertTrue(failedDispatch > source.indexOf("val giUsed ="))
        assertTrue(failedDispatch < source.indexOf("val guideFrame = GuideFrame("))
        assertTrue(failedDispatch < source.indexOf("Lumina.guides = guideFrame"))
        assertTrue(failedDispatch < source.indexOf("compositeToMain(color, noisy, currentTargets)"))
    }
}
