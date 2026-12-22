package me.snowmii.lumina.session

import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.renderpearl.api.buffers.GpuBufferSlice
import me.snowmii.dlss.api.FgColorEncoder
import me.snowmii.dlss.api.FrameGeneration
import me.snowmii.dlss.api.GpuProfiling
import me.snowmii.dlss.api.RayReconstruction
import me.snowmii.dlss.api.RayReconstructionGuides
import me.snowmii.dlss.client.ClientRuntime
import me.snowmii.lumina.display.DisplayOutputPass
import me.snowmii.lumina.display.HdrDisplay
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.setting.PanelRow
import me.snowmii.lumina.vk.debug.FrameInstrumentation
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher
import net.minecraft.network.chat.Component
import org.lwjgl.vulkan.VK10

object DlssBridge {
    private var lastSyncedHdr: Boolean? = null
    private var lastSyncedSdrWorldLinear: Boolean? = null
    private var displaySource: () -> DisplayOutputPass? = { null }
    private var worldLinearViewSource: () -> Long = { VK10.VK_NULL_HANDLE }

    fun install(
        guidesSupplier: () -> RayReconstructionGuides?,
        display: () -> DisplayOutputPass?,
        worldLinearView: () -> Long,
    ) {
        displaySource = display
        worldLinearViewSource = worldLinearView
        updateReferenceMode()
        GpuProfiling.begin = { buffer, label ->
            if (label == "g-dlss-total") {
                val cpu = FrameInstrumentation.cpu("dlss")
                val gpu = FrameInstrumentation.gpu(buffer, label)
                AutoCloseable { cpu.use { gpu.close() } }
            } else {
                FrameInstrumentation.gpu(buffer, label)
            }
        }
        RayReconstruction.guides = java.util.function.Supplier(guidesSupplier)
        HdrDisplay.addStateListener(::syncFrameGeneration)
        syncFrameGeneration(HdrDisplay.active)
    }

    fun syncFrameGeneration(hdrActive: Boolean = HdrDisplay.active) {
        val useSdrWorldLinear = !hdrActive && LuminaConfig.enabled && RayReconstruction.enabled
        if (lastSyncedHdr == hdrActive && lastSyncedSdrWorldLinear == useSdrWorldLinear) return
        lastSyncedHdr = hdrActive
        lastSyncedSdrWorldLinear = useSdrWorldLinear
        when {
            hdrActive -> {
                FrameGeneration.swapchainFormat = HdrDisplay.HDR_SWAPCHAIN_FORMAT
                FrameGeneration.hudlessFormat = HdrDisplay.HDR_SWAPCHAIN_FORMAT
                FrameGeneration.hudlessEncoder = FgColorEncoder { cmd, src, dst, w, h ->
                    val world = worldLinearViewSource()
                    val traced = world != VK10.VK_NULL_HANDLE
                    displaySource()?.encode(
                        cmd,
                        if (traced) DisplayOutputPass.Mode.FG_HUDLESS_HDR else DisplayOutputPass.Mode.UI_ONLY_HDR,
                        dst.view,
                        w,
                        h,
                        worldLinearView = world,
                        uiView = if (traced) VK10.VK_NULL_HANDLE else src.view,
                        paperWhiteNits = HdrDisplay.effectivePaperWhiteNits(),
                    )
                }
                FrameGeneration.uiEncoder = FgColorEncoder { cmd, src, dst, w, h ->
                    displaySource()?.encode(
                        cmd,
                        DisplayOutputPass.Mode.FG_UI_HDR,
                        dst.view,
                        w,
                        h,
                        uiView = src.view,
                        paperWhiteNits = HdrDisplay.effectivePaperWhiteNits(),
                    )
                }
            }

            useSdrWorldLinear -> {
                FrameGeneration.swapchainFormat = VK10.VK_FORMAT_R8G8B8A8_UNORM
                FrameGeneration.hudlessFormat = VK10.VK_FORMAT_R8G8B8A8_UNORM
                FrameGeneration.hudlessEncoder = FgColorEncoder { cmd, src, dst, w, h ->
                    val world = worldLinearViewSource()
                    val display = displaySource() ?: return@FgColorEncoder
                    if (world == VK10.VK_NULL_HANDLE) display.copySrgbFlipped(cmd, src.image, dst.image, w, h)
                    else display.encode(cmd, DisplayOutputPass.Mode.FG_HUDLESS_SDR, dst.view, w, h, worldLinearView = world)
                }
                FrameGeneration.uiEncoder = null
            }

            else -> {
                FrameGeneration.swapchainFormat = VK10.VK_FORMAT_R8G8B8A8_UNORM
                FrameGeneration.hudlessFormat = VK10.VK_FORMAT_R8G8B8A8_UNORM
                FrameGeneration.hudlessEncoder = null
                FrameGeneration.uiEncoder = null
            }
        }
    }

    fun updateReferenceMode() {
        RayReconstruction.referenceMode = LuminaConfig.enabled && LuminaConfig.referenceMode
    }

    fun updateExposure(exposure: Float) {
        RayReconstruction.exposure = exposure
    }

    fun requestHistoryReset() = RayReconstruction.requestHistoryReset()
    fun specularReprojection() = if (RayReconstruction.enabled && !LuminaConfig.referenceMode) ClientRuntime.active()
        .activeWorldPhase()?.activeMotion?.reprojection else null

    @JvmStatic
    fun worldOverlayProjection(): GpuBufferSlice? = ClientRuntime.active().activeWorldPhase()?.unjitteredProjection
    @JvmStatic
    fun renderNativeSeeThrough(target: RenderTarget, frame: FeatureRenderDispatcher.PreparedFrame): Boolean =
        ClientRuntime.renderLoop().uiPhase()?.renderSeeThrough(target, null, frame::executeSeeThrough) == true

    fun panelRows(): List<PanelRow> {
        val c = ClientRuntime.active().activeControls() ?: return emptyList()
        val up = c::enabled
        val rr = { c.enabled && c.rayReconstructionEnabled && LuminaConfig.enabled }
        val fg = { c.enabled && c.frameGenerationEnabled }
        fun t(k: String) = Component.translatable(k)
        return listOf(
            PanelRow.Section(t("options.lumina.section.dlss")),
            PanelRow.Toggle(t("options.lumina.dlss.enabled"), null, c::enabled, c::setEnabled),
            PanelRow.Cycle(t("options.lumina.dlss.sr_preset"), null, { c.renderPreset.displayName }) { c.cyclePreset(it) }
                .also { it.visible = { up() && !rr() } },
            PanelRow.Cycle(t("options.lumina.dlss.rr_preset"), null, { c.rrModelPreset.displayName }) { c.cycleRrPreset(it) }
                .also { it.visible = rr },
            PanelRow.Toggle(
                t("options.lumina.dlss.frame_generation"),
                null,
                c::frameGenerationEnabled,
                c::setFrameGenerationEnabled,
            ).also { it.visible = up },
            PanelRow.Cycle(
                t("options.lumina.dlss.fg_multiplier"),
                null,
                { "${c.frameGenerationMultiplier}×" },
            ) { c.cycleFgMultiplier(it) }.also { it.visible = fg },
            PanelRow.Cycle(
                t("options.lumina.dlss.reflex"),
                null,
                { c.effectiveReflexMode.displayName },
            ) { c.cycleReflexMode(it) },
        )
    }
}
