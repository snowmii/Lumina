package me.snowmii.lumina.engine.accel.streaming

import net.minecraft.core.SectionPos

/** A single block can alter faces in one neighbor per boundary axis. */
internal fun blockEditSections(x: Int, y: Int, z: Int): List<Long> {
    val sx = x shr 4
    val sy = y shr 4
    val sz = z shr 4
    val sections = ArrayList<Long>(4)
    sections += SectionPos.asLong(sx, sy, sz)
    when (x and 15) {
        0 -> sections += SectionPos.asLong(sx - 1, sy, sz)
        15 -> sections += SectionPos.asLong(sx + 1, sy, sz)
    }
    when (y and 15) {
        0 -> sections += SectionPos.asLong(sx, sy - 1, sz)
        15 -> sections += SectionPos.asLong(sx, sy + 1, sz)
    }
    when (z and 15) {
        0 -> sections += SectionPos.asLong(sx, sy, sz - 1)
        15 -> sections += SectionPos.asLong(sx, sy, sz + 1)
    }
    return sections
}
