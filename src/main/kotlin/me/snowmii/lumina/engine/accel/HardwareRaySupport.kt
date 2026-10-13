package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.Lumina
import net.minecraft.world.phys.AABB
import org.slf4j.LoggerFactory

/** Shared Vulkan availability and final giver/taker status. */
object HardwareRaySupport {
    @JvmField @Volatile var contextReady: Boolean = false
    @JvmField @Volatile var enabled: Boolean = false
    @Volatile private var disabledAfterFailure = false
    @Volatile private var failureReason: String? = null

    @Volatile
    var lastGiverTakerHardware: Boolean = false
        internal set

    fun available(): Boolean = enabled && contextReady && !disabledAfterFailure

    fun refreshEnabled() {
        enabled = Lumina.wantsHardwareRays()
        if (enabled) {
            disabledAfterFailure = false
            failureReason = null
        } else {
            lastGiverTakerHardware = false
        }
    }

    fun disableAfterFailure(reason: String) {
        if (disabledAfterFailure) return
        disabledAfterFailure = true
        failureReason = reason
        LoggerFactory.getLogger("lumina-hwrt").warn(
            "Disabling hardware giver/taker GI for this session: {}", reason,
        )
    }

    /** One-line F3 status for final hardware GI. */
    fun debugLine(): String {
        if (!Lumina.wantsHardwareRays()) return "Lumina RT: disabled"
        if (!contextReady) return "Lumina RT: giver/taker waiting for Vulkan"
        if (disabledAfterFailure) return "Lumina RT: giver/taker disabled (${failureReason ?: "error"})"
        return "Lumina RT: giver/taker=${if (lastGiverTakerHardware) "HW" else "unavailable"}"
    }
}

/** Capture ownership, vertex origin, and world-space triangle bounds of one BLAS instance. */
data class AccelDebugBlas(
    /** The primary capture section provides the origin for [triangleVertices]. */
    val minBlockX: Int,
    val minBlockY: Int,
    val minBlockZ: Int,
    val maxBlockX: Int,
    val maxBlockY: Int,
    val maxBlockZ: Int,
    val triangleCount: Int,
    /** Group-local triangle vertices, packed as 9 floats per triangle. */
    val triangleVertices: FloatArray = FloatArray(0),
    /** Tight triangle bounds; section bounds are the fallback when vertices are unavailable. */
    val geometryBounds: AABB = AABB(
        minBlockX.toDouble(), minBlockY.toDouble(), minBlockZ.toDouble(),
        maxBlockX.toDouble(), maxBlockY.toDouble(), maxBlockZ.toDouble(),
    ),
    /** Exact capture owners; several split BLASes can share the same section. */
    val sourceSections: Set<Long> = emptySet(),
)

/** Snapshot of the live HW acceleration structures for debug rendering. */
data class AccelDebugSnapshot(
    val ready: Boolean,
    val tlasInstanceCount: Int,
    val cameraSectionMinX: Int,
    val cameraSectionMinY: Int,
    val cameraSectionMinZ: Int,
    val blases: List<AccelDebugBlas>,
)
