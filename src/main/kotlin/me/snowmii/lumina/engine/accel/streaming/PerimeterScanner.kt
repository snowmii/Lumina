package me.snowmii.lumina.engine.accel.streaming

import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet
import net.minecraft.core.SectionPos
import kotlin.math.abs

/** Visits just the entering strips for a one-column step, without duplicate diagonal corners. */
internal inline fun scanEnteringColumns(
    previousX: Int, previousZ: Int, cameraX: Int, cameraZ: Int, radius: Int,
    visit: (Int, Int) -> Unit,
) {
    require(radius >= 0)
    val dx = cameraX - previousX
    val dz = cameraZ - previousZ
    require(abs(dx) <= 1 && abs(dz) <= 1)
    if (dx != 0) {
        val x = cameraX + if (dx > 0) radius else -radius
        for (z in cameraZ - radius..cameraZ + radius) visit(x, z)
    }
    if (dz != 0) {
        val z = cameraZ + if (dz > 0) radius else -radius
        for (x in cameraX - radius..cameraX + radius) {
            if (dx != 0 && x == cameraX + if (dx > 0) radius else -radius) continue
            visit(x, z)
        }
    }
}

/** Retains unfinished entering work, but removes leaving strips so continuous flight cannot grow the queue. */
internal class EnteringColumnScan {
    private val pending = LongLinkedOpenHashSet()
    val isEmpty: Boolean get() = pending.isEmpty()

    fun move(previousX: Int, previousZ: Int, cameraX: Int, cameraZ: Int, radius: Int) {
        scanEnteringColumns(cameraX, cameraZ, previousX, previousZ, radius) { x, z ->
            pending.remove(SectionPos.asLong(x, 0, z))
        }
        scanEnteringColumns(previousX, previousZ, cameraX, cameraZ, radius) { x, z ->
            pending.add(SectionPos.asLong(x, 0, z))
        }
    }

    fun drain(maxColumns: Int, visit: (Int, Int) -> Unit) {
        repeat(minOf(maxColumns, pending.size)) {
            val key = pending.removeFirstLong()
            visit(SectionPos.x(key), SectionPos.z(key))
        }
    }

    fun clear() = pending.clear()
}

/** A radial rescan resumes across frames after world entry, teleport, or radius changes. */
internal class RadialColumnScan {
    private var centerX = 0
    private var centerZ = 0
    private var radius = -1
    private var ring = 0
    private var cursor = 0

    fun reset(x: Int, z: Int, radius: Int) {
        centerX = x
        centerZ = z
        this.radius = radius
        ring = 0
        cursor = 0
    }

    fun clear() { radius = -1 }

    fun drain(maxColumns: Int, visit: (Int, Int) -> Unit) {
        var remaining = maxColumns
        while (remaining > 0 && ring <= radius) {
            if (ring == 0) {
                visit(centerX, centerZ)
                ring = 1
            } else {
                val edge = 2 * ring
                val side = cursor / edge
                val offset = cursor % edge
                val x = when (side) { 0 -> -ring + offset; 1 -> ring; 2 -> ring - offset; else -> -ring }
                val z = when (side) { 0 -> -ring; 1 -> -ring + offset; 2 -> ring; else -> ring - offset }
                visit(centerX + x, centerZ + z)
                cursor++
                if (cursor == 8 * ring) { ring++; cursor = 0 }
            }
            remaining--
        }
    }
}
