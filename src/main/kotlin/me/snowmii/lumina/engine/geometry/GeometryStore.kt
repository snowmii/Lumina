package me.snowmii.lumina.engine.geometry

/** Source revision metadata retained across capture publication. */
data class SectionGeometry(val revision: Int = 0) {
    companion object { val EMPTY = SectionGeometry() }
}

data class CanonicalCapture(
    val geometry: SectionGeometry,
    val triangles: Set<TriangleKey>,
    /** GeometryStore epoch observed when compiler capture began. */
    val epoch: Long = GeometryStore.epoch(),
    /** Monotonic token assigned when section compilation starts; rejects late old results. */
    val sourceRevision: Long = Long.MIN_VALUE,
) {
    companion object {
        val EMPTY = CanonicalCapture(SectionGeometry.EMPTY, emptySet(), Long.MIN_VALUE)
    }
}

/** Epoch boundary for asynchronously captured direct geometry; no canonical mesh storage. */
object GeometryStore {
    private var epoch = 0L

    @Synchronized
    fun epoch(): Long = epoch

    @Synchronized
    fun clear() { epoch++ }

    @Synchronized
    fun <T> withCurrentEpoch(captureEpoch: Long, block: () -> T): T? =
        if (captureEpoch == epoch) block() else null
}
