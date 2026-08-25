package me.snowmii.lumina.engine
import me.snowmii.lumina.*

/** Per-pass backend: skip, fragment DDA, or Vulkan ray-query compute. */
enum class RayPassMode {
	OFF,
	SOFTWARE,
	HARDWARE,
	;

	companion object {
		fun fromOrdinal(value: Int): RayPassMode = entries[value.coerceIn(0, entries.lastIndex)]

		fun fromName(name: String?, fallback: RayPassMode = HARDWARE): RayPassMode {
			if (name.isNullOrBlank()) return fallback
			return entries.find { it.name.equals(name, ignoreCase = true) } ?: fallback
		}
	}
}
