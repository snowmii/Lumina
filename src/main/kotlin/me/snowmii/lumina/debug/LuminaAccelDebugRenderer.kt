package me.snowmii.lumina.debug

import me.snowmii.lumina.engine.accel.HardwareRayAcceleration
import net.minecraft.client.renderer.culling.Frustum
import net.minecraft.client.renderer.debug.DebugRenderer
import net.minecraft.gizmos.GizmoStyle
import net.minecraft.gizmos.Gizmos
import net.minecraft.gizmos.TextGizmo
import net.minecraft.util.ARGB
import net.minecraft.util.debug.DebugValueAccess
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3

class LuminaAccelDebugRenderer : DebugRenderer.SimpleDebugRenderer {
    override fun emitGizmos(
        camX: Double,
        camY: Double,
        camZ: Double,
        debugValues: DebugValueAccess,
        frustum: Frustum,
        partialTicks: Float,
    ) {
        val snapshot = HardwareRayAcceleration.debugSnapshot() ?: return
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
            Gizmos.cuboid(origin, GizmoStyle.stroke(TLAS_ORIGIN_COLOR, 1.5F))
        }

        var tlasMinX = Double.POSITIVE_INFINITY
        var tlasMinY = Double.POSITIVE_INFINITY
        var tlasMinZ = Double.POSITIVE_INFINITY
        var tlasMaxX = Double.NEGATIVE_INFINITY
        var tlasMaxY = Double.NEGATIVE_INFINITY
        var tlasMaxZ = Double.NEGATIVE_INFINITY

        for (blas in snapshot.blases) {
            val box = blas.geometryBounds
            tlasMinX = minOf(tlasMinX, box.minX)
            tlasMinY = minOf(tlasMinY, box.minY)
            tlasMinZ = minOf(tlasMinZ, box.minZ)
            tlasMaxX = maxOf(tlasMaxX, box.maxX)
            tlasMaxY = maxOf(tlasMaxY, box.maxY)
            tlasMaxZ = maxOf(tlasMaxZ, box.maxZ)

            if (!frustum.isVisible(box)) continue

            val color = if (blas.proxy) PROXY_COLOR else SECTION_BLAS_COLOR
            val width = 1.5F
            val renderBox = if (box.maxY - box.minY < MIN_BOX_HEIGHT) {
                AABB(box.minX, box.minY - 0.02, box.minZ, box.maxX, box.maxY + 0.02, box.maxZ)
            } else {
                box
            }
            Gizmos.cuboid(renderBox, GizmoStyle.stroke(color, width)).setAlwaysOnTop()

            val cx = (box.minX + box.maxX) * 0.5
            val cz = (box.minZ + box.maxZ) * 0.5
            val dx = cx - camX
            val dy = box.maxY - camY
            val dz = cz - camZ
            if (dx * dx + dy * dy + dz * dz <= MAX_TEXT_DISTANCE_SQ) {
                val labelPos = Vec3(cx, box.maxY + 0.25, cz)
                Gizmos.billboardText(
                    if (blas.proxy) "Proxy" else "BLAS ${blas.triangleCount}",
                    labelPos,
                    TextGizmo.Style.forColor(color).withScale(1.4F),
                ).setAlwaysOnTop()
            }
        }

        if (tlasMinX.isFinite()) {
            val tlasBox = AABB(tlasMinX, tlasMinY, tlasMinZ, tlasMaxX, tlasMaxY, tlasMaxZ)
            if (frustum.isVisible(tlasBox)) {
                Gizmos.cuboid(tlasBox, GizmoStyle.stroke(TLAS_BOUNDS_COLOR, 2.5F))
                Gizmos.billboardText(
                    "TLAS ${snapshot.tlasInstanceCount} " +
                        "(Proxy ${snapshot.blases.count { it.proxy }}, Built ${snapshot.blases.count { !it.proxy }})",
                    Vec3(tlasMinX, tlasMaxY + 0.5, tlasMinZ),
                    TextGizmo.Style.forColor(TLAS_BOUNDS_COLOR).withScale(2.0F),
                )
            }
        }
    }

    private companion object {
        private const val SECTION_SIZE = 16
        private const val MIN_BOX_HEIGHT = 0.04
        private const val MAX_TEXT_DISTANCE_SQ = 64.0 * 64.0
        private val SECTION_BLAS_COLOR = ARGB.color(255, 0, 220, 255)
        private val PROXY_COLOR = ARGB.color(255, 255, 180, 32)
        private val TLAS_ORIGIN_COLOR = ARGB.color(255, 255, 255, 0)
        private val TLAS_BOUNDS_COLOR = ARGB.color(255, 255, 64, 255)
    }
}
