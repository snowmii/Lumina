package me.snowmii.lumina.engine.accel.test.harness

import kotlin.math.abs
import kotlin.math.max

data class PreparedBlasCandidate(
    val sectionKey: Long,
    val triangleCount: Int,
    val stagingBytes: Int,
    val isCameraFacingUrgent: Boolean = false,
    val blasAddress: Long = 0x1000L + sectionKey
) {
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
    val maxQueueDelayNanos: Long = 200_000_000L
) {
    var admissionDebtWorkUnits: Int = 0
        private set

    fun admit(
        candidates: List<PreparedBlasCandidate>,
        frameTimeDeficitNanos: Long
    ): List<PreparedBlasCandidate> {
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

    fun scanPerimeterShell(camX: Int, camZ: Int, radius: Int): Set<SectionCoord> {
        if (radius <= 0) return setOf(SectionCoord(camX, camZ))
        val shell = LinkedHashSet<SectionCoord>()
        for (dx in -radius..radius) {
            shell.add(SectionCoord(camX + dx, camZ - radius))
            shell.add(SectionCoord(camX + dx, camZ + radius))
        }
        for (dz in -radius + 1 until radius) {
            shell.add(SectionCoord(camX - radius, camZ + dz))
            shell.add(SectionCoord(camX + radius, camZ + dz))
        }
        return shell
    }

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
    fun patchSlot(
        registry: LogicalSceneRegistry,
        sectionKey: Long,
        newBlasAddress: Long,
        reclaimer: DeferredBlasReclaimer,
        token: GpuCompletionToken
    ): Int {
        val slot = registry.getSlot(sectionKey)
        if (slot == -1) {
            return registry.register(sectionKey, newBlasAddress, 0)
        }
        val oldRecord = registry.getRecord(slot)
        if (oldRecord != null && oldRecord.blasAddress != 0L && oldRecord.blasAddress != newBlasAddress) {
            reclaimer.defer(oldRecord.blasAddress, token, slot)
        }
        registry.register(sectionKey, newBlasAddress, oldRecord?.geometryBase ?: 0)
        return slot
    }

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
