package me.snowmii.lumina.frame

enum class TonemapOperator(
    val id: String,
    val translationKey: String,
) {
    ACES("aces", "options.lumina.tonemap.aces"),
    REINHARD("reinhard", "options.lumina.tonemap.reinhard"),
    REINHARD_MODIFIED("reinhard_modified", "options.lumina.tonemap.reinhard_modified"),
    HABLE_UC2("hable_uc2", "options.lumina.tonemap.hable_uc2"),
    HEJI_HABLE_ALU("heji_hable_alu", "options.lumina.tonemap.heji_hable_alu"),
    KHRONOS_PBR_NEUTRAL("khronos_neutral", "options.lumina.tonemap.khronos_neutral"),
    AGX("agx", "options.lumina.tonemap.agx"),
    LINEAR("linear", "options.lumina.tonemap.linear");

    companion object {
        fun byId(id: String?): TonemapOperator {
            if (id == null) return ACES
            return entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: ACES
        }
    }
}
