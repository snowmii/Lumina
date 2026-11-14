package me.snowmii.lumina.engine.geometry

data class CanonicalCapture(
    val epoch: Long = GeometryStore.epoch(),
    val sourceRevision: Long = Long.MIN_VALUE,
) {
    companion object {
        val EMPTY = CanonicalCapture(Long.MIN_VALUE)
    }
}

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
