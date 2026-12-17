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
    region: BlockAndTintGetter, origin: BlockPos, vertices: FloatArray, uvs: FloatArray,
    cells: QuadCells, quadState: BlockState?, reliefMode: ReliefMode, sprites: ReliefSpriteTable, pos: BlockPos.MutableBlockPos,
): Int {
    if (reliefMode == ReliefMode.OFF || quadState == null || !quadState.canOcclude() || !Block.isShapeFullBlock(quadState.occlusionShape)) return 0
    val u0 = uvs[0]; val v0 = uvs[1]; val u1 = uvs[2]; val v1 = uvs[3]
    val u2 = uvs[4]; val v2 = uvs[5]; val u3 = uvs[6]; val v3 = uvs[7]
    val sprite = sprites.lookupFullSprite(minOf(u0, u1, u2, u3), minOf(v0, v1, v2, v3), maxOf(u0, u1, u2, u3), maxOf(v0, v1, v2, v3)) ?: return 0
    if (sprite.width <= 0 || sprite.width != sprite.height) return 0
    val mode = when (reliefMode) {
        ReliefMode.OFF -> return 0
        ReliefMode.AUTO -> sprite.mode
        ReliefMode.SHARP -> TriangleRecord.RELIEF_MODE_SHARP
        ReliefMode.SMOOTH -> TriangleRecord.RELIEF_MODE_SMOOTH
    }
    if (mode == TriangleRecord.RELIEF_MODE_NONE) return 0
    if (abs((u0 + u2) - (u1 + u3)) > 1e-4f || abs((v0 + v2) - (v1 + v3)) > 1e-4f) return 0
    for (a in 0..2) if (abs((vertices[a] + vertices[6 + a]) - (vertices[3 + a] + vertices[9 + a])) > UNIT_EPS) return 0
    val d1 = unitCardinal(vertices[3] - vertices[0], vertices[4] - vertices[1], vertices[5] - vertices[2]) ?: return 0
    val d3 = unitCardinal(vertices[9] - vertices[0], vertices[10] - vertices[1], vertices[11] - vertices[2]) ?: return 0
    if (d1.axis == d3.axis) return 0
    val faceDir = unitCardinal(
        (d1.stepY * d3.stepZ - d1.stepZ * d3.stepY).toFloat(),
        (d1.stepZ * d3.stepX - d1.stepX * d3.stepZ).toFloat(),
        (d1.stepX * d3.stepY - d1.stepY * d3.stepX).toFloat(),
    ) ?: return 0
    val localFace = when (faceDir.axis) {
        Direction.Axis.X -> (vertices[0] + vertices[3] + vertices[6] + vertices[9]) * 0.25f - cells.bx
        Direction.Axis.Y -> (vertices[1] + vertices[4] + vertices[7] + vertices[10]) * 0.25f - cells.by
        Direction.Axis.Z -> (vertices[2] + vertices[5] + vertices[8] + vertices[11]) * 0.25f - cells.bz
    }
    if (abs(localFace - (if (faceDir.axisDirection == Direction.AxisDirection.POSITIVE) 1f else 0f)) > UNIT_EPS) return 0
    val du1 = u1 - u0; val dv1 = v1 - v0; val du3 = u3 - u0; val dv3 = v3 - v0
    val uDir: Direction; val vDir: Direction
    when {
        abs(dv1) <= UV_EPS && abs(du3) <= UV_EPS && abs(du1) > UV_EPS && abs(dv3) > UV_EPS -> {
            uDir = if (du1 > 0f) d1 else d1.opposite; vDir = if (dv3 > 0f) d3 else d3.opposite
        }
        abs(du1) <= UV_EPS && abs(dv3) <= UV_EPS && abs(dv1) > UV_EPS && abs(du3) > UV_EPS -> {
            uDir = if (du3 > 0f) d3 else d3.opposite; vDir = if (dv1 > 0f) d1 else d1.opposite
        }
        else -> return 0
    }
    fun open(edgeDir: Direction): Boolean {
        val bx = cells.bx + edgeDir.stepX; val by = cells.by + edgeDir.stepY; val bz = cells.bz + edgeDir.stepZ
        if (bx !in -1..16 || by !in -1..16 || bz !in -1..16) return false
        pos.set(origin.x + bx, origin.y + by, origin.z + bz)
        if (occludes(region.getBlockState(pos))) return false
        return !occludes(region.getBlockState(pos.move(faceDir)))
    }
    var flags = mode shl TriangleRecord.RELIEF_MODE_SHIFT
    if (open(uDir.opposite)) flags = flags or TriangleRecord.FLAG_RELIEF_OPEN_NEG_U
    if (open(uDir)) flags = flags or TriangleRecord.FLAG_RELIEF_OPEN_POS_U
    if (open(vDir.opposite)) flags = flags or TriangleRecord.FLAG_RELIEF_OPEN_NEG_V
    if (open(vDir)) flags = flags or TriangleRecord.FLAG_RELIEF_OPEN_POS_V
    return flags
}

private fun unitCardinal(dx: Float, dy: Float, dz: Float): Direction? {
    val ax = abs(dx); val ay = abs(dy); val az = abs(dz)
    return when {
        abs(ax - 1f) <= UNIT_EPS && ay <= UNIT_EPS && az <= UNIT_EPS -> if (dx > 0f) Direction.EAST else Direction.WEST
        abs(ay - 1f) <= UNIT_EPS && ax <= UNIT_EPS && az <= UNIT_EPS -> if (dy > 0f) Direction.UP else Direction.DOWN
        abs(az - 1f) <= UNIT_EPS && ax <= UNIT_EPS && ay <= UNIT_EPS -> if (dz > 0f) Direction.SOUTH else Direction.NORTH
        else -> null
    }
}

private fun occludes(state: BlockState): Boolean = state.canOcclude() && !state.occlusionShape.isEmpty
