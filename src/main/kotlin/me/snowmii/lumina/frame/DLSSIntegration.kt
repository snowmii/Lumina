package me.snowmii.lumina.frame

import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.renderpearl.api.buffers.GpuBufferSlice
import me.snowmii.dlss.api.FgColorEncoder
import me.snowmii.dlss.api.FrameGeneration
import me.snowmii.dlss.api.GpuProfiling
import me.snowmii.dlss.api.RayReconstruction
import org.lwjgl.vulkan.VK10
import me.snowmii.dlss.client.ClientRuntime
import me.snowmii.lumina.Lumina
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.display.HdrDisplay
import me.snowmii.lumina.display.DisplayOutputPass
import me.snowmii.lumina.engine.gi.HardwarePathTracer
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.setting.PanelRow
import me.snowmii.lumina.setting.cycleRow
import me.snowmii.lumina.setting.sectionRow
import me.snowmii.lumina.setting.toggleRow
import me.snowmii.lumina.vk.ImageBinding
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher

internal object DLSSIntegration {
    fun install() {
        updateReferenceMode()
        GpuProfiling.begin = { buffer, label ->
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
        RayReconstruction.guides = { HardwarePathTracer.lastDirectGuides.takeIf { Lumina.skipsWorldRaster() } }
        HdrDisplay.addStateListener(::syncFrameGeneration)
        syncFrameGeneration(HdrDisplay.active)
    }

    private var lastSyncedHdr: Boolean? = null
    private var lastSyncedSdrWorldLinear: Boolean? = null

    fun syncFrameGeneration(hdrActive: Boolean = HdrDisplay.active) {
        val useSdrWorldLinear = !hdrActive && LuminaConfig.enabled && RayReconstruction.enabled
        if (lastSyncedHdr == hdrActive && lastSyncedSdrWorldLinear == useSdrWorldLinear) return
        lastSyncedHdr = hdrActive
        lastSyncedSdrWorldLinear = useSdrWorldLinear
        if (hdrActive) {
            FrameGeneration.hudlessFormat = HdrDisplay.HDR_SWAPCHAIN_FORMAT
            FrameGeneration.hudlessEncoder = FgColorEncoder { cmd, src, dst, w, h ->
                val worldLinearView = Lumina.luminaRenderer.worldLinearView()
                if (worldLinearView != 0L) {
                    displayOutput().encode(cmd, DisplayOutputPass.Mode.FG_HUDLESS_HDR, dst.view(), w, h, worldLinearView = worldLinearView)
                } else {
                    displayOutput().encode(cmd, DisplayOutputPass.Mode.UI_ONLY_HDR, dst.view(), w, h, uiView = src.view())
                }
            }
            FrameGeneration.uiEncoder = FgColorEncoder { cmd, src, dst, w, h ->
                displayOutput().encode(cmd, DisplayOutputPass.Mode.FG_UI_HDR, dst.view(), w, h, uiView = src.view())
            }
        } else {
            FrameGeneration.hudlessFormat = VK10.VK_FORMAT_R8G8B8A8_UNORM
            FrameGeneration.hudlessEncoder = if (useSdrWorldLinear) {
                FgColorEncoder { cmd, src, dst, w, h ->
                    val worldLinearView = Lumina.luminaRenderer.worldLinearView()
                    if (worldLinearView != 0L) {
                        displayOutput().encode(cmd, DisplayOutputPass.Mode.FG_HUDLESS_SDR, dst.view(), w, h, worldLinearView = worldLinearView)
                    } else {
                        displayOutput().copySrgbFlipped(cmd, src.image(), dst.image(), w, h)
                    }
                }
            } else null
            FrameGeneration.uiEncoder = null
        }
    }

    private fun displayOutput() = checkNotNull(Lumina.luminaRenderer.displayOutput) { "Display output pass is not created" }

    fun upscalingOutputWidth(): Int? {
        val runtime = ClientRuntime.active()
        if (runtime.activeControls()?.enabled != true) return null
        val phase = runtime.activeWorldPhase() ?: return null
        return phase.destinationTarget?.width?.takeIf { phase.activeMotion != null }
    }

    fun updateExposure(exposure: Float) {
        RayReconstruction.exposure = exposure
    }

    fun panelRows(): List<PanelRow> {
        val controls = ClientRuntime.active().activeControls() ?: return emptyList()
        val upscaling = controls::enabled
        val reconstructing = { controls.enabled && controls.rayReconstructionEnabled && LuminaConfig.enabled }
        val generating = { controls.enabled && controls.frameGenerationEnabled }
        fun PanelRow.shownWhen(condition: () -> Boolean) = also { visible = condition }
        return listOf(
            sectionRow("options.lumina.section.dlss"),
            toggleRow("options.lumina.dlss.enabled", controls::enabled, controls::setEnabled),
            toggleRow(
                "options.lumina.dlss.ray_reconstruction",
                controls::rayReconstructionEnabled,
                controls::setRayReconstructionEnabled,
            )
                .shownWhen(upscaling),
            cycleRow("options.lumina.dlss.mode", { controls.qualityMode.displayName }) { controls.cycleQualityMode(it) }
                .shownWhen(upscaling),
            cycleRow("options.lumina.dlss.preset", { controls.renderPreset.displayName }) { controls.cyclePreset(it) }
                .shownWhen { upscaling() && !reconstructing() },
            cycleRow("options.lumina.dlss.rr_preset", { controls.rrModelPreset.displayName }) { controls.cycleRrPreset(it) }
                .shownWhen(reconstructing),
            toggleRow(
                "options.lumina.dlss.frame_generation",
                controls::frameGenerationEnabled,
                controls::setFrameGenerationEnabled,
            )
                .shownWhen(upscaling),
            cycleRow(
                "options.lumina.dlss.fg_multiplier",
                { "${controls.frameGenerationMultiplier}×" },
            ) { controls.cycleFgMultiplier(it) }
                .shownWhen(generating),
            cycleRow("options.lumina.dlss.reflex", { controls.effectiveReflexMode.displayName }) { controls.cycleReflexMode(it) },
        )
    }

    fun updateReferenceMode() {
        RayReconstruction.referenceMode = LuminaConfig.enabled && LuminaConfig.referenceMode
    }

    fun specularReprojection() = if (RayReconstruction.enabled && !LuminaConfig.referenceMode) {
        ClientRuntime.active().activeWorldPhase()?.activeMotion?.reprojection
    } else null

    fun rayReconstructionActive(): Boolean =
        ClientRuntime.active().activeControls()?.enabled == true && specularReprojection() != null

    fun requestHistoryReset() = RayReconstruction.requestHistoryReset()

    @JvmStatic
    fun worldOverlayProjection(): GpuBufferSlice? = ClientRuntime.active().activeWorldPhase()?.unjitteredProjection

    @JvmStatic
    fun renderNativeSeeThrough(target: RenderTarget, frame: FeatureRenderDispatcher.PreparedFrame): Boolean =
        ClientRuntime.renderLoop().uiPhase()?.renderSeeThrough(target, null, frame::executeSeeThrough) == true
}

internal fun ImageBinding.toDlss() = me.snowmii.dlss.api.ImageBinding(view, image, format)
