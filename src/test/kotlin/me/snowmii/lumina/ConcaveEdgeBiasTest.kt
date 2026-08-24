package me.snowmii.lumina

import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Reproduces the concave shared-edge light-leak geometry used by HW/SW shadow rays:
 * `origin = surfacePos + direction * 0.002` with `tMin = 0.001`.
 *
 * Floor (y=1) and wall (x=1) share the edge at (1,1,*). A shaded floor texel near that
 * edge, shooting toward a light past the corner, biases the origin through the wall plane
 * so the occluder is never hit — matching the bright L-seams in screenshots.
 */
class ConcaveEdgeBiasTest {
    private data class Vec3(val x: Float, val y: Float, val z: Float) {
        operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
        operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)
        operator fun times(s: Float) = Vec3(x * s, y * s, z * s)
        fun length() = sqrt(x * x + y * y + z * z)
        fun normalized(): Vec3 {
            val len = length()
            return Vec3(x / len, y / len, z / len)
        }
        fun dot(o: Vec3) = x * o.x + y * o.y + z * o.z
        fun cross(o: Vec3) = Vec3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
    }

    /** Same edge rules as sun_trace / emissive SW Möller–Trumbore. */
    private fun intersectsTriangle(
        origin: Vec3,
        direction: Vec3,
        a: Vec3,
        b: Vec3,
        c: Vec3,
        minDistance: Float,
        maxDistance: Float,
    ): Boolean {
        val edge1 = b - a
        val edge2 = c - a
        val p = direction.cross(edge2)
        val determinant = edge1.dot(p)
        if (abs(determinant) < 1e-6f) return false
        val invDet = 1f / determinant
        val t = origin - a
        val u = t.dot(p) * invDet
        if (u < 0f || u > 1f) return false
        val q = t.cross(edge1)
        val v = direction.dot(q) * invDet
        if (v < 0f || u + v > 1f) return false
        val distance = edge2.dot(q) * invDet
        return distance >= minDistance && distance <= maxDistance
    }

    private fun hitsWall(origin: Vec3, direction: Vec3, tMin: Float, tMax: Float): Boolean {
        // Wall face at x=1, covering y in [1,2], z in [0,1] (inward -X toward room).
        val a = Vec3(1f, 1f, 0f)
        val b = Vec3(1f, 2f, 0f)
        val c = Vec3(1f, 2f, 1f)
        val d = Vec3(1f, 1f, 1f)
        return intersectsTriangle(origin, direction, a, b, c, tMin, tMax) ||
            intersectsTriangle(origin, direction, a, c, d, tMin, tMax)
    }

    /** Matches emissive_ray_hw / ambient_ray_hw / sun_ray_hw origin policy. */
    private fun directionBiasedOrigin(surfacePos: Vec3, direction: Vec3) =
        surfacePos + direction * 0.002f

    @Test
    fun `shadow ray near shared edge must still hit adjacent wall`() {
        val surfacePos = Vec3(0.9995f, 1f, 0.5f)
        val lightPos = Vec3(1.4f, 1.3f, 0.5f)
        val direction = (lightPos - surfacePos).normalized()
        val origin = directionBiasedOrigin(surfacePos, direction)
        val tMin = 0.001f
        val tMax = (lightPos - origin).length()

        // Desired: occluder blocks. Current direction bias makes this red (light leak).
        assertTrue(
            hitsWall(origin, direction, tMin, tMax),
            "direction-biased origin skipped wall — light leak. origin=$origin dir=$direction",
        )
    }

    @Test
    fun `normal bias at same texel hits wall occluder`() {
        val surfacePos = Vec3(0.9995f, 1f, 0.5f)
        val lightPos = Vec3(1.4f, 1.3f, 0.5f)
        val direction = (lightPos - surfacePos).normalized()
        val origin = surfacePos + Vec3(0f, 1f, 0f) * 0.002f
        val tMin = 0.001f
        val tMax = (lightPos - origin).length()

        assertTrue(hitsWall(origin, direction, tMin, tMax))
    }

    @Test
    fun `direction bias currently skips wall — documents the leak`() {
        val surfacePos = Vec3(0.9995f, 1f, 0.5f)
        val lightPos = Vec3(1.4f, 1.3f, 0.5f)
        val direction = (lightPos - surfacePos).normalized()
        val origin = directionBiasedOrigin(surfacePos, direction)
        val tMin = 0.001f
        val tMax = (lightPos - origin).length()

        assertFalse(
            hitsWall(origin, direction, tMin, tMax),
            "if this passes after a fix, delete this canary — leak geometry changed",
        )
    }
}
