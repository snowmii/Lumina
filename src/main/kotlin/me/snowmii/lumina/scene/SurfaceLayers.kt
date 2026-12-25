package me.snowmii.lumina.scene

import it.unimi.dsi.fastutil.HashCommon
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import org.joml.Matrix4fc

/**
 * Vanilla puts clothes, cracks, trims and glowing parts on something by drawing the same surface again. Drawing order decides
 * there, but a ray meets both at once, so every surface is lifted by one [STEP] for each one already drawn in its place.
 */
internal class SurfaceLayers {
    private val drawn = Long2IntOpenHashMap()

    fun clear() = drawn.clear()

    /** How many quads already have these corners and face this way, whichever corner they start from. */
    fun below(corners: FloatArray): Int {
        var first = 0
        for (corner in 1..<CORNERS) if (precedes(corners, corner, first)) first = corner
        var place = 0L
        for (i in 0..<CORNERS * 3) place = mix(place, corners[(first * 3 + i) % (CORNERS * 3)])
        return drawn.addTo(place, 1)
    }

    /** How many boxes with these [bounds] already stand where [m] puts this one. */
    fun below(bounds: FloatArray, m: Matrix4fc): Int {
        var place = 1L
        for (bound in bounds) place = mix(place, bound)
        place = mix(mix(mix(mix(place, m.m00()), m.m01()), m.m02()), m.m10())
        place = mix(mix(mix(mix(place, m.m11()), m.m12()), m.m20()), m.m21())
        place = mix(mix(mix(mix(place, m.m22()), m.m30()), m.m31()), m.m32())
        return drawn.addTo(place, 1)
    }

    private fun precedes(corners: FloatArray, a: Int, b: Int): Boolean {
        for (axis in 0..2) {
            val order = corners[a * 3 + axis].compareTo(corners[b * 3 + axis])
            if (order != 0) return order < 0
        }
        return false
    }

    /** Adding zero makes both zeros the same. */
    private fun mix(place: Long, value: Float) = HashCommon.mix(place * 31 + (value + 0f).toRawBits())

    companion object {
        const val STEP = 2e-4f
        private const val CORNERS = 4
    }
}
