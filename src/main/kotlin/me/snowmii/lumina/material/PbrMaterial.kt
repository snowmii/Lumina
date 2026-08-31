package me.snowmii.lumina.material

data class Rgb(val r: Float, val g: Float, val b: Float)

data class Rgba8(val r: Int, val g: Int, val b: Int, val a: Int) {
    init {
        require(r in 0..255 && g in 0..255 && b in 0..255 && a in 0..255)
    }

}

/** Engine-owned material representation. External PBR layouts must translate into this form. */
data class CanonicalMaterialSample(
    val tangentNormal: Rgb,
    val normalAvailable: Boolean,
    val ambientOcclusion: Float,
    val specularF0: Rgb,
    val linearRoughness: Float,
    val diffuseWeight: Float,
    val emissionStrength: Float,
    /** Fraction of interface energy allowed to refract for translucent layers. */
    val transmissionWeight: Float = 1f,
    /** Outside/inside dielectric index of refraction. */
    val ior: Float = 1.5f,
) {
    companion object {
        /** Missing companion maps: no guessed vanilla material. */
        val UNMATERIALLED = CanonicalMaterialSample(
            tangentNormal = Rgb(0f, 0f, 1f),
            normalAvailable = false,
            ambientOcclusion = 1f,
            specularF0 = Rgb(0f, 0f, 0f),
            linearRoughness = 1f,
            diffuseWeight = 1f,
            emissionStrength = 0f,
            transmissionWeight = 1f,
            ior = 1.5f,
        )
    }
}

/** Translation seam for resource-pack PBR standards. Each adapter owns its source layout. */
fun interface PbrMaterialAdapter<Source> {
    fun translate(source: Source): CanonicalMaterialSample
}
