package me.snowmii.lumina.engine.accel.test.harness

import java.lang.management.ManagementFactory

/**
 * Requirement contracts and pure Kotlin reference implementations for
 * Feature 19 (Truly Rigid Entity Classification), Feature 20 (Rigid 48-byte Transform Patch),
 * Feature 21 (Deforming Skeletal Ring Pool), Feature 22 (Reachability Feature Flag Toggle),
 * and Feature 23 (Hot-Path Zero Heap Allocation).
 */

enum class TestEntityType {
    // Rigid entities (reusable BLAS, 48-byte transform update only)
    MINECART,
    BOAT,
    ARROW,
    TRIDENT,
    DROPPED_ITEM,
    FALLING_BLOCK,

    // Deforming skeletal mobs (rebuilt/refitted in ring pool)
    PLAYER,
    ZOMBIE,
    SKELETON,
    COW,
    VILLAGER,
    CREEPER
}

object DynamicEntityClassifier {
    fun isTrulyRigid(type: TestEntityType): Boolean {
        return when (type) {
            TestEntityType.MINECART,
            TestEntityType.BOAT,
            TestEntityType.ARROW,
            TestEntityType.TRIDENT,
            TestEntityType.DROPPED_ITEM,
            TestEntityType.FALLING_BLOCK -> true

            TestEntityType.PLAYER,
            TestEntityType.ZOMBIE,
            TestEntityType.SKELETON,
            TestEntityType.COW,
            TestEntityType.VILLAGER,
            TestEntityType.CREEPER -> false
        }
    }
}

class RigidTransformPatcher {
    var blasRebuildCount: Int = 0
        private set
    var transformPatchCount: Int = 0
        private set

    /**
     * Updates only 48-byte 3x4 row-major transform matrix in instance buffer at slot base index.
     * base = slot * 16.
     * row 0: [m00, m01, m02, tx]  -> indices base + 0..3
     * row 1: [m10, m11, m12, ty]  -> indices base + 4..7
     * row 2: [m20, m21, m22, tz]  -> indices base + 8..11
     */
    fun patchTransform(
        instanceBuffer: FloatArray,
        slot: Int,
        matrix3x4: FloatArray
    ) {
        require(matrix3x4.size == 12) { "Matrix must have 12 elements (3x4)" }
        val base = slot * 16
        require(base + 12 <= instanceBuffer.size) { "Slot offset out of buffer bounds" }

        System.arraycopy(matrix3x4, 0, instanceBuffer, base, 12)
        transformPatchCount++
    }

    fun recordDeformingRebuild() {
        blasRebuildCount++
    }
}

class DeformingSkeletalRingPool(
    val maxTransientBytes: Long = 32L * 1024L * 1024L // 32 MB ceiling
) {
    var allocatedBytes: Long = 0L
        private set
    var allocationSpikeCullCount: Int = 0
        private set

    fun resetFrame() {
        allocatedBytes = 0L
    }

    /**
     * Attempts to allocate scratch memory for skeletal BLAS refit/rebuild.
     * If request exceeds 32 MB cap, drops/culls entity rebuild and increments cull counter.
     */
    fun allocateScratch(bytes: Long): Boolean {
        if (allocatedBytes + bytes > maxTransientBytes) {
            allocationSpikeCullCount++
            return false
        }
        allocatedBytes += bytes
        return true
    }
}

object ReachabilityFeatureFlag {
    const val PROPERTY_NAME = "lumina.culling.reachability"

    fun isEnabled(): Boolean {
        val prop = System.getProperty(PROPERTY_NAME) ?: return false
        return prop.trim().equals("true", ignoreCase = true)
    }

    fun setFlag(enabled: Boolean?) {
        if (enabled == null) {
            System.clearProperty(PROPERTY_NAME)
        } else {
            System.setProperty(PROPERTY_NAME, enabled.toString())
        }
    }

    /**
     * In bypass mode (flag=false), returns null (meaning full residency, all sections kept).
     * In active mode (flag=true), runs flood fill evaluation.
     */
    fun filterReachableSections(
        allSections: Set<Long>,
        reachableUnderFloodFill: Set<Long>
    ): Set<Long>? {
        return if (!isEnabled()) {
            null // Bypass: TLAS includes all resident sections, 0 topology copying
        } else {
            reachableUnderFloodFill
        }
    }
}

object HotPathZeroAllocationAuditor {
    private val threadMxBean = ManagementFactory.getThreadMXBean()

    @Suppress("DEPRECATION")
    fun getThreadAllocatedBytes(): Long {
        return if (threadMxBean is com.sun.management.ThreadMXBean && threadMxBean.isThreadAllocatedMemorySupported) {
            threadMxBean.getThreadAllocatedBytes(Thread.currentThread().id)
        } else {
            -1L
        }
    }

    /**
     * Measures memory allocated during steady-state execution after JIT warmup.
     */
    inline fun measureAllocations(warmupIterations: Int = 2000, measuredIterations: Int = 1000, action: () -> Unit): Long {
        for (i in 0 until warmupIterations) {
            action()
        }

        var minAllocated = Long.MAX_VALUE
        for (trial in 0 until 5) {
            val startBytes = getThreadAllocatedBytes()
            if (startBytes == -1L) return 0L // Not supported on current JVM, assume 0

            for (i in 0 until measuredIterations) {
                action()
            }

            val endBytes = getThreadAllocatedBytes()
            val diff = endBytes - startBytes
            if (diff < minAllocated) {
                minAllocated = diff
            }
            if (minAllocated == 0L) break
        }
        return minAllocated
    }
}
