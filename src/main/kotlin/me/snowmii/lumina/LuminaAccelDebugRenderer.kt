package me.snowmii.lumina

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

/** Draws TLAS origin + per-section BLAS bounds. */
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
        Gizmos.cuboid(origin, GizmoStyle.stroke(TLAS_ORIGIN_COLOR, 3.0F)).setAlwaysOnTop()
        Gizmos.line(
            Vec3(origin.minX, origin.minY, origin.minZ),
            Vec3(origin.maxX, origin.maxY, origin.maxZ),
            TLAS_ORIGIN_COLOR,
            2.0F,
        )
        Gizmos.line(
            Vec3(origin.maxX, origin.minY, origin.minZ),
            Vec3(origin.minX, origin.maxY, origin.maxZ),
            TLAS_ORIGIN_COLOR,
            2.0F,
        )

        var tlasMinX = Double.POSITIVE_INFINITY
        var tlasMinY = Double.POSITIVE_INFINITY
        var tlasMinZ = Double.POSITIVE_INFINITY
        var tlasMaxX = Double.NEGATIVE_INFINITY
        var tlasMaxY = Double.NEGATIVE_INFINITY
        var tlasMaxZ = Double.NEGATIVE_INFINITY

        for (blas in snapshot.blases) {
            val box = AABB(
                blas.minBlockX.toDouble(),
                blas.minBlockY.toDouble(),
                blas.minBlockZ.toDouble(),
                blas.maxBlockX.toDouble(),
                blas.maxBlockY.toDouble(),
                blas.maxBlockZ.toDouble(),
            )
            tlasMinX = minOf(tlasMinX, box.minX)
            tlasMinY = minOf(tlasMinY, box.minY)
            tlasMinZ = minOf(tlasMinZ, box.minZ)
            tlasMaxX = maxOf(tlasMaxX, box.maxX)
            tlasMaxY = maxOf(tlasMaxY, box.maxY)
            tlasMaxZ = maxOf(tlasMaxZ, box.maxZ)

            val color = SECTION_BLAS_COLOR
            val width = 1.5F
            Gizmos.cuboid(box, GizmoStyle.stroke(color, width)).setAlwaysOnTop()

            val center = Vec3(
                (box.minX + box.maxX) * 0.5,
                (box.minY + box.maxY) * 0.5,
                (box.minZ + box.maxZ) * 0.5,
            )
            Gizmos.billboardText(
                "BLAS ${blas.triangleCount}",
                center,
                TextGizmo.Style.forColor(color).withScale(1.6F),
            ).setAlwaysOnTop()
        }

        if (tlasMinX.isFinite()) {
            Gizmos.cuboid(
                AABB(tlasMinX, tlasMinY, tlasMinZ, tlasMaxX, tlasMaxY, tlasMaxZ),
                GizmoStyle.stroke(TLAS_BOUNDS_COLOR, 4.0F),
            ).setAlwaysOnTop()
            Gizmos.billboardText(
                "TLAS ${snapshot.tlasInstanceCount}",
                Vec3(tlasMinX, tlasMaxY + 0.5, tlasMinZ),
                TextGizmo.Style.forColor(TLAS_BOUNDS_COLOR).withScale(2.0F),
            ).setAlwaysOnTop()
        }
    }

    private companion object {
        private const val SECTION_SIZE = 16
        private val SECTION_BLAS_COLOR = ARGB.color(255, 0, 220, 255)
        private val TLAS_ORIGIN_COLOR = ARGB.color(255, 255, 255, 0)
        private val TLAS_BOUNDS_COLOR = ARGB.color(255, 255, 64, 255)
    }
}
