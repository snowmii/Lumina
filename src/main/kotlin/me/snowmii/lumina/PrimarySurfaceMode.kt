package me.snowmii.lumina

enum class PrimarySurfaceMode(
    val id: String,
    val translationKey: String,
) {
    RASTERIZED("rasterized", "options.lumina.primary_surface.rasterized"),
    RAY_TRACED("ray_traced", "options.lumina.primary_surface.ray_traced");

    companion object {
        fun byId(id: String?): PrimarySurfaceMode {
            if (id == null) return RAY_TRACED
            return entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: RAY_TRACED
        }
    }
}
