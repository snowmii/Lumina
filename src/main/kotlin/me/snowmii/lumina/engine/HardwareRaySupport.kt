package me.snowmii.lumina.engine
import me.snowmii.lumina.*

import me.snowmii.vklib.api.VulkanContext
import me.snowmii.vklib.api.VulkanContextRegistry

/** Tracks whether Lumina can use the vk-lib Vulkan compute path. */
object HardwareRaySupport {
	@JvmField
	@Volatile
	var contextReady: Boolean = false

	@JvmField
	@Volatile
	var enabled: Boolean = false

	@Volatile
	private var disabledAfterFailure = false

	@Volatile
	private var failureReason: String? = null

	/** Last completed frame: true if that pass used HW compute. */
	@Volatile
	var lastSunHardware: Boolean = false
		internal set

	@Volatile
	var lastEmissiveHardware: Boolean = false
		internal set

	@Volatile
	var lastAmbientHardware: Boolean = false
		internal set

	fun available(): Boolean = enabled && contextReady && !disabledAfterFailure

	fun context(): VulkanContext? = if (available()) VulkanContextRegistry.getCurrent() else null

	internal fun refreshEnabled() {
		enabled = Lumina.wantsHardwareRays()
		// Re-arm after the user flips the option so a one-shot failure does not
		// leave the toggle looking dead for the rest of the session.
		if (enabled) {
			disabledAfterFailure = false
			failureReason = null
			HardwareRayTracer.clearFailureLogs()
		}
	}

	internal fun disableAfterFailure(reason: String) {
		if (disabledAfterFailure) return
		disabledAfterFailure = true
		failureReason = reason
		org.slf4j.LoggerFactory.getLogger("lumina-hwrt").warn(
			"Disabling hardware ray tracing for this session: {}",
			reason,
		)
	}

	private fun label(mode: RayPassMode, hardware: Boolean): String = when (mode) {
		RayPassMode.OFF -> "off"
		// HARDWARE has no software fallback: the pass is simply unlit when HW is unavailable.
		RayPassMode.HARDWARE -> if (hardware) "HW" else "unavailable"
		RayPassMode.SOFTWARE -> "SW"
	}

	/** One-line F3 status (mc-dlss style). */
	fun debugLine(): String {
		if (!Lumina.wantsHardwareRays()) {
			return "Lumina RT: sun=${label(LuminaConfig.sunRayMode, false)} emissive=${label(LuminaConfig.emissiveRayMode, false)} ambient=${label(LuminaConfig.ambientRayMode, false)}"
		}
		if (!contextReady) return "Lumina RT: waiting for Vulkan"
		if (disabledAfterFailure) {
			return "Lumina RT: hardware disabled (${failureReason ?: "error"})"
		}
		val sun = label(LuminaConfig.sunRayMode, lastSunHardware)
		val emissive = when {
			LuminaConfig.emissiveRayMode == RayPassMode.OFF -> "off"
			else -> label(LuminaConfig.emissiveRayMode, lastEmissiveHardware)
		}
		val ambient = when (LuminaConfig.ambientRayMode) {
			RayPassMode.OFF -> "off"
			RayPassMode.HARDWARE -> if (lastAmbientHardware) "HW" else "unavailable"
			RayPassMode.SOFTWARE -> "unavailable"
		}
		val anyUnavailable = (LuminaConfig.sunRayMode == RayPassMode.HARDWARE && !lastSunHardware) ||
			(LuminaConfig.emissiveRayMode == RayPassMode.HARDWARE && !lastEmissiveHardware) ||
			(LuminaConfig.ambientRayMode == RayPassMode.HARDWARE && !lastAmbientHardware)
		return if (anyUnavailable) {
			"Lumina RT: sun=$sun emissive=$emissive ambient=$ambient (accel not ready)"
		} else {
			"Lumina RT: sun=$sun emissive=$emissive ambient=$ambient"
		}
	}
}
