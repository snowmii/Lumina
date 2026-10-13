package me.snowmii.lumina

import me.snowmii.dlss.api.BeforeDlssEvaluation
import me.snowmii.dlss.api.RayReconstruction
import me.snowmii.dlss.api.RayReconstructionGuides
import me.snowmii.dlss.client.ClientRuntime

/** Loaded only when Fabric reports mc-dlss present. */
internal object DLSSIntegration {
    fun install() {
        me.snowmii.dlss.api.GpuProfiling.begin = { buffer, label ->
            val cpu = if (label == "g-dlss-total") LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.DLSS) else null
            val gpu = LuminaFrameProfiler.gpu(buffer, label)
            AutoCloseable {
                try { gpu.close() } finally { cpu?.close() }
            }
        }
        BeforeDlssEvaluation.EVENT.register {
            LuminaFrameProfiler.endWorld()
            Lumina.renderWorldIfNeeded()
        }
        // Bind at consumption time so vk-lib reports each image's final frame layout.
        RayReconstruction.guides = { Lumina.guides?.let(::guidesOf) }
    }

    fun isRayReconstructionActive(): Boolean {
        if (!RayReconstruction.enabled) return false
        val runtime = ClientRuntime.active()
        val controls = runtime.activeControls()
        return controls != null && controls.enabled && runtime.activeWorldPhase() != null
    }

    fun isUpscalingActive(): Boolean {
        val runtime = ClientRuntime.active()
        return runtime.activeControls()?.enabled == true && runtime.activeWorldPhase()?.activeMotion != null
    }

    fun shouldCompositePreview(frame: GuideFrame): Boolean {
        if (guidesOf(frame) == null) return true
        return !isRayReconstructionActive()
    }

    fun shouldCopyOutputToEngine(frame: me.snowmii.lumina.engine.gi.GiverTakerFrame): Boolean {
        if (frame.specularReprojection == null) return true
        return !isRayReconstructionActive()
    }

    fun gpuTimingLine(): String? = ClientRuntime.active().activeControls()?.gpuTimingLine()

    fun updateExposure(exposure: Float) {
        RayReconstruction.exposure = exposure
    }

    fun specularReprojection() = if (RayReconstruction.enabled) {
        // Guides use jittered clip coordinates; reprojection cancels jitter in the NDC delta.
        ClientRuntime.active().activeWorldPhase()?.activeMotion?.reprojection
    } else null

    fun rrHistoryReset(): Boolean =
        ClientRuntime.active().activeWorldPhase()?.activeMotion?.reset != false

    private fun guidesOf(frame: GuideFrame): RayReconstructionGuides? =
        frame.directGuides as? RayReconstructionGuides
}
