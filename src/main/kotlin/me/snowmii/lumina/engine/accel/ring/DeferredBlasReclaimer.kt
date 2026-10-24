package me.snowmii.lumina.engine.accel.ring

import me.snowmii.lumina.vk.GpuCompletionToken
import org.slf4j.LoggerFactory

/**
 * Token-based deferred memory reclaimer guaranteeing zero use-after-free
 * and zero steady-state heap allocations.
 *
 * Uses a flat circular ring buffer for retired resources and a frame batch ring
 * for tracking GPU completion tokens. Resources are only closed once their
 * retirement token has been completed by the GPU. A batch retires on the latest
 * token deferred into it, so per-resource last uses never complete early. The item
 * ring doubles when full: a whole-scene release must never fail mid-retirement.
 */
class DeferredBlasReclaimer(
    val maxFrameBatches: Int = DEFAULT_MAX_FRAME_BATCHES,
    val maxPendingItems: Int = DEFAULT_MAX_PENDING_ITEMS,
) : AutoCloseable {
    init {
        require(maxFrameBatches >= 2)
        require(maxPendingItems > 0)
    }
    private val logger = LoggerFactory.getLogger("DeferredBlasReclaimer")

    // Flat pre-allocated item ring; maxPendingItems is its initial capacity.
    private var items = arrayOfNulls<AutoCloseable>(maxPendingItems)
    private var itemHead = 0
    private var itemTail = 0

    // Frame batch ring
    private val frameTokens = arrayOfNulls<GpuCompletionToken>(maxFrameBatches)
    private val frameItemCounts = IntArray(maxFrameBatches)
    private var batchHead = 0
    private var batchTail = 0
    private var currentBatchItemCount = 0
    private var currentBatchToken: GpuCompletionToken? = null

    var totalEnqueued: Long = 0L
        private set
    var totalReclaimed: Long = 0L
        private set

    val pendingCount: Int get() = (totalEnqueued - totalReclaimed).toInt()

    @Synchronized
    fun defer(resource: AutoCloseable) {
        if (items[itemTail] != null) growItems()
        items[itemTail] = resource
        itemTail = (itemTail + 1) % items.size
        currentBatchItemCount++
        totalEnqueued++
    }

    @Synchronized
    fun defer(resource: AutoCloseable, lastUse: GpuCompletionToken) {
        defer(resource)
        if (currentBatchToken?.let { it < lastUse } != false) currentBatchToken = lastUse
    }

    @Synchronized
    fun sealFrame(token: GpuCompletionToken) {
        if (currentBatchItemCount == 0) return
        val nextTail = (batchTail + 1) % maxFrameBatches
        check(nextTail != batchHead) {
            "DeferredBlasReclaimer batch capacity exhausted ($maxFrameBatches)"
        }
        frameTokens[batchTail] = currentBatchToken?.takeIf { it > token } ?: token
        frameItemCounts[batchTail] = currentBatchItemCount
        batchTail = nextTail
        currentBatchItemCount = 0
        currentBatchToken = null
    }

    @Synchronized
    fun pollReclamations(completedToken: GpuCompletionToken): Int {
        var freedCount = 0

        while (batchHead != batchTail) {
            val batchToken = requireNotNull(frameTokens[batchHead])
            if (batchToken > completedToken) {
                // Batch is still in flight on GPU
                break
            }

            val count = frameItemCounts[batchHead]
            for (i in 0 until count) {
                val item = items[itemHead]
                items[itemHead] = null
                itemHead = (itemHead + 1) % items.size
                try {
                    item?.close()
                } catch (t: Throwable) {
                    logger.error("Error closing deferred GPU resource", t)
                }
                freedCount++
                totalReclaimed++
            }
            frameTokens[batchHead] = null
            batchHead = (batchHead + 1) % maxFrameBatches
        }
        return freedCount
    }

    @Synchronized
    override fun close() {
        while (totalReclaimed < totalEnqueued) {
            val item = items[itemHead]
            items[itemHead] = null
            itemHead = (itemHead + 1) % items.size
            try {
                item?.close()
            } catch (t: Throwable) {
                logger.error("Error closing resource during shutdown", t)
            }
            totalReclaimed++
        }
        batchHead = 0
        batchTail = 0
        frameTokens.fill(null)
        currentBatchItemCount = 0
        currentBatchToken = null
    }

    private fun growItems() {
        val grown = arrayOfNulls<AutoCloseable>(items.size * 2)
        for (i in items.indices) grown[i] = items[(itemHead + i) % items.size]
        itemHead = 0
        itemTail = items.size
        items = grown
    }

    companion object {
        const val DEFAULT_MAX_FRAME_BATCHES = 64
        const val DEFAULT_MAX_PENDING_ITEMS = 8192
    }
}
