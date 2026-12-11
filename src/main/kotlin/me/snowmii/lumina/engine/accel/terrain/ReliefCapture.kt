package me.snowmii.lumina.engine.accel.terrain

import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.material.labpbr.ReliefSpriteTable
import me.snowmii.lumina.setting.ReliefMode
import net.minecraft.client.renderer.block.BlockAndTintGetter
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.state.BlockState
import kotlin.math.abs

private const val UNIT_EPS = 1e-3f
private const val UV_EPS = 1e-5f

internal fun reliefFaceFlags(
    region: BlockAndTintGetter,
    origin: BlockPos,
    vertices: FloatArray,
    uvs: FloatArray,
    cells: QuadCells,
    quadState: BlockState?,
    reliefMode: ReliefMode,
    sprites: ReliefSpriteTable,
    pos: BlockPos.MutableBlockPos,
): Int {
    if (reliefMode == ReliefMode.OFF || quadState == null || !quadState.canOcclude()) return 0
    if (!Block.isShapeFullBlock(quadState.occlusionShape)) return 0

    val u0 = uvs[0]
    val v0 = uvs[1]
    val u1 = uvs[2]
    val v1 = uvs[3]
    val u2 = uvs[4]
    val v2 = uvs[5]
    val u3 = uvs[6]
    val v3 = uvs[7]
    val sprite = sprites.lookupFullSprite(
        minOf(u0, u1, u2, u3),
        minOf(v0, v1, v2, v3),
        maxOf(u0, u1, u2, u3),
        maxOf(v0, v1, v2, v3),
    ) ?: return 0
    if (sprite.width <= 0 || sprite.width != sprite.height) return 0

    val mode = when (reliefMode) {
        ReliefMode.OFF -> return 0
        ReliefMode.AUTO -> sprite.mode
        ReliefMode.SHARP -> TriangleRecord.RELIEF_MODE_SHARP
        ReliefMode.SMOOTH -> TriangleRecord.RELIEF_MODE_SMOOTH
    }
    if (mode == TriangleRecord.RELIEF_MODE_NONE) return 0
    if (abs((u0 + u2) - (u1 + u3)) > 1e-4f || abs((v0 + v2) - (v1 + v3)) > 1e-4f) return 0

    val p0x = vertices[0]
    val p0y = vertices[1]
    val p0z = vertices[2]
    val p1x = vertices[3]
    val p1y = vertices[4]
    val p1z = vertices[5]
    val p2x = vertices[6]
    val p2y = vertices[7]
    val p2z = vertices[8]
    val p3x = vertices[9]
    val p3y = vertices[10]
    val p3z = vertices[11]
    if (abs((p0x + p2x) - (p1x + p3x)) > UNIT_EPS ||
        abs((p0y + p2y) - (p1y + p3y)) > UNIT_EPS ||
        abs((p0z + p2z) - (p1z + p3z)) > UNIT_EPS
    ) return 0

    val d1 = unitCardinal(p1x - p0x, p1y - p0y, p1z - p0z) ?: return 0
    val d3 = unitCardinal(p3x - p0x, p3y - p0y, p3z - p0z) ?: return 0
    if (d1.axis == d3.axis) return 0
    val faceDir = unitCardinal(
        (d1.stepY * d3.stepZ - d1.stepZ * d3.stepY).toFloat(),
        (d1.stepZ * d3.stepX - d1.stepX * d3.stepZ).toFloat(),
        (d1.stepX * d3.stepY - d1.stepY * d3.stepX).toFloat(),
    ) ?: return 0

    val localFace = when (faceDir.axis) {
        Direction.Axis.X -> (p0x + p1x + p2x + p3x) * 0.25f - cells.bx
        Direction.Axis.Y -> (p0y + p1y + p2y + p3y) * 0.25f - cells.by
        Direction.Axis.Z -> (p0z + p1z + p2z + p3z) * 0.25f - cells.bz
    }
    val expectedFace = if (faceDir.axisDirection == Direction.AxisDirection.POSITIVE) 1f else 0f
    if (abs(localFace - expectedFace) > UNIT_EPS) return 0

    val du1 = u1 - u0
    val dv1 = v1 - v0
    val du3 = u3 - u0
    val dv3 = v3 - v0
    val uDir: Direction
    val vDir: Direction
    if (abs(dv1) <= UV_EPS && abs(du3) <= UV_EPS && abs(du1) > UV_EPS && abs(dv3) > UV_EPS) {
        uDir = if (du1 > 0f) d1 else d1.opposite
        vDir = if (dv3 > 0f) d3 else d3.opposite
    } else if (abs(du1) <= UV_EPS && abs(dv3) <= UV_EPS && abs(dv1) > UV_EPS && abs(du3) > UV_EPS) {
        uDir = if (du3 > 0f) d3 else d3.opposite
        vDir = if (dv1 > 0f) d1 else d1.opposite
    } else {
        return 0
    }

    var openEdges = 0
    if (isReliefEdgeOpen(region, origin, cells, faceDir, uDir.opposite, pos)) openEdges =
        openEdges or TriangleRecord.FLAG_RELIEF_OPEN_NEG_U
    if (isReliefEdgeOpen(region, origin, cells, faceDir, uDir, pos)) openEdges =
        openEdges or TriangleRecord.FLAG_RELIEF_OPEN_POS_U
    if (isReliefEdgeOpen(region, origin, cells, faceDir, vDir.opposite, pos)) openEdges =
        openEdges or TriangleRecord.FLAG_RELIEF_OPEN_NEG_V
    if (isReliefEdgeOpen(region, origin, cells, faceDir, vDir, pos)) openEdges =
        openEdges or TriangleRecord.FLAG_RELIEF_OPEN_POS_V
    return (mode shl TriangleRecord.RELIEF_MODE_SHIFT) or openEdges
}

private fun unitCardinal(dx: Float, dy: Float, dz: Float): Direction? {
    val ax = abs(dx)
    val ay = abs(dy)
    val az = abs(dz)
    return when {
        abs(ax - 1f) <= UNIT_EPS && ay <= UNIT_EPS && az <= UNIT_EPS -> if (dx > 0f) Direction.EAST else Direction.WEST
        abs(ay - 1f) <= UNIT_EPS && ax <= UNIT_EPS && az <= UNIT_EPS -> if (dy > 0f) Direction.UP else Direction.DOWN
        abs(az - 1f) <= UNIT_EPS && ax <= UNIT_EPS && ay <= UNIT_EPS -> if (dz > 0f) Direction.SOUTH else Direction.NORTH
        else -> null
    }
}

private fun isReliefEdgeOpen(
    region: BlockAndTintGetter,
    origin: BlockPos,
    cells: QuadCells,
    faceDir: Direction,
    edgeDir: Direction,
    pos: BlockPos.MutableBlockPos,
): Boolean {
    val bx = cells.bx + edgeDir.stepX
    val by = cells.by + edgeDir.stepY
    val bz = cells.bz + edgeDir.stepZ
    if (bx !in -1..16 || by !in -1..16 || bz !in -1..16) return false
    pos.set(origin.x + bx, origin.y + by, origin.z + bz)
    return region.getBlockState(pos).isAir && !occludes(region.getBlockState(pos.move(faceDir)))
}

private fun occludes(state: BlockState): Boolean =
    !state.isAir && state.canOcclude() && !state.occlusionShape.isEmpty
