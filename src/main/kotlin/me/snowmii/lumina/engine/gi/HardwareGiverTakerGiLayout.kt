package me.snowmii.lumina.engine.gi

/** Shared descriptor ABI for the primary-surface path tracer. */
object HardwareGiverTakerGiLayout {
    const val ACCUMULATION_BINDING = 13
    const val NORMAL_OUTPUT_BINDING = 17
    const val DIFFUSE_OUTPUT_BINDING = 18
    const val SPECULAR_OUTPUT_BINDING = 19
    const val DEPTH_OUTPUT_BINDING = 20
    const val SPECULAR_MOTION_OUTPUT_BINDING = 21
    const val SKY_CACHE_BINDING = 22
    /** Compact sampling view of the buffer at binding 25; it has no separate allocation. */
    const val NEE_AT_COMPACT_SAMPLES_BINDING = 23
    const val TAKER_PROFILE_BINDING = 24
    /** Exact triangle catalogue, global proxies and screen feedback. */
    const val NEE_AT_STORAGE_BINDING = 25
    const val DESCRIPTOR_COUNT = 26
    const val PROFILE_DESCRIPTOR_COUNT = 26
    val STORAGE_BINDINGS = setOf(
        ACCUMULATION_BINDING, SKY_CACHE_BINDING, NEE_AT_COMPACT_SAMPLES_BINDING, TAKER_PROFILE_BINDING, NEE_AT_STORAGE_BINDING,
    )
    val PROFILE_STORAGE_BINDINGS = STORAGE_BINDINGS + TAKER_PROFILE_BINDING
    val STORAGE_IMAGE_BINDINGS = setOf(
        NORMAL_OUTPUT_BINDING, DIFFUSE_OUTPUT_BINDING, SPECULAR_OUTPUT_BINDING, DEPTH_OUTPUT_BINDING,
        SPECULAR_MOTION_OUTPUT_BINDING,
    )

}
