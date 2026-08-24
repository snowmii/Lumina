package me.snowmii.lumina

import me.snowmii.dlss.api.BeforeDlssEvaluation
import me.snowmii.dlss.api.RayReconstruction
import me.snowmii.dlss.api.rayReconstructionGuidesOf
import me.snowmii.dlss.client.ClientRuntime

/** Loaded only when Fabric reports mc-dlss present. */
internal object McDlssIntegration {
    fun install() {
        BeforeDlssEvaluation.EVENT.register { Lumina.renderWorldIfNeeded() }
        RayReconstruction.guides = {
            if (Lumina.temporalAccumulation) null
            else Lumina.guides?.let(::guidesOf)
        }
    }

    fun disableForAccumulation() {
        val controls = ClientRuntime.active().activeControls()
        if (controls != null) {
            if (controls.rayReconstructionEnabled) controls.setRayReconstructionEnabled(false)
            if (controls.enabled) controls.setEnabled(false)
        } else {
            RayReconstruction.enabled = false
        }
    }

    fun shouldCompositePreview(frame: LuminaGuideFrame): Boolean {
        if (Lumina.temporalAccumulation || !RayReconstruction.enabled) return true
        val runtime = ClientRuntime.active()
        val controls = runtime.activeControls()
        if (controls == null || !controls.enabled) return true
        guidesOf(frame) // Validate guide construction before mc-dlss consumes the provider.
        return runtime.activeWorldPhase() == null
    }

    private fun guidesOf(frame: LuminaGuideFrame) = rayReconstructionGuidesOf(
        frame.noisyColor,
        frame.diffuseAlbedo,
        frame.specularAlbedo,
        frame.normalRoughness,
        frame.specularHitDistance,
    )
}
