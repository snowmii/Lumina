package me.snowmii.lumina.engine.gi

/** std430 layout shared by giver/taker storage and shaders. */
object HardwareGiverTakerGiLayout {
    const val ACCUMULATION_STRIDE_BYTES = 16
    const val PRIMARY_OPTICAL_BINDING = 14
    const val ACCUMULATION_BINDING = 15
    const val GEOMETRIC_NORMAL_BINDING = 16
    const val SCENE_COLOR_BINDING = 17
    const val SCENE_DEPTH_BINDING = 18
    const val NORMAL_OUTPUT_BINDING = 19
    const val DIFFUSE_OUTPUT_BINDING = 20
    const val SPECULAR_OUTPUT_BINDING = 21
    const val DESCRIPTOR_COUNT = 22
    val STORAGE_BINDINGS = setOf(ACCUMULATION_BINDING)
    val STORAGE_IMAGE_BINDINGS = setOf(NORMAL_OUTPUT_BINDING, DIFFUSE_OUTPUT_BINDING, SPECULAR_OUTPUT_BINDING)

    fun accumulationBytes(width: Int, height: Int): Long {
        require(width > 0 && height > 0) { "accumulation dimensions must be positive" }
        return width.toLong() * height.toLong() * ACCUMULATION_STRIDE_BYTES
    }
}
