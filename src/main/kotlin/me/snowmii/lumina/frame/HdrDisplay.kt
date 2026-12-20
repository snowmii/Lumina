package me.snowmii.lumina.frame

import com.mojang.renderpearl.api.GpuFormat
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.vk.VulkanContext
import net.minecraft.client.Minecraft
import org.lwjgl.system.Platform
import org.lwjgl.vulkan.EXTSwapchainColorspace
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.slf4j.LoggerFactory

object HdrDisplay {
    private val logger = LoggerFactory.getLogger("lumina-hdr")

    const val HDR_SWAPCHAIN_FORMAT = VK10.VK_FORMAT_A2B10G10R10_UNORM_PACK32
    const val HDR_SWAPCHAIN_COLOR_SPACE = EXTSwapchainColorspace.VK_COLOR_SPACE_HDR10_ST2084_EXT

    @JvmStatic
    @Volatile
    var supported: Boolean = false
        private set

    @JvmStatic
    @Volatile
    var active: Boolean = false
        private set

    @JvmStatic
    @Volatile
    var autoPaperWhiteNits: Float = WindowsHdrDisplay.DEFAULT_PAPER_WHITE_NITS
        private set

    @JvmStatic
    @Volatile
    var autoPeakNits: Float = WindowsHdrDisplay.DEFAULT_PEAK_NITS
        private set

    @Volatile
    var onStateChanged: ((Boolean) -> Unit)? = null

    @Volatile
    private var outputPass: HdrOutputPass? = null

    @JvmStatic
    fun probeSurface(surfaceSupportsHdr10: Boolean, sdlWindowHandle: Long): Boolean {
        if (!surfaceSupportsHdr10) {
            supported = false
            setActive(false)
            return false
        }
        val windows = WindowsHdrDisplay.queryForSdlWindow(sdlWindowHandle)
        if (windows != null) {
            autoPaperWhiteNits = windows.paperWhiteNits
            autoPeakNits = windows.peakNits
            supported = windows.hdrEnabled
            setActive(supported && LuminaConfig.hdrEnabled)
            logger.info(
                "HDR surface probe: windowsHdr={}, paperWhite={} nits, peak={} nits, enabled={} -> active={}",
                windows.hdrEnabled,
                "%.0f".format(autoPaperWhiteNits),
                "%.0f".format(autoPeakNits),
                LuminaConfig.hdrEnabled,
                active,
            )
            return active
        }
        supported = Platform.get() != Platform.WINDOWS
        setActive(supported && LuminaConfig.hdrEnabled)
        logger.info("HDR surface probe: non-Windows HDR10 surface, enabled={} -> active={}", LuminaConfig.hdrEnabled, active)
        return active
    }

    @JvmStatic
    fun reconcileActive(sdlWindowHandle: Long): Boolean {
        if (supported) {
            val windows = WindowsHdrDisplay.queryForSdlWindow(sdlWindowHandle)
            if (windows != null) {
                autoPaperWhiteNits = windows.paperWhiteNits
                autoPeakNits = windows.peakNits
            }
        }
        val next = supported && LuminaConfig.hdrEnabled
        if (next != active) {
            setActive(next)
            logger.info(
                "HDR output switched -> active={} (paperWhite={} nits, peak={} nits)",
                active,
                "%.0f".format(effectivePaperWhiteNits()),
                "%.0f".format(effectivePeakNits()),
            )
        }
        return active
    }

    fun onSettingChanged() {
        if (!supported) return
        val mc = runCatching { Minecraft.getInstance() }.getOrNull() ?: return
        mc.invalidateSurfaceConfiguration()
    }

    @JvmStatic
    fun syncMainTargetFormat() {
        val main = runCatching { Minecraft.getInstance().gameRenderer.mainRenderTarget() }.getOrNull() ?: return
        val wanted = if (active) GpuFormat.RGBA16_FLOAT else GpuFormat.RGBA8_UNORM
        val current = main.getColorTexture()?.getFormat()
        if (current == wanted) return
        val access = main as HdrMainTargetAccess
        access.`lumina$setColorFormat`(wanted)
        main.resize(main.width, main.height)
    }

    private fun setActive(next: Boolean) {
        active = next
        onStateChanged?.invoke(next)
    }

    @JvmStatic
    fun effectivePaperWhiteNits(): Float =
        if (LuminaConfig.hdrManualCalibration) LuminaConfig.hdrPaperWhiteNits.toFloat() else autoPaperWhiteNits

    @JvmStatic
    fun effectivePeakNits(): Float =
        if (LuminaConfig.hdrManualCalibration) LuminaConfig.hdrPeakNits.toFloat() else autoPeakNits

    @JvmStatic
    fun headroomRatio(): Float =
        if (!active) 1f else (effectivePeakNits() / effectivePaperWhiteNits()).coerceAtLeast(1f)

    @JvmStatic
    fun encodeToSwapchain(
        commandBuffer: VkCommandBuffer,
        sourceImageView: Long,
        swapchainImage: Long,
        width: Int,
        height: Int,
    ) {
        requireOutputPass().encodeToSwapchain(
            commandBuffer,
            sourceImageView,
            swapchainImage,
            width,
            height,
            effectivePaperWhiteNits(),
            dither = true,
        )
    }

    @JvmStatic
    fun encodeToSwapchainView(
        commandBuffer: VkCommandBuffer,
        sourceImageView: Long,
        swapchainView: Long,
        width: Int,
        height: Int,
    ) {
        requireOutputPass().encodeToSwapchainView(
            commandBuffer,
            sourceImageView,
            swapchainView,
            width,
            height,
            effectivePaperWhiteNits(),
            dither = true,
        )
    }

    @JvmStatic
    fun onSwapchainDestroyed() {
        outputPass?.releaseStaging()
    }

    internal fun encodeFgHudless(
        commandBuffer: VkCommandBuffer,
        sourceImageView: Long,
        destinationImageView: Long,
        width: Int,
        height: Int,
    ) {
        requireOutputPass().encodePq10(
            commandBuffer,
            sourceImageView,
            destinationImageView,
            width,
            height,
            effectivePaperWhiteNits(),
            dither = false,
        )
    }

    internal fun encodeFgUi(
        commandBuffer: VkCommandBuffer,
        sourceImageView: Long,
        destinationImageView: Long,
        width: Int,
        height: Int,
    ) {
        requireOutputPass().encodeUiPq8(
            commandBuffer,
            sourceImageView,
            destinationImageView,
            width,
            height,
            effectivePaperWhiteNits(),
        )
    }

    private fun requireOutputPass(): HdrOutputPass =
        outputPass ?: HdrOutputPass(checkNotNull(VulkanContext.getCurrent()) { "No VulkanContext for HDR encode pass" })
            .also { outputPass = it }

    @JvmStatic
    fun closeGpu() {
        outputPass?.close()
        outputPass = null
    }
}
