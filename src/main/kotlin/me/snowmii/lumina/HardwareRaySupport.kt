package me.snowmii.lumina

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

	fun available(): Boolean = enabled && contextReady && !disabledAfterFailure

	fun context(): VulkanContext? = if (available()) VulkanContextRegistry.getCurrent() else null

	internal fun refreshEnabled() {
		enabled = Lumina.hardwareRayTracing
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

	/** One-line F3 status (mc-dlss style). */
	fun debugLine(): String {
		if (!enabled) return "Lumina RT: off"
		if (!contextReady) return "Lumina RT: waiting for Vulkan"
		if (disabledAfterFailure) {
			return "Lumina RT: software fallback (${failureReason ?: "error"})"
		}
		val sun = if (lastSunHardware) "HW" else "SW"
		val emissive = when {
			Lumina.temporalAccumulation -> "accum"
			lastEmissiveHardware -> "HW"
			else -> "SW"
		}
		val anySw = !lastSunHardware || (!Lumina.temporalAccumulation && !lastEmissiveHardware)
		return if (anySw) {
			"Lumina RT: sun=$sun emissive=$emissive (software fallback)"
		} else {
			"Lumina RT: sun=$sun emissive=$emissive"
		}
	}
}
