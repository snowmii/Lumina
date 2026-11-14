package me.snowmii.lumina.engine.accel.test.harness

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln

data class AnchorShift(
    val deltaX: Float,
    val deltaY: Float,
    val deltaZ: Float,
    val newVersion: Long
)

class StationaryWorldAnchor(
    var anchorX: Long = 0L,
    var anchorY: Long = 0L,
    var anchorZ: Long = 0L,
    var version: Long = 1L
) {
    companion object {
        const val REANCHOR_DISTANCE_THRESHOLD = 2048.0
        const val SECTION_GRID_SIZE = 16L

        fun snapToSectionGrid(coord: Double): Long {
            return (floor(coord / SECTION_GRID_SIZE.toDouble()) * SECTION_GRID_SIZE.toDouble()).toLong()
        }
    }

    fun shouldReanchor(camX: Double, camY: Double, camZ: Double): Boolean {
        val dx = abs(camX - anchorX.toDouble())
        val dy = abs(camY - anchorY.toDouble())
        val dz = abs(camZ - anchorZ.toDouble())
        val maxDist = maxOf(dx, dy, dz)
        return maxDist > REANCHOR_DISTANCE_THRESHOLD
    }

    fun reanchor(camX: Double, camY: Double, camZ: Double): AnchorShift {
        val newX = snapToSectionGrid(camX)
        val newY = snapToSectionGrid(camY)
        val newZ = snapToSectionGrid(camZ)

        val deltaX = (newX - anchorX).toFloat()
        val deltaY = (newY - anchorY).toFloat()
        val deltaZ = (newZ - anchorZ).toFloat()

        anchorX = newX
        anchorY = newY
        anchorZ = newZ
        version++

        return AnchorShift(deltaX, deltaY, deltaZ, version)
    }
}

object AnchorCoordinateContract {
    fun calculateFp32Precision(coordinate: Double): Double {
        val absX = abs(coordinate)
        if (absX < 1e-7) return 1.0 / (1 shl 23).toDouble()
        val exponent = floor(ln(absX) / ln(2.0)).toInt()
        val power = exponent - 23
        return Math.pow(2.0, power.toDouble())
    }

    fun computeRayGenOrigin(
        camWorldX: Double,
        camWorldY: Double,
        camWorldZ: Double,
        anchor: StationaryWorldAnchor
    ): DoubleArray {
        return doubleArrayOf(
            camWorldX - anchor.anchorX.toDouble(),
            camWorldY - anchor.anchorY.toDouble(),
            camWorldZ - anchor.anchorZ.toDouble()
        )
    }

    fun computeRayGenOrigin(
        camWorldX: Double,
        camWorldY: Double,
        camWorldZ: Double,
        anchor: StationaryWorldAnchor,
        out: DoubleArray
    ) {
        require(out.size >= 3) { "out array must have at least 3 elements" }
        out[0] = camWorldX - anchor.anchorX.toDouble()
        out[1] = camWorldY - anchor.anchorY.toDouble()
        out[2] = camWorldZ - anchor.anchorZ.toDouble()
    }

    fun computeCameraAnchorOffset(
        camWorldX: Double,
        camWorldY: Double,
        camWorldZ: Double,
        anchor: StationaryWorldAnchor
    ): FloatArray {
        return floatArrayOf(
            (camWorldX - anchor.anchorX.toDouble()).toFloat(),
            (camWorldY - anchor.anchorY.toDouble()).toFloat(),
            (camWorldZ - anchor.anchorZ.toDouble()).toFloat()
        )
    }

    fun computeDynamicEntityOrigin(
        entityWorldX: Double,
        entityWorldY: Double,
        entityWorldZ: Double,
        anchor: StationaryWorldAnchor
    ): FloatArray {
        return floatArrayOf(
            (entityWorldX - anchor.anchorX.toDouble()).toFloat(),
            (entityWorldY - anchor.anchorY.toDouble()).toFloat(),
            (entityWorldZ - anchor.anchorZ.toDouble()).toFloat()
        )
    }

    fun adjustTemporalReprojectionMatrix(
        prevViewProjRowMajor: FloatArray,
        shift: AnchorShift
    ): FloatArray {
        require(prevViewProjRowMajor.size == 16) { "Matrix must be 16 floats (4x4)" }
        val adjusted = prevViewProjRowMajor.copyOf()
        for (row in 0 until 4) {
            val idx = row * 4
            val m0 = prevViewProjRowMajor[idx + 0]
            val m1 = prevViewProjRowMajor[idx + 1]
            val m2 = prevViewProjRowMajor[idx + 2]
            val m3 = prevViewProjRowMajor[idx + 3]
            adjusted[idx + 3] = m0 * shift.deltaX + m1 * shift.deltaY + m2 * shift.deltaZ + m3
        }
        return adjusted
    }
}

object ComputeShiftKernelSimulator {
    fun dispatchShiftInstances(
        instances: FloatArray,
        instanceCount: Int,
        deltaX: Float,
        deltaY: Float,
        deltaZ: Float
    ) {
        val totalInstances = minOf(instanceCount, instances.size / 16)
        for (idx in 0 until totalInstances) {
            val base = idx * 16
            instances[base + 3] -= deltaX
            instances[base + 7] -= deltaY
            instances[base + 11] -= deltaZ
        }
    }
}

object VulkanPipelineBarrier2Validator {
    const val VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT = 0x00000800L
    const val VK_ACCESS_2_SHADER_WRITE_BIT = 0x00000002L
    const val VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR = 0x02000000L
    const val VK_ACCESS_2_SHADER_READ_BIT = 0x00000020L
    const val VK_ACCESS_2_ACCELERATION_STRUCTURE_READ_BIT_KHR = 0x00200000L

    data class BarrierParams(
        val srcStageMask: Long,
        val srcAccessMask: Long,
        val dstStageMask: Long,
        val dstAccessMask: Long,
        val bufferOffset: Long,
        val bufferSize: Long
    )

    fun validateShiftToAsBuildBarrier(params: BarrierParams): Boolean {
        val validSrcStage = (params.srcStageMask and VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT) != 0L
        val validSrcAccess = (params.srcAccessMask and VK_ACCESS_2_SHADER_WRITE_BIT) != 0L
        val validDstStage = (params.dstStageMask and VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR) != 0L
        val validDstAccess = (params.dstAccessMask and (VK_ACCESS_2_SHADER_READ_BIT or VK_ACCESS_2_ACCELERATION_STRUCTURE_READ_BIT_KHR)) != 0L
        val validBuffer = params.bufferSize > 0 && params.bufferOffset >= 0
        return validSrcStage && validSrcAccess && validDstStage && validDstAccess && validBuffer
    }
}
