package me.snowmii.lumina

import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Regression model for rays leaving a floor beside a concave wall edge. */
class ConcaveEdgeBiasTest {
    private data class Vec3(val x: Float, val y: Float, val z: Float) {
        operator fun plus(other: Vec3) = Vec3(x + other.x, y + other.y, z + other.z)
        operator fun minus(other: Vec3) = Vec3(x - other.x, y - other.y, z - other.z)
        operator fun times(scale: Float) = Vec3(x * scale, y * scale, z * scale)
        fun dot(other: Vec3) = x * other.x + y * other.y + z * other.z
        fun cross(other: Vec3) = Vec3(
            y * other.z - z * other.y,
            z * other.x - x * other.z,
            x * other.y - y * other.x,
        )
        fun length() = sqrt(dot(this))
        fun normalized() = this * (1f / length())
    }

    private fun intersectsTriangle(
        origin: Vec3,
        direction: Vec3,
        a: Vec3,
        b: Vec3,
        c: Vec3,
        tMin: Float,
        tMax: Float,
    ): Boolean {
        val edge1 = b - a
        val edge2 = c - a
        val p = direction.cross(edge2)
        val determinant = edge1.dot(p)
        if (abs(determinant) < 1e-6f) return false
        val inverseDeterminant = 1f / determinant
        val fromA = origin - a
        val u = fromA.dot(p) * inverseDeterminant
        if (u !in 0f..1f) return false
        val q = fromA.cross(edge1)
        val v = direction.dot(q) * inverseDeterminant
        if (v < 0f || u + v > 1f) return false
        val distance = edge2.dot(q) * inverseDeterminant
        return distance in tMin..tMax
    }

    private fun hitsWall(origin: Vec3, direction: Vec3, tMin: Float, tMax: Float): Boolean {
        val a = Vec3(1f, 1f, 0f)
        val b = Vec3(1f, 2f, 0f)
        val c = Vec3(1f, 2f, 1f)
        val d = Vec3(1f, 1f, 1f)
        return intersectsTriangle(origin, direction, a, b, c, tMin, tMax) ||
            intersectsTriangle(origin, direction, a, c, d, tMin, tMax)
    }

    private fun hitsFloor(origin: Vec3, direction: Vec3, tMin: Float): Boolean {
        val a = Vec3(0f, 1f, 0f)
        val b = Vec3(1f, 1f, 0f)
        val c = Vec3(1f, 1f, 1f)
        val d = Vec3(0f, 1f, 1f)
        return intersectsTriangle(origin, direction, a, c, b, tMin, 10f) ||
            intersectsTriangle(origin, direction, a, d, c, tMin, 10f)
    }

    private val surfacePos = Vec3(0.9995f, 1f, 0.5f)
    private val surfaceNormal = Vec3(0f, 1f, 0f)
    private val lightPos = Vec3(1.4f, 1.3f, 0.5f)
    private val direction = (lightPos - surfacePos).normalized()

    @Test
    fun `direction bias tunnels through adjacent wall`() {
        val origin = surfacePos + direction * 0.002f

        assertFalse(hitsWall(origin, direction, 0.001f, (lightPos - origin).length()))
    }

    @Test
    fun `normal bias and small tMin preserve adjacent wall hit`() {
        val side = if (direction.dot(surfaceNormal) >= 0f) 1f else -1f
        val origin = surfacePos + surfaceNormal * side * 0.001f

        assertTrue(
            hitsWall(origin, direction, 0.0f, (lightPos - origin).length()),
            "normal-biased ray must not skip concave-edge occluder",
        )
    }

    @Test
    fun `old tMin still skips blocker after normal bias`() {
        val origin = surfacePos + surfaceNormal * 0.001f

        assertFalse(hitsWall(origin, direction, 0.001f, (lightPos - origin).length()))
    }

    @Test
    fun `normal bias clears reconstructed point below source face`() {
        val reconstructed = surfacePos - surfaceNormal * 0.0005f
        val origin = reconstructed + surfaceNormal * 0.001f

        assertFalse(hitsFloor(origin, direction, 0.0f))
    }
}
