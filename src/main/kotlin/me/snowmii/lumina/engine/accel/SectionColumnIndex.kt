package me.snowmii.lumina.engine.accel

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.core.SectionPos
import kotlin.math.abs

/** Publication-lock owned union of captured sections and started captures, indexed by horizontal column. */
internal class SectionColumnIndex {
    private val columns = Long2ObjectOpenHashMap<LongOpenHashSet>()

    fun add(key: Long) {
        val column = SectionPos.asLong(SectionPos.x(key), 0, SectionPos.z(key))
        val sections = columns.get(column) ?: LongOpenHashSet().also { columns.put(column, it) }
        sections.add(key)
    }

    fun evict(cameraX: Int, cameraZ: Int, radius: Int, remove: (Long) -> Unit) {
        val entries = columns.long2ObjectEntrySet().fastIterator()
        while (entries.hasNext()) {
            val entry = entries.next()
            if (abs(SectionPos.x(entry.longKey) - cameraX) <= radius &&
                abs(SectionPos.z(entry.longKey) - cameraZ) <= radius) continue
            val sections = entry.value.iterator()
            while (sections.hasNext()) remove(sections.nextLong())
            entries.remove()
        }
    }

    fun clear() = columns.clear()
}
