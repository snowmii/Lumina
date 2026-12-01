package me.snowmii.lumina.debug

import me.snowmii.lumina.Lumina
import me.snowmii.lumina.engine.accel.AccelDebugBlas
import net.minecraft.client.renderer.culling.Frustum
import net.minecraft.client.renderer.debug.DebugRenderer
import net.minecraft.core.SectionPos
import net.minecraft.gizmos.GizmoStyle
import net.minecraft.gizmos.Gizmos
import net.minecraft.gizmos.TextGizmo
import net.minecraft.util.ARGB
import net.minecraft.util.debug.DebugValueAccess
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import kotlin.math.sqrt

class LuminaAccelDebugRenderer : DebugRenderer.SimpleDebugRenderer {
    private val labelCandidates = ArrayList<LabelCandidate>()

    override fun emitGizmos(
        camX: Double,
        camY: Double,
        camZ: Double,
        debugValues: DebugValueAccess,
        frustum: Frustum,
        partialTicks: Float,
    ) {
        val snapshot = Lumina.luminaRenderer.accelDebugSnapshot() ?: return
        if (!snapshot.ready || snapshot.blases.isEmpty()) return

        val origin = AABB(
            snapshot.cameraSectionMinX.toDouble(),
            snapshot.cameraSectionMinY.toDouble(),
            snapshot.cameraSectionMinZ.toDouble(),
            snapshot.cameraSectionMinX + SECTION_SIZE.toDouble(),
            snapshot.cameraSectionMinY + SECTION_SIZE.toDouble(),
            snapshot.cameraSectionMinZ + SECTION_SIZE.toDouble(),
        )
        if (frustum.isVisible(origin)) {
            Gizmos.cuboid(origin.inflate(SURFACE_OFFSET), GizmoStyle.stroke(TLAS_ORIGIN_COLOR, 1.5f)).setAlwaysOnTop()
        }

        labelCandidates.clear()
        for (blas in snapshot.blases) {
            val box = blas.geometryBounds
            if (!frustum.isVisible(box)) continue

            val cx = (box.minX + box.maxX) * 0.5
            val cz = (box.minZ + box.maxZ) * 0.5
            val distSq = distanceSqToBox(camX, camY, camZ, box)
            if (!blas.feature && distSq > MAX_DRAW_DISTANCE_SQ) continue

            val dist = sqrt(distSq)
            val color = boxColor(blas, dist)
            val width = when {
                blas.feature -> 1.75f
                blas.rayActive -> 1.25f
                else -> 1.0f
            }
            val renderBox = renderBounds(box)
            val outline = Gizmos.cuboid(renderBox, GizmoStyle.stroke(color, width))
            if (blas.feature) outline.setAlwaysOnTop()

            if (distSq in MIN_LABEL_DISTANCE_SQ..MAX_LABEL_DISTANCE_SQ && (blas.feature || blas.rayActive || blas.proxy)) {
                val labelY = if (box.maxY - box.minY > 2.0) {
                    camY.coerceIn(box.minY + 0.6, box.maxY - 0.6)
                } else {
                    box.maxY + 0.25
                }
                labelCandidates.add(LabelCandidate(distSq, Vec3(cx, labelY, cz), labelText(blas), labelColor(blas)))
            }
        }

        if (labelCandidates.size > MAX_LABELS) {
            labelCandidates.sortBy { it.distSq }
        }
        val limit = minOf(labelCandidates.size, MAX_LABELS)
        for (i in 0 until limit) {
            val candidate = labelCandidates[i]
            Gizmos.billboardText(
                candidate.text,
                candidate.pos,
                TextGizmo.Style.forColor(candidate.color).withScale(LABEL_SCALE),
            ).setAlwaysOnTop()
        }
    }

    private fun renderBounds(box: AABB): AABB {
        val yPad = if (box.maxY - box.minY < MIN_BOX_HEIGHT) 0.02 else SURFACE_OFFSET
        return AABB(
            box.minX - SURFACE_OFFSET, box.minY - yPad, box.minZ - SURFACE_OFFSET,
            box.maxX + SURFACE_OFFSET, box.maxY + yPad, box.maxZ + SURFACE_OFFSET,
        )
    }

    private fun distanceSqToBox(x: Double, y: Double, z: Double, box: AABB): Double {
        val dx = when {
            x < box.minX -> box.minX - x
            x > box.maxX -> x - box.maxX
            else -> 0.0
        }
        val dy = when {
            y < box.minY -> box.minY - y
            y > box.maxY -> y - box.maxY
            else -> 0.0
        }
        val dz = when {
            z < box.minZ -> box.minZ - z
            z > box.maxZ -> z - box.maxZ
            else -> 0.0
        }
        return dx * dx + dy * dy + dz * dz
    }

    private fun boxColor(blas: AccelDebugBlas, dist: Double): Int {
        if (blas.feature) return FEATURE_COLOR
        val fade = (1.0 - dist / MAX_DRAW_DISTANCE).coerceIn(0.0, 1.0)
        return when {
            blas.proxy -> ARGB.color((30 + fade * 120).toInt(), 255, 180, 40)
            blas.rayActive -> ARGB.color((50 + fade * 170).toInt(), 0, 220, 255)
            else -> ARGB.color((20 + fade * 80).toInt(), 100, 125, 160)
        }
    }

    private fun labelColor(blas: AccelDebugBlas): Int = when {
        blas.feature -> FEATURE_COLOR
        blas.proxy -> PROXY_LABEL_COLOR
        blas.rayActive -> ACTIVE_LABEL_COLOR
        else -> INACTIVE_LABEL_COLOR
    }

    private fun labelText(blas: AccelDebugBlas): String = when {
        blas.feature -> "Feat ${formatTris(blas.triangleCount)}"
        blas.proxy -> "Proxy"
        else -> formatTris(blas.triangleCount)
    }

    private fun formatTris(count: Int): String =
        if (count >= 1000) String.format(java.util.Locale.ROOT, "%.1fk", count / 1000.0) else "$count"

    private class LabelCandidate(val distSq: Double, val pos: Vec3, val text: String, val color: Int)

    private companion object {
        private const val SECTION_SIZE = SectionPos.SECTION_SIZE
        private const val SURFACE_OFFSET = 0.01
        private const val MIN_BOX_HEIGHT = 0.04
        private const val MAX_DRAW_DISTANCE = (SECTION_SIZE * 4).toDouble()
        private const val MAX_DRAW_DISTANCE_SQ = MAX_DRAW_DISTANCE * MAX_DRAW_DISTANCE
        private const val MIN_LABEL_DISTANCE_SQ = 2.0 * 2.0
        private const val MAX_LABEL_DISTANCE_SQ = (SECTION_SIZE * 2).toDouble() * (SECTION_SIZE * 2).toDouble()
        private const val MAX_LABELS = 10
        private const val LABEL_SCALE = 0.85f
        private val FEATURE_COLOR = ARGB.color(220, 80, 255, 120)
        private val ACTIVE_LABEL_COLOR = ARGB.color(255, 0, 220, 255)
        private val INACTIVE_LABEL_COLOR = ARGB.color(200, 140, 165, 200)
        private val PROXY_LABEL_COLOR = ARGB.color(255, 255, 180, 40)
        private val TLAS_ORIGIN_COLOR = ARGB.color(180, 255, 240, 64)
    }
}
