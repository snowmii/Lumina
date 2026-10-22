package me.snowmii.lumina.engine.accel.ring

import me.snowmii.lumina.vk.GpuCompletionToken
import org.slf4j.LoggerFactory

/**
 * Token-based deferred memory reclaimer guaranteeing zero use-after-free
 * and zero steady-state heap allocations.
 *
 * Uses a flat circular ring buffer for retired resources and a frame batch ring
 * for tracking GPU completion tokens. Resources are only closed once their
 * retirement token has been completed by the GPU.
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

    // Flat pre-allocated item ring
    private val items = arrayOfNulls<AutoCloseable>(maxPendingItems)
    private var itemHead = 0
    private var itemTail = 0

    // Frame batch ring
    private val frameTokens = arrayOfNulls<GpuCompletionToken>(maxFrameBatches)
    private val frameItemCounts = IntArray(maxFrameBatches)
    private var batchHead = 0
    private var batchTail = 0
    private var currentBatchItemCount = 0

    var totalEnqueued: Long = 0L
        private set
    var totalReclaimed: Long = 0L
        private set

    val pendingCount: Int get() = (totalEnqueued - totalReclaimed).toInt()

    @Synchronized
    fun defer(resource: AutoCloseable) {
        check(items[itemTail] == null) {
            "DeferredBlasReclaimer item capacity exhausted ($maxPendingItems)"
        }
        items[itemTail] = resource
        itemTail = (itemTail + 1) % maxPendingItems
        currentBatchItemCount++
        totalEnqueued++
    }

    @Synchronized
    fun defer(resource: AutoCloseable, token: GpuCompletionToken) {
        defer(resource)
        sealFrame(token)
    }

    @Synchronized
    fun sealFrame(token: GpuCompletionToken) {
        if (currentBatchItemCount == 0) return
        val nextTail = (batchTail + 1) % maxFrameBatches
        check(nextTail != batchHead) {
            "DeferredBlasReclaimer batch capacity exhausted ($maxFrameBatches)"
        }
        frameTokens[batchTail] = token
        frameItemCounts[batchTail] = currentBatchItemCount
        batchTail = nextTail
        currentBatchItemCount = 0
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
                itemHead = (itemHead + 1) % maxPendingItems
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
            itemHead = (itemHead + 1) % maxPendingItems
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
    }

    companion object {
        const val DEFAULT_MAX_FRAME_BATCHES = 64
        const val DEFAULT_MAX_PENDING_ITEMS = 8192
    }
}
