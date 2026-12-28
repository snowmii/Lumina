package me.snowmii.lumina.scene

import it.unimi.dsi.fastutil.HashCommon
import org.joml.Matrix4fc

/** How far from a surface a ray starts and stops, the same as in math.glsl. */
internal const val RAY_ORIGIN_EPSILON = 1e-4f

/** How far to look past a face for the block on that side of it. */
internal const val FACE_PROBE = 1f / 32f

/**
 * Vanilla puts clothes, cracks, trims and glowing parts on something by drawing the same surface again. Drawing order decides
 * there, but a ray meets both at once, so every surface is lifted by one [STEP] for each one already drawn in its place.
 */
internal class SurfaceLayers {
    private var keys = LongArray(INITIAL_CAPACITY)
    private var counts = IntArray(INITIAL_CAPACITY)
    private var stamps = IntArray(INITIAL_CAPACITY)
    private var mask = INITIAL_CAPACITY - 1
    private var size = 0
    private var threshold = (INITIAL_CAPACITY * 3) ushr 2
    private var generation = 1

    fun clear() {
        if (size == 0) return
        size = 0
        generation++
        if (generation == 0) {
            stamps.fill(0)
            generation = 1
        }
    }

    /** How many quads already have these corners and face this way, whichever corner they start from. */
    fun below(corners: FloatArray): Int {
        var first = 0
        for (corner in 1..<CORNERS) if (precedes(corners, corner, first)) first = corner
        var place = 0L
        for (i in 0..<CORNERS * 3) place = mix(place, corners[(first * 3 + i) % (CORNERS * 3)])
        return increment(place)
    }

    /** How many boxes with these bounds already stand where [m] puts this one. */
    fun below(boundsHash: Long, m: Matrix4fc): Int {
        var place = boundsHash
        place = mix(mix(mix(mix(place, m.m00()), m.m01()), m.m02()), m.m10())
        place = mix(mix(mix(mix(place, m.m11()), m.m12()), m.m20()), m.m21())
        place = mix(mix(mix(mix(place, m.m22()), m.m30()), m.m31()), m.m32())
        return increment(place)
    }

    private fun increment(key: Long): Int {
        val g = generation
        var slot = key.toInt() and mask
        while (true) {
            if (stamps[slot] != g) {
                stamps[slot] = g
                keys[slot] = key
                counts[slot] = 1
                if (++size >= threshold) grow()
                return 0
            }
            if (keys[slot] == key) {
                val prev = counts[slot]
                counts[slot] = prev + 1
                return prev
            }
            slot = (slot + 1) and mask
        }
    }

    private fun grow() {
        val oldKeys = keys
        val oldCounts = counts
        val oldStamps = stamps
        val g = generation
        val nextCap = oldKeys.size shl 1
        val nextKeys = LongArray(nextCap)
        val nextCounts = IntArray(nextCap)
        val nextStamps = IntArray(nextCap)
        val nextMask = nextCap - 1
        for (i in oldKeys.indices) {
            if (oldStamps[i] != g) continue
            val k = oldKeys[i]
            var slot = k.toInt() and nextMask
            while (nextStamps[slot] == g) slot = (slot + 1) and nextMask
            nextStamps[slot] = g
            nextKeys[slot] = k
            nextCounts[slot] = oldCounts[i]
        }
        keys = nextKeys
        counts = nextCounts
        stamps = nextStamps
        mask = nextMask
        threshold = (nextCap * 3) ushr 2
    }

    private fun precedes(corners: FloatArray, a: Int, b: Int): Boolean {
        for (axis in 0..2) {
            val order = corners[a * 3 + axis].compareTo(corners[b * 3 + axis])
            if (order != 0) return order < 0
        }
        return false
    }

    companion object {
        /** A ray leaves up to two epsilons above a surface and stops one above a lamp, so the next layer has to be further up. */
        const val STEP = 3 * RAY_ORIGIN_EPSILON
        private const val CORNERS = 4
        private const val INITIAL_CAPACITY = 32

        /** Adding zero makes both zeros the same. */
        private fun mix(place: Long, value: Float) = HashCommon.mix(place * 31 + (value + 0f).toRawBits())

        fun hashBounds(minX: Float, minY: Float, minZ: Float, maxX: Float, maxY: Float, maxZ: Float): Long =
            mix(mix(mix(mix(mix(mix(1L, minX), minY), minZ), maxX), maxY), maxZ)
    }
}
