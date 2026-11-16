package me.snowmii.lumina.engine.material

import kotlin.math.sqrt

data class Rgb(val r: Float, val g: Float, val b: Float)

data class Rgba8(val r: Int, val g: Int, val b: Int, val a: Int) {
    init {
        require(r in 0..255 && g in 0..255 && b in 0..255 && a in 0..255)
    }
}

data class CanonicalMaterialSample(
    val tangentNormal: Rgb,
    val normalAvailable: Boolean,
    val ambientOcclusion: Float,
    val specularF0: Rgb,
    val linearRoughness: Float,
    val diffuseWeight: Float,
    val emissionStrength: Float,
    val transmissionWeight: Float = 1f,
    val ior: Float = 1.5f,
    val height: Float = 1f,
    val subsurface: Float = 0f,
    val porosity: Float = 0f,
) {
    companion object {
        val UNMATERIALLED = CanonicalMaterialSample(
            tangentNormal = Rgb(0f, 0f, 1f),
            normalAvailable = false,
            ambientOcclusion = 1f,
            specularF0 = Rgb(0.04f, 0.04f, 0.04f),
            linearRoughness = 1f,
            diffuseWeight = 1f,
            emissionStrength = 0f,
        )
    }
}

fun interface PbrMaterialAdapter<Source> {
    fun translate(source: Source): CanonicalMaterialSample
}

data class LabPbr13Sample(
    val baseColor: Rgb,
    val normalTexel: Rgba8?,
    val specularTexel: Rgba8?,
)

object LabPbr13Adapter : PbrMaterialAdapter<LabPbr13Sample> {
    private const val CHANNEL_MAX = 255f
    const val DEFAULT_POROSITY = 0.3f
    override fun translate(source: LabPbr13Sample): CanonicalMaterialSample {
        val (baseColor, normalTexel, specularTexel) = source
        val normal = normalTexel?.let(::decodeNormal) ?: CanonicalMaterialSample.UNMATERIALLED.tangentNormal
        val ao = normalTexel?.b?.div(255f) ?: 1f
        if (specularTexel == null) {
            return CanonicalMaterialSample.UNMATERIALLED.copy(
                tangentNormal = normal,
                normalAvailable = normalTexel != null,
                ambientOcclusion = ao,
                height = normalTexel?.a?.div(CHANNEL_MAX) ?: 1f,
                porosity = DEFAULT_POROSITY,
            )
        }

        val smoothness = specularTexel.r / 255f
        val roughness = (1f - smoothness) * (1f - smoothness)
        val metallic = specularTexel.g >= 230
        val f0 = if (metallic) metalF0(specularTexel.g, baseColor) else {
            val value = specularTexel.g / 255f
            Rgb(value, value, value)
        }
        val emission = if (specularTexel.a == 255) 0f else specularTexel.a / 254f
        val subsurface = if (!metallic && specularTexel.b >= 65) (specularTexel.b - 65) / 190f else 0f
        val porosity = if (!metallic && specularTexel.b <= 64) specularTexel.b / 64f else 0f

        return CanonicalMaterialSample(
            tangentNormal = normal,
            normalAvailable = normalTexel != null,
            ambientOcclusion = ao,
            height = normalTexel?.a?.div(CHANNEL_MAX) ?: 1f,
            specularF0 = f0,
            linearRoughness = roughness,
            diffuseWeight = if (metallic) 0f else 1f,
            emissionStrength = emission,
            subsurface = subsurface,
            porosity = porosity,
        )
    }

    private fun decodeNormal(texel: Rgba8): Rgb {
        val x = texel.r / 127.5f - 1f
        // LabPBR stores DirectX Y- normals; Lumina canonical normals use +Y up.
        val y = 1f - texel.g / 127.5f
        val z = sqrt((1f - x * x - y * y).coerceAtLeast(0f))
        val inverseLength = 1f / sqrt(x * x + y * y + z * z).coerceAtLeast(1e-12f)
        return Rgb(x * inverseLength, y * inverseLength, z * inverseLength)
    }

    private fun metalF0(code: Int, baseColor: Rgb): Rgb {
        val opticalConstants = when (code) {
            230 -> OpticalConstants(Rgb(2.9114f, 2.9497f, 2.5845f), Rgb(3.0893f, 2.9318f, 2.7670f))
            231 -> OpticalConstants(Rgb(0.18299f, 0.42108f, 1.3734f), Rgb(3.4242f, 2.3459f, 1.7704f))
            232 -> OpticalConstants(Rgb(1.3456f, 0.96521f, 0.61722f), Rgb(7.4746f, 6.3995f, 5.3031f))
            233 -> OpticalConstants(Rgb(3.1071f, 3.1812f, 2.3230f), Rgb(3.3314f, 3.3291f, 3.1350f))
            234 -> OpticalConstants(Rgb(0.27105f, 0.67693f, 1.3164f), Rgb(3.6092f, 2.6248f, 2.2921f))
            235 -> OpticalConstants(Rgb(1.91f, 1.83f, 1.44f), Rgb(3.51f, 3.4f, 3.18f))
            236 -> OpticalConstants(Rgb(2.3757f, 2.0847f, 1.8453f), Rgb(4.2655f, 3.7153f, 3.1365f))
            237 -> OpticalConstants(Rgb(0.15943f, 0.14512f, 0.13547f), Rgb(3.9291f, 3.19f, 2.38f))
            else -> return baseColor
        }
        return opticalConstants.f0()
    }

    private data class OpticalConstants(val n: Rgb, val k: Rgb) {
        fun f0() = Rgb(channel(n.r, k.r), channel(n.g, k.g), channel(n.b, k.b))

        private fun channel(n: Float, k: Float): Float {
            val nMinusOne = n - 1f
            val nPlusOne = n + 1f
            return (nMinusOne * nMinusOne + k * k) / (nPlusOne * nPlusOne + k * k)
        }
    }
}
