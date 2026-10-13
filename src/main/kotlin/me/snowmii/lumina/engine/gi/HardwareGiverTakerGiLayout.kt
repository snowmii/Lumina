package me.snowmii.lumina.engine.gi

/** std430 layout shared by giver/taker storage and shaders. */
object HardwareGiverTakerGiLayout {
    const val ACCUMULATION_BINDING = 13
    const val NORMAL_OUTPUT_BINDING = 17
    const val DIFFUSE_OUTPUT_BINDING = 18
    const val SPECULAR_OUTPUT_BINDING = 19
    const val DEPTH_OUTPUT_BINDING = 20
    const val SPECULAR_MOTION_OUTPUT_BINDING = 21
    const val SKY_CACHE_BINDING = 22
    const val LATER_BOUNCE_BINDING = 23
    const val TAKER_WAVEFRONT_STRIDE_BYTES = 16
    const val TAKER_PROFILE_BINDING = 24
    /** Learned light lists and emitter catalog (LearnedLights); dummy storage while that is off. */
    const val LEARNED_LIGHTS_BINDING = 25
    const val DESCRIPTOR_COUNT = 26
    const val PROFILE_DESCRIPTOR_COUNT = 26
    val STORAGE_BINDINGS = setOf(
        ACCUMULATION_BINDING, SKY_CACHE_BINDING, LATER_BOUNCE_BINDING, TAKER_PROFILE_BINDING, LEARNED_LIGHTS_BINDING,
    )
    val PROFILE_STORAGE_BINDINGS = STORAGE_BINDINGS + TAKER_PROFILE_BINDING
    val STORAGE_IMAGE_BINDINGS = setOf(
        NORMAL_OUTPUT_BINDING, DIFFUSE_OUTPUT_BINDING, SPECULAR_OUTPUT_BINDING, DEPTH_OUTPUT_BINDING,
        SPECULAR_MOTION_OUTPUT_BINDING,
    )

    fun takerWavefrontBytes(width: Int, height: Int): Long {
        require(width > 0 && height > 0)
        return Math.multiplyExact(width.toLong() * height, TAKER_WAVEFRONT_STRIDE_BYTES.toLong())
    }


}
