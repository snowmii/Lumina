package me.snowmii.lumina.engine

import me.snowmii.lumina.Lumina
import me.snowmii.vklib.api.VulkanContext
import me.snowmii.vklib.api.VulkanContextRegistry
import org.slf4j.LoggerFactory

/** Shared Vulkan availability and final giver/taker status. */
object HardwareRaySupport {
    @JvmField @Volatile var contextReady: Boolean = false
    @JvmField @Volatile var enabled: Boolean = false
    @Volatile private var disabledAfterFailure = false
    @Volatile private var failureReason: String? = null

    @Volatile
    var lastGiverTakerHardware: Boolean = false
        internal set

    fun available(): Boolean = enabled && contextReady && !disabledAfterFailure
    fun context(): VulkanContext? = if (available()) VulkanContextRegistry.getCurrent() else null

    internal fun refreshEnabled() {
        enabled = Lumina.wantsHardwareRays()
        if (enabled) {
            disabledAfterFailure = false
            failureReason = null
        } else {
            lastGiverTakerHardware = false
        }
    }

    internal fun disableAfterFailure(reason: String) {
        if (disabledAfterFailure) return
        disabledAfterFailure = true
        failureReason = reason
        LoggerFactory.getLogger("lumina-hwrt").warn(
            "Disabling hardware giver/taker GI for this session: {}", reason,
        )
    }

    /** One-line F3 status for final hardware GI. */
    fun debugLine(): String {
        if (!Lumina.wantsHardwareRays()) return "Lumina RT: disabled"
        if (!contextReady) return "Lumina RT: giver/taker waiting for Vulkan"
        if (disabledAfterFailure) return "Lumina RT: giver/taker disabled (${failureReason ?: "error"})"
        return "Lumina RT: giver/taker=${if (lastGiverTakerHardware) "HW" else "unavailable"}"
    }
}
