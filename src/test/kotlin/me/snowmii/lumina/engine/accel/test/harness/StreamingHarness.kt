package me.snowmii.lumina.engine.accel.test.harness

import kotlin.math.abs
import kotlin.math.max

/**
 * Requirement contracts and pure Kotlin reference implementations for
 * Feature 14 (Horizon Chunk Cost Accounting), Feature 15 (Work/Debt Budgeted Scheduler),
 * Feature 16 (Perimeter Shell Scanning), Feature 17 (Atomic Block Update Batching),
 * and Feature 18 (In-Place Block Slot Patching).
 */

data class PreparedBlasCandidate(
    val sectionKey: Long,
    val triangleCount: Int,
    val stagingBytes: Int,
    val isCameraFacingUrgent: Boolean = false,
    val blasAddress: Long = 0x1000L + sectionKey
) {
    /**
     * Cost formula: Cost(S) = c_base + c_tri * Triangles(S) + c_byte * StagingBytes(S)
     * c_base = 100
     * c_tri = 1.0
     * c_byte = 0.01 (1 unit per 100 bytes)
     */
    fun computeWorkCost(): Int {
        val baseCost = 100
        val triCost = triangleCount
        val byteCost = (stagingBytes * 0.01).toInt()
        return baseCost + triCost + byteCost
    }
}

class WorkBudgetedStreamingScheduler(
    val maxWorkUnitsPerFrame: Int = 10_000,
    val maxUrgentSectionsPerFrame: Int = 3,
    val maxQueueDelayNanos: Long = 200_000_000L // 200 ms latency ceiling
) {
    var admissionDebtWorkUnits: Int = 0
        private set

    fun admit(
        candidates: List<PreparedBlasCandidate>,
        frameTimeDeficitNanos: Long
    ): List<PreparedBlasCandidate> {
        // Dynamic allowance: throttle by half if previous frame incurred deficit
        val allowance = if (frameTimeDeficitNanos > 0) {
            max(2_000, maxWorkUnitsPerFrame / 2)
        } else {
            maxWorkUnitsPerFrame
        }

        var accumulated = 0
        var urgentCount = 0
        val admitted = mutableListOf<PreparedBlasCandidate>()

        for (item in candidates) {
            val cost = item.computeWorkCost()
            if (accumulated + cost > allowance && admitted.isNotEmpty()) {
                break
            }
            if (item.isCameraFacingUrgent) {
                if (urgentCount >= maxUrgentSectionsPerFrame && admitted.isNotEmpty()) {
                    continue
                }
                urgentCount++
            }
            admitted.add(item)
            accumulated += cost
        }

        admissionDebtWorkUnits = if (accumulated > allowance) accumulated - allowance else 0
        return admitted
    }
}

object PerimeterScanner {
    data class SectionCoord(val x: Int, val z: Int)

    fun isSmallMovement(stepX: Int, stepZ: Int): Boolean {
        return max(abs(stepX), abs(stepZ)) <= 1
    }

    /**
     * Evaluates O(R) boundary chunks on the outer perimeter shell of radius R:
     * Shell(R) = { (x, z) in Z^2 : max(|x - camX|, |z - camZ|) == R }
     * Size is 8 * R for R > 0, or 1 for R = 0.
     */
    fun scanPerimeterShell(camX: Int, camZ: Int, radius: Int): Set<SectionCoord> {
        if (radius <= 0) return setOf(SectionCoord(camX, camZ))
        val shell = LinkedHashSet<SectionCoord>()
        for (dx in -radius..radius) {
            shell.add(SectionCoord(camX + dx, camZ - radius)) // top edge
            shell.add(SectionCoord(camX + dx, camZ + radius)) // bottom edge
        }
        for (dz in -radius + 1 until radius) {
            shell.add(SectionCoord(camX - radius, camZ + dz)) // left edge
            shell.add(SectionCoord(camX + radius, camZ + dz)) // right edge
        }
        return shell
    }

    /**
     * Radial scan fallback for movements > 1 section step.
     * Evaluates concentric rings from ringStart to ringStart + ringCount - 1.
     */
    fun scanConcentricRings(camX: Int, camZ: Int, ringStart: Int, ringCount: Int): List<SectionCoord> {
        val result = mutableListOf<SectionCoord>()
        for (r in ringStart until (ringStart + ringCount)) {
            result.addAll(scanPerimeterShell(camX, camZ, r))
        }
        return result
    }
}

data class BlockUpdateBatch(
    val targetSectionKey: Long,
    val neighborSectionKeys: List<Long>,
    val targetBlas: PreparedBlasCandidate,
    val neighborBlases: List<PreparedBlasCandidate>,
    val publicationToken: Long
) {
    init {
        require(neighborSectionKeys.size <= 3) { "A block update affects at most 3 boundary neighbors" }
        require(neighborSectionKeys.size == neighborBlases.size) { "Neighbor keys and blases must match" }
    }

    val allSectionKeys: List<Long> get() = listOf(targetSectionKey) + neighborSectionKeys
    val allBlases: List<PreparedBlasCandidate> get() = listOf(targetBlas) + neighborBlases
}

object InPlaceSlotPatcher {
    /**
     * Patches existing logical slot in-place:
     * Retains persistent slot ID, replaces BLAS address, and queues old BLAS for deferred reclamation.
     */
    fun patchSlot(
        registry: LogicalSceneRegistry,
        sectionKey: Long,
        newBlasAddress: Long,
        reclaimer: DeferredBlasReclaimer,
        token: GpuCompletionToken
    ): Int {
        val slot = registry.getSlot(sectionKey)
        if (slot == -1) {
            // New allocation if not present
            return registry.register(sectionKey, newBlasAddress, 0)
        }
        val oldRecord = registry.getRecord(slot)
        if (oldRecord != null && oldRecord.blasAddress != 0L && oldRecord.blasAddress != newBlasAddress) {
            reclaimer.defer(oldRecord.blasAddress, token, slot)
        }
        registry.register(sectionKey, newBlasAddress, oldRecord?.geometryBase ?: 0)
        return slot
    }

    /**
     * Atomically patches all sections in a BlockUpdateBatch into the registry.
     */
    fun patchBatch(
        registry: LogicalSceneRegistry,
        batch: BlockUpdateBatch,
        reclaimer: DeferredBlasReclaimer,
        token: GpuCompletionToken
    ): List<Int> {
        val patchedSlots = mutableListOf<Int>()
        for (candidate in batch.allBlases) {
            val slot = patchSlot(registry, candidate.sectionKey, candidate.blasAddress, reclaimer, token)
            patchedSlots.add(slot)
        }
        return patchedSlots
    }
}
