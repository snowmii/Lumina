package me.snowmii.lumina.engine.geometry

import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import java.util.concurrent.atomic.AtomicLong

object GeometryCapture {
    private data class State(val epoch: Long, val sourceRevision: Long)

    private val active = ThreadLocal<State?>()
    private val nextSourceRevision = AtomicLong()

    @JvmStatic
    fun reserveRevision(): Long = nextSourceRevision.incrementAndGet()

    @JvmStatic
    fun beginMeshCapture(): Long {
        return beginMeshCapture(reserveRevision())
    }

    @JvmStatic
    fun beginMeshCapture(revision: Long): Long {
        active.set(State(GeometryStore.epoch(), revision))
        return revision
    }

    @JvmStatic
    fun finish(): CanonicalCapture {
        val state = active.get() ?: return CanonicalCapture.EMPTY
        active.remove()
        return CanonicalCapture(
            state.epoch,
            state.sourceRevision,
        )
    }
}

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
