package me.snowmii.lumina.display

import net.minecraft.client.Minecraft
import org.lwjgl.system.Platform
import org.lwjgl.vulkan.EXTSwapchainColorspace
import org.lwjgl.vulkan.VK10
import org.slf4j.LoggerFactory
import java.util.concurrent.CopyOnWriteArrayList

object HdrDisplay {
    private val logger = LoggerFactory.getLogger("lumina-hdr")

    const val HDR_SWAPCHAIN_FORMAT = VK10.VK_FORMAT_A2B10G10R10_UNORM_PACK32
    const val HDR_SWAPCHAIN_COLOR_SPACE = EXTSwapchainColorspace.VK_COLOR_SPACE_HDR10_ST2084_EXT

    @Volatile
    private var surfaceSupportsHdr10 = false
    @Volatile
    private var hdrEnabled = true
    @Volatile
    private var manualCalibration = false
    @Volatile
    private var manualPaperWhiteNits = WindowsHdrDisplay.DEFAULT_PAPER_WHITE_NITS
    @Volatile
    private var manualPeakNits = WindowsHdrDisplay.DEFAULT_PEAK_NITS
    private val stateListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()

    @JvmStatic
    @Volatile
    var supported = false; private set
    @JvmStatic
    @Volatile
    var active = false; private set
    @JvmStatic
    @Volatile
    var autoPaperWhiteNits = WindowsHdrDisplay.DEFAULT_PAPER_WHITE_NITS; private set
    @JvmStatic
    @Volatile
    var autoPeakNits = WindowsHdrDisplay.DEFAULT_PEAK_NITS; private set

    fun configure(enabled: Boolean, manualCalibration: Boolean, paperWhiteNits: Float, peakNits: Float) {
        this.hdrEnabled = enabled
        this.manualCalibration = manualCalibration
        this.manualPaperWhiteNits = paperWhiteNits
        this.manualPeakNits = peakNits
    }

    fun addStateListener(listener: (Boolean) -> Unit) {
        stateListeners.addIfAbsent(listener)
    }

    fun removeStateListener(listener: (Boolean) -> Unit) {
        stateListeners.remove(listener)
    }

    @JvmStatic
    fun probeSurface(surfaceSupportsHdr10: Boolean, sdlWindowHandle: Long): Boolean {
        this.surfaceSupportsHdr10 = surfaceSupportsHdr10
        if (!surfaceSupportsHdr10) {
            supported = false
            setActive(false)
            return false
        }
        val windows = refreshCapabilities(sdlWindowHandle)
        setActive(supported && hdrEnabled)
        if (windows != null) {
            logger.info(
                "HDR surface probe: windowsHdr={}, paperWhite={} nits, peak={} nits, enabled={} -> active={}",
                windows.hdrEnabled, "%.0f".format(autoPaperWhiteNits), "%.0f".format(autoPeakNits), hdrEnabled, active,
            )
        } else {
            logger.info("HDR surface probe: non-Windows HDR10 surface, enabled={} -> active={}", hdrEnabled, active)
        }
        return active
    }

    @JvmStatic
    fun reconcileActive(sdlWindowHandle: Long): Boolean {
        if (!surfaceSupportsHdr10) supported = false else refreshCapabilities(sdlWindowHandle)
        val next = supported && hdrEnabled
        if (next != active) {
            setActive(next)
            logger.info(
                "HDR output switched -> active={} (paperWhite={} nits, peak={} nits)",
                active, "%.0f".format(effectivePaperWhiteNits()), "%.0f".format(effectivePeakNits()),
            )
        }
        return active
    }

    fun onSettingChanged() {
        if (!supported) return
        runCatching { Minecraft.getInstance() }.getOrNull()?.invalidateSurfaceConfiguration()
    }

    @JvmStatic
    fun effectivePaperWhiteNits(): Float = if (manualCalibration) manualPaperWhiteNits else autoPaperWhiteNits
    @JvmStatic
    fun effectivePeakNits(): Float = if (manualCalibration) manualPeakNits else autoPeakNits
    @JvmStatic
    fun headroomRatio(): Float = if (!active) 1f else (effectivePeakNits() / effectivePaperWhiteNits()).coerceAtLeast(1f)

    private fun refreshCapabilities(sdlWindowHandle: Long): WindowsHdrMetrics? {
        val windows = WindowsHdrDisplay.queryForSdlWindow(sdlWindowHandle)
        if (windows != null) {
            autoPaperWhiteNits = windows.paperWhiteNits
            autoPeakNits = windows.peakNits
            supported = windows.hdrEnabled
        } else {
            supported = Platform.get() != Platform.WINDOWS
        }
        return windows
    }

    private fun setActive(next: Boolean) {
        if (next == active) return
        active = next
        for (listener in stateListeners) listener(next)
    }
}
