package me.snowmii.lumina

import me.snowmii.dlss.api.BeforeDlssEvaluation
import me.snowmii.dlss.api.RayReconstruction
import me.snowmii.dlss.api.rayReconstructionGuidesOf
import me.snowmii.dlss.client.ClientRuntime

/** Loaded only when Fabric reports mc-dlss present. */
internal object DLSSIntegration {
    fun install() {
        BeforeDlssEvaluation.EVENT.register {
            LuminaFrameProfiler.endWorld()
            Lumina.renderWorldIfNeeded()
        }
        // Bind at consumption time so vk-lib reports each image's final frame layout.
        RayReconstruction.guides = { Lumina.guides?.let(::guidesOf) }
    }

    fun shouldCompositePreview(frame: GuideFrame): Boolean {
        if (guidesOf(frame) == null || !RayReconstruction.enabled) return true
        val runtime = ClientRuntime.active()
        val controls = runtime.activeControls()
        return controls == null || !controls.enabled || runtime.activeWorldPhase() == null
    }

    private fun guidesOf(frame: GuideFrame) = rayReconstructionGuidesOf(
        frame.noisyColor,
        frame.diffuseAlbedo,
        frame.specularAlbedo,
        frame.normalRoughness,
        frame.specularHitDistance,
        frame.resetHistory,
    )
}
