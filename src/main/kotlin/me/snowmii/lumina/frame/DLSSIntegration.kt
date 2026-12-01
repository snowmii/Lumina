package me.snowmii.lumina.frame

import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.renderpearl.api.buffers.GpuBufferSlice
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.dlss.api.BeforeDlssEvaluation
import me.snowmii.dlss.api.RayReconstruction
import me.snowmii.dlss.api.RayReconstructionGuides
import me.snowmii.dlss.client.ClientRuntime
import me.snowmii.lumina.Lumina
import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.PanelRow
import me.snowmii.lumina.cycleRow
import me.snowmii.lumina.sectionRow
import me.snowmii.lumina.toggleRow
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.vk.ImageBinding
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher

internal object DLSSIntegration {
    fun install() {
        updateReferenceMode()
        me.snowmii.dlss.api.GpuProfiling.begin = { buffer, label ->
            if (label == "g-dlss-total") {
                val cpu = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.DLSS)
                val gpu = LuminaFrameProfiler.gpu(buffer, label)
                AutoCloseable {
                    cpu.use { gpu.close() }
                }
            } else {
                LuminaFrameProfiler.gpu(buffer, label)
            }
        }
        BeforeDlssEvaluation.EVENT.register {
            LuminaFrameProfiler.endWorld()
            Lumina.renderWorldIfNeeded()
        }
        RayReconstruction.guides = { Lumina.guides?.let(::guidesOf) }
    }

    fun isRayReconstructionActive(): Boolean {
        if (LuminaConfig.referenceMode) return false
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

    fun shouldCopyOutputToEngine(frame: me.snowmii.lumina.engine.gi.PathTraceFrame): Boolean {
        if (frame.specularReprojection == null) return true
        return !isRayReconstructionActive()
    }

    fun updateExposure(exposure: Float) {
        RayReconstruction.exposure = exposure
    }

    fun panelRows(): List<PanelRow> {
        val controls = ClientRuntime.active().activeControls() ?: return emptyList()
        return listOf(
            sectionRow("options.lumina.section.dlss"),
            toggleRow("options.lumina.dlss.enabled", controls::enabled, controls::setEnabled),
            cycleRow("options.lumina.dlss.mode", { controls.qualityMode.displayName }) { controls.cycleQualityMode() },
            cycleRow("options.lumina.dlss.preset", { controls.renderPreset.displayName }) { controls.cyclePreset() },
            toggleRow("options.lumina.dlss.ray_reconstruction", controls::rayReconstructionEnabled, controls::setRayReconstructionEnabled),
            cycleRow("options.lumina.dlss.rr_preset", { controls.rrModelPreset.displayName }) { controls.cycleRrPreset() },
            toggleRow("options.lumina.dlss.frame_generation", controls::frameGenerationEnabled, controls::setFrameGenerationEnabled),
            cycleRow("options.lumina.dlss.fg_multiplier", { "${controls.frameGenerationMultiplier}×" }) { controls.cycleFgMultiplier() },
            cycleRow("options.lumina.dlss.reflex", { controls.effectiveReflexMode.displayName }) { controls.cycleReflexMode() },
        )
    }

    fun updateTonemapOperator(op: Int) {
        RayReconstruction.tonemapOperator = op
    }

    fun updateReferenceMode() {
        RayReconstruction.referenceMode = LuminaConfig.enabled && LuminaConfig.referenceMode
    }

    fun specularReprojection() = if (RayReconstruction.enabled && !LuminaConfig.referenceMode) {
        ClientRuntime.active().activeWorldPhase()?.activeMotion?.reprojection
    } else null

    fun rrHistoryReset(): Boolean =
        ClientRuntime.active().activeWorldPhase()?.activeMotion?.reset != false

    @JvmStatic
    fun worldOverlayProjection(): GpuBufferSlice? = ClientRuntime.active().activeWorldPhase()?.unjitteredProjection

    @JvmStatic
    fun renderNativeSeeThrough(target: RenderTarget, frame: FeatureRenderDispatcher.PreparedFrame): Boolean =
        ClientRuntime.renderLoop().uiPhase()?.renderSeeThrough(target, null, frame::executeSeeThrough) == true

    private fun guidesOf(frame: GuideFrame): RayReconstructionGuides? =
        frame.directGuides as? RayReconstructionGuides
}

internal fun ImageBinding.toDlss() = me.snowmii.dlss.api.ImageBinding(view, image, format)

data class GuideFrame(
    val width: Int,
    val height: Int,
    val noisyColor: GpuTextureView,
    val resetHistory: Boolean = false,
    val directGuides: Any? = null,
)
