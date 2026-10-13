package me.snowmii.lumina.engine.accel

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap
import net.minecraft.core.SectionPos

internal fun symmetrizeConnectivity(conn: Long): Long {
    var result = conn and FULL_FACE_CONNECTIVITY
    for (f in 0 until 6) {
        for (g in f + 1 until 6) {
            val fg = (result ushr (f * 6 + g)) and 1L
            val gf = (result ushr (g * 6 + f)) and 1L
            if ((fg or gf) != 0L) {
                result = result or (1L shl (f * 6 + g)) or (1L shl (g * 6 + f))
            }
        }
    }
    return result
}

/** Published face connectivity. Mutated and read only under HardwareRayScene.publicationLock. */
internal class SectionConnectivityIndex {
    private val byKey = Long2LongOpenHashMap().apply { defaultReturnValue(FULL_FACE_CONNECTIVITY) }
    private var minX = 1
    private var maxX = 0
    private var minZ = 1
    private var maxZ = 0

    /** Advances only for changes inside the focused domain box. */
    var relevantVersion = 0L
        private set

    fun connectivity(key: Long): Long = byKey.get(key)

    fun put(key: Long, connectivity: Long) {
        val value = symmetrizeConnectivity(connectivity)
        val prev = if (value == FULL_FACE_CONNECTIVITY) {
            byKey.remove(key)
        } else {
            byKey.put(key, value)
        }
        if (prev != value) {
            touch(key)
        }
    }

    fun remove(key: Long) {
        if (byKey.remove(key) != FULL_FACE_CONNECTIVITY) {
            touch(key)
        }
    }

    fun focus(domain: LoadedSectionDomain) {
        minX = domain.minX
        maxX = domain.minX + domain.width - 1
        minZ = domain.minZ
        maxZ = domain.minZ + domain.width - 1
    }

    fun clear() {
        byKey.clear()
        relevantVersion++
    }

    private fun touch(key: Long) {
        val x = SectionPos.x(key)
        val z = SectionPos.z(key)
        if (x in minX..maxX && z in minZ..maxZ) {
            relevantVersion++
        }
    }
}
