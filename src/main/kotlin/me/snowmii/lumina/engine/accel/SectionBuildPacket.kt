package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.gi.SectionLights
import me.snowmii.lumina.engine.material.opacity.OpacityMicromapData
import net.minecraft.client.renderer.chunk.VisibilitySet
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos

private const val DIRECTION_COUNT = 6
internal const val ALL_FACES_VISIBLE: Long = (1L shl (DIRECTION_COUNT * DIRECTION_COUNT)) - 1L

internal fun packVisibilitySet(set: VisibilitySet): Long {
    var mask = 0L
    val dirs = Direction.entries
    for (from in dirs) {
        val base = from.ordinal * DIRECTION_COUNT
        for (to in dirs) {
            if (set.visibilityBetween(from, to)) mask = mask or (1L shl (base + to.ordinal))
        }
    }
    return mask
}

internal fun hasAnyVisibilityTo(mask: Long, face: Direction): Boolean {
    val target = face.ordinal
    for (from in 0 until DIRECTION_COUNT) {
        if ((mask and (1L shl (from * DIRECTION_COUNT + target))) != 0L) return true
    }
    return false
}

internal data class BlasSizing(val scratchBytes: Long, val storageBytes: Long, val micromapStorageBytes: Long = 0L) {
    companion object {
        val EMPTY = BlasSizing(0L, 0L)
    }
}

internal class SectionBuildPacket(
    val key: Long,
    val attrs: IntArray,
    val prepared: PreparedBlas,
    val sizing: BlasSizing,
    val opacity: OpacityMicromapData,
    val lights: SectionLights,
    val glass: Boolean = false,
    val visibilityMask: Long = ALL_FACES_VISIBLE,
) {
    val sectionX: Int get() = SectionPos.x(key)
    val sectionY: Int get() = SectionPos.y(key)
    val sectionZ: Int get() = SectionPos.z(key)
    val empty: Boolean get() = prepared.triangleCount == 0
}
