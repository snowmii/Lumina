package me.snowmii.lumina

import me.snowmii.lumina.engine.accel.AccelDebugBlas
import me.snowmii.lumina.engine.accel.HardwareRayAcceleration
import net.minecraft.core.SectionPos
import net.minecraft.client.renderer.culling.Frustum
import net.minecraft.client.renderer.debug.DebugRenderer
import net.minecraft.gizmos.Gizmos
import net.minecraft.util.ARGB
import net.minecraft.util.debug.DebugValueAccess
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3

/**
 * Draws every frustum-visible triangle in the BLAS that contains the camera.
 *
 * Scoped to the standing BLAS so the overlay stays useful without distance LOD /
 * cross-BLAS budgeting hiding merge artifacts.
 */
class LuminaBlasTriangleDebugRenderer : DebugRenderer.SimpleDebugRenderer {
    override fun emitGizmos(
        camX: Double,
        camY: Double,
        camZ: Double,
        debugValues: DebugValueAccess,
        frustum: Frustum,
        partialTicks: Float,
    ) {
        val snapshot = HardwareRayAcceleration.debugSnapshot() ?: return
        if (!snapshot.ready) return

        for (blas in findBlasesContaining(snapshot.blases, camX, camY, camZ)) {
            if (frustum.isVisible(blas.geometryBounds)) drawVisibleTriangles(blas, frustum)
        }
    }

    private fun drawVisibleTriangles(blas: AccelDebugBlas, frustum: Frustum) {
        val vertices = blas.triangleVertices
        val triangleLimit = minOf(blas.triangleCount, vertices.size / VERTEX_FLOATS_PER_TRIANGLE)
        val ox = blas.minBlockX.toDouble()
        val oy = blas.minBlockY.toDouble()
        val oz = blas.minBlockZ.toDouble()

        for (triangle in 0..<triangleLimit) {
            val base = triangle * VERTEX_FLOATS_PER_TRIANGLE
            val x0 = ox + vertices[base]
            val y0 = oy + vertices[base + 1]
            val z0 = oz + vertices[base + 2]
            val x1 = ox + vertices[base + 3]
            val y1 = oy + vertices[base + 4]
            val z1 = oz + vertices[base + 5]
            val x2 = ox + vertices[base + 6]
            val y2 = oy + vertices[base + 7]
            val z2 = oz + vertices[base + 8]
            if (!frustum.isVisible(triangleBounds(x0, y0, z0, x1, y1, z1, x2, y2, z2))) continue

            val p0 = Vec3(x0, y0, z0)
            val p1 = Vec3(x1, y1, z1)
            val p2 = Vec3(x2, y2, z2)
            Gizmos.line(p0, p1, TRIANGLE_COLOR, TRIANGLE_LINE_WIDTH)
            Gizmos.line(p1, p2, TRIANGLE_COLOR, TRIANGLE_LINE_WIDTH)
            Gizmos.line(p2, p0, TRIANGLE_COLOR, TRIANGLE_LINE_WIDTH)
        }
    }

    private companion object {
        private val TRIANGLE_COLOR = ARGB.color(255, 64, 255, 96)
        private const val TRIANGLE_LINE_WIDTH = 1.0F
        private const val VERTEX_FLOATS_PER_TRIANGLE = 9
    }
}

/** Select by section ownership, so thin geometry bounds need not contain the camera. */
internal fun findBlasContaining(
    blases: List<AccelDebugBlas>,
    camX: Double,
    camY: Double,
    camZ: Double,
): AccelDebugBlas? {
    var best: AccelDebugBlas? = null
    var bestVolume = Long.MAX_VALUE
    for (blas in blases) {
        if (blas.triangleCount <= 0 || blas.triangleVertices.isEmpty()) continue
        if (!ownsCameraSection(blas, camX, camY, camZ)) continue
        val volume = (blas.maxBlockX - blas.minBlockX).toLong() *
            (blas.maxBlockY - blas.minBlockY) *
            (blas.maxBlockZ - blas.minBlockZ)
        if (volume < bestVolume) {
            best = blas
            bestVolume = volume
        }
    }
    return best
}

/** Include every split group belonging to the standing section, and merged groups covering it. */
internal fun findBlasesContaining(
    blases: List<AccelDebugBlas>, camX: Double, camY: Double, camZ: Double,
): List<AccelDebugBlas> = blases.filter { it.triangleCount > 0 && it.triangleVertices.isNotEmpty() &&
    ownsCameraSection(it, camX, camY, camZ) }

private fun ownsCameraSection(blas: AccelDebugBlas, x: Double, y: Double, z: Double): Boolean {
    if (blas.sourceSections.isEmpty()) return x >= blas.minBlockX && x < blas.maxBlockX &&
        y >= blas.minBlockY && y < blas.maxBlockY && z >= blas.minBlockZ && z < blas.maxBlockZ
    val key = SectionPos.asLong(SectionPos.blockToSectionCoord(x), SectionPos.blockToSectionCoord(y),
        SectionPos.blockToSectionCoord(z))
    return key in blas.sourceSections
}

internal fun triangleBounds(
    x0: Double, y0: Double, z0: Double,
    x1: Double, y1: Double, z1: Double,
    x2: Double, y2: Double, z2: Double,
): AABB {
    val minX = minOf(x0, x1, x2)
    val minY = minOf(y0, y1, y2)
    val minZ = minOf(z0, z1, z2)
    val maxX = maxOf(x0, x1, x2)
    val maxY = maxOf(y0, y1, y2)
    val maxZ = maxOf(z0, z1, z2)
    return AABB(minX, minY, minZ, maxX, maxY, maxZ)
}
