package me.snowmii.lumina.engine.material.labpbr

import kotlin.math.roundToInt
import kotlin.math.sqrt

internal const val EMISSION_UNMAPPED = 255
internal const val EMISSION_AUTHORED_MAX = EMISSION_UNMAPPED - 1

internal fun encodeEmissionByte(value: Float): Int =
    (value.coerceIn(0f, 1f) * EMISSION_AUTHORED_MAX).roundToInt()

internal fun withEmissionByte(material: Int, emissionByte: Int): Int =
    (material and 0xFFFF00FF.toInt()) or ((emissionByte and 255) shl 8)

internal fun unmappedEmissionPixel(material: Int): Int =
    withEmissionByte(material, EMISSION_UNMAPPED)

object LabPbr13Adapter {
    private const val CHANNEL_MAX = 255f
    const val DEFAULT_POROSITY = 0.3f
    const val METAL_CODE_MIN = 230
    const val POROSITY_BLUE_MAX = 64
    private const val DEFAULT_DIELECTRIC_CODE = 10
    private const val DEFAULT_WATER_CODE = 238
    private const val WATER_KIND_FLAG = 64
    private const val POROSITY_KIND_FLAG = 128

    private const val SUBSURFACE_RANGE = (255 - POROSITY_BLUE_MAX - 1).toFloat()

    internal fun emissionStrength(alpha: Int): Float =
        if (alpha == EMISSION_UNMAPPED) 0f else alpha / EMISSION_AUTHORED_MAX.toFloat()

    internal fun subsurface(metallic: Boolean, blue: Int): Float =
        if (!metallic && blue > POROSITY_BLUE_MAX) (blue - POROSITY_BLUE_MAX - 1) / SUBSURFACE_RANGE else 0f

    private fun porosity(metallic: Boolean, blue: Int): Float =
        if (!metallic && blue <= POROSITY_BLUE_MAX) blue / POROSITY_BLUE_MAX.toFloat() else 0f

    internal fun packNormalAoArgb(normalArgb: Int): Int {
        val nr = normalArgb shr 16 and 255
        val ng = normalArgb shr 8 and 255
        val nx = nr / 127.5f - 1f
        val ny = 1f - ng / 127.5f
        val r2 = nx * nx + ny * ny
        val r: Int
        val g: Int
        if (r2 <= 1f) {
            r = nr
            g = 255 - ng
        } else {
            val invLen = 1f / sqrt(r2)
            r = ((nx * invLen * 0.5f + 0.5f).coerceIn(0f, 1f) * CHANNEL_MAX).roundToInt()
            g = ((ny * invLen * 0.5f + 0.5f).coerceIn(0f, 1f) * CHANNEL_MAX).roundToInt()
        }
        val ao = normalArgb and 255
        val height = normalArgb ushr 24
        return (ao shl 24) or (r shl 16) or (g shl 8) or height
    }

    internal fun packMaterialArgb(
        specArgb: Int,
        hasSpec: Boolean,
        isWater: Boolean,
    ): Int {
        val roughnessByte: Int
        val emissionByte: Int
        val metalCode: Int
        val subsurfaceValue: Float
        val porosityValue: Float
        if (hasSpec) {
            val sr = specArgb shr 16 and 255
            val sg = specArgb shr 8 and 255
            val sb = specArgb and 255
            val sa = specArgb ushr 24
            roughnessByte = 255 - sr
            emissionByte = if (sa == EMISSION_UNMAPPED) 0 else sa
            metalCode = sg
            val metallic = sg >= METAL_CODE_MIN
            subsurfaceValue = subsurface(metallic, sb)
            porosityValue = porosity(metallic, sb)
        } else {
            roughnessByte = 255
            emissionByte = 0
            metalCode = if (isWater) DEFAULT_WATER_CODE else DEFAULT_DIELECTRIC_CODE
            subsurfaceValue = 0f
            porosityValue = DEFAULT_POROSITY
        }
        val porosityKind = !isWater && subsurfaceValue <= 0f
        val extraValue = when {
            isWater -> 1f
            porosityKind -> porosityValue
            else -> subsurfaceValue
        }
        val packedExtra = (extraValue.coerceIn(0f, 1f) * 63f).roundToInt() or
            (if (isWater) WATER_KIND_FLAG else 0) or
            (if (porosityKind) POROSITY_KIND_FLAG else 0)
        return (packedExtra shl 24) or (roughnessByte shl 16) or (emissionByte shl 8) or metalCode
    }
}
