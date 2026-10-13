package me.snowmii.lumina.engine.geometry

import kotlin.math.abs

/** Bounded render-thread cache. Geometry changes rebuild even for a nominally rigid renderer. */
internal class RigidGeometryCache(
    private val maxEntries: Int = 64,
    private val maxBytes: Long = 8L * 1024 * 1024,
) {
    internal data class Entry(val key: Long, val revision: Int, val triangles: PackedTriangles)

    private val entries = LinkedHashMap<Any, Entry>(16, 0.75f, true)
    private var epoch = Long.MIN_VALUE
    private var nextKey = Long.MIN_VALUE
    private var nextRevision = 0
    private var bytes = 0L

    fun resolve(key: Any, builder: PackedTrianglesBuilder, currentEpoch: Long, positionTolerance: Float = 0.0001f): Entry {
        resetEpoch(currentEpoch)
        val previous = entries[key]
        if (previous != null && builder.matches(previous.triangles, positionTolerance)) return previous
        return store(key, builder.buildHw(), previous)
    }

    fun resolve(key: Any, triangles: PackedTriangles, currentEpoch: Long, positionTolerance: Float = 0.0001f): Entry {
        resetEpoch(currentEpoch)
        val previous = entries[key]
        if (previous != null && sameGeometry(previous.triangles, triangles, positionTolerance)) return previous
        return store(key, triangles, previous)
    }

    private fun resetEpoch(currentEpoch: Long) {
        if (epoch == currentEpoch) return
        clear()
        epoch = currentEpoch
    }

    private fun store(key: Any, triangles: PackedTriangles, previous: Entry?): Entry {
        val entry = Entry(previous?.key ?: nextKey++, ++nextRevision, triangles)
        if (previous != null) bytes -= sizeBytes(previous.triangles)
        entries[key] = entry
        bytes += sizeBytes(triangles)
        val iterator = entries.entries.iterator()
        while ((entries.size > maxEntries || bytes > maxBytes) && iterator.hasNext()) {
            bytes -= sizeBytes(iterator.next().value.triangles)
            iterator.remove()
        }
        return entry
    }

    fun clear() {
        entries.clear()
        bytes = 0L
    }

    private fun sizeBytes(triangles: PackedTriangles): Long =
        (triangles.posUvLight.size.toLong() + triangles.meta.size) * 4L

    private fun sameGeometry(a: PackedTriangles, b: PackedTriangles, positionTolerance: Float): Boolean {
        if (a.count != b.count || !a.meta.contentEquals(b.meta)) return false
        for (index in a.posUvLight.indices) {
            val first = a.posUvLight[index]
            val second = b.posUvLight[index]
            // Inverting the camera-relative pose introduces float roundoff. Only positions
            // tolerate <0.1mm; material attributes must match exactly to retain old records.
            if (index % PackedTriangles.FLOATS_PER_TRI < 9) {
                if (!first.isFinite() || !second.isFinite() || abs(first - second) > positionTolerance) return false
            } else if (first != second) return false
        }
        return true
    }
}
