package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.Lumina
import me.snowmii.lumina.engine.gi.HardwarePathTracer
import net.minecraft.world.phys.AABB
import org.slf4j.LoggerFactory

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

    fun debugLine(): String {
        if (!Lumina.wantsHardwareRays()) return "Lumina RT: disabled"
        if (!contextReady) return "Lumina RT: waiting for Vulkan"
        if (disabledAfterFailure) return "Lumina RT: disabled (${failureReason ?: "error"})"
        val tracer = if (HardwarePathTracer.megakernel) "mega" else "wave"
        return "Lumina RT: ${if (lastGiverTakerHardware) "HW ($tracer)" else "unavailable"}"
    }
}

data class AccelDebugBlas(
    val minBlockX: Int,
    val minBlockY: Int,
    val minBlockZ: Int,
    val maxBlockX: Int,
    val maxBlockY: Int,
    val maxBlockZ: Int,
    val triangleCount: Int,
    val triangleVertices: FloatArray = FloatArray(0),
    val proxy: Boolean = false,
    val geometryBounds: AABB = AABB(
        minBlockX.toDouble(), minBlockY.toDouble(), minBlockZ.toDouble(),
        maxBlockX.toDouble(), maxBlockY.toDouble(), maxBlockZ.toDouble(),
    ),
)

data class AccelDebugSnapshot(
    val ready: Boolean,
    val tlasInstanceCount: Int,
    val cameraSectionMinX: Int,
    val cameraSectionMinY: Int,
    val cameraSectionMinZ: Int,
    val blases: List<AccelDebugBlas>,
)
