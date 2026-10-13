package me.snowmii.lumina.engine.accel.test.tier1

import me.snowmii.lumina.engine.accel.test.harness.*
import kotlin.test.*

class Tier1AnchorTest {

    // --- Feature 7: Stationary World Anchor Invariance (5 tests) ---

    @Test
    fun f7_anchorRemainsInvariantDuringNormalWalking() {
        val anchor = StationaryWorldAnchor(anchorX = 0L, anchorY = 64L, anchorZ = 0L, version = 1L)
        // Walking from (0, 64, 0) to (15, 64, 15)
        assertFalse(anchor.shouldReanchor(15.0, 64.0, 15.0))
        assertEquals(0L, anchor.anchorX)
        assertEquals(64L, anchor.anchorY)
        assertEquals(0L, anchor.anchorZ)
        assertEquals(1L, anchor.version)
    }

    @Test
    fun f7_anchorRemainsInvariantCrossing16BlockSectionBoundary() {
        val anchor = StationaryWorldAnchor(anchorX = 0L, anchorY = 0L, anchorZ = 0L, version = 1L)
        // Crossing from X=15.9 to X=16.1 (into next section)
        assertFalse(anchor.shouldReanchor(15.9, 0.0, 0.0))
        assertFalse(anchor.shouldReanchor(16.1, 0.0, 0.0))
        assertFalse(anchor.shouldReanchor(32.0, 0.0, 0.0))
        assertEquals(1L, anchor.version, "Crossing 16-block section boundaries must not trigger re-anchoring")
    }

    @Test
    fun f7_anchorRemainsInvariantAt2000Meters() {
        val anchor = StationaryWorldAnchor(anchorX = 0L, anchorY = 0L, anchorZ = 0L, version = 1L)
        assertFalse(anchor.shouldReanchor(2000.0, 100.0, 2000.0))
        assertEquals(1L, anchor.version)
    }

    @Test
    fun f7_reanchorTriggeredWhenExceeding2048Meters() {
        val anchor = StationaryWorldAnchor(anchorX = 0L, anchorY = 0L, anchorZ = 0L, version = 1L)
        assertTrue(anchor.shouldReanchor(2048.1, 0.0, 0.0))
        assertTrue(anchor.shouldReanchor(0.0, 2049.0, 0.0))
        assertTrue(anchor.shouldReanchor(0.0, 0.0, -2048.5))
    }

    @Test
    fun f7_reanchorSnapsTo16BlockSectionGrid() {
        val anchor = StationaryWorldAnchor(anchorX = 0L, anchorY = 0L, anchorZ = 0L, version = 1L)
        val shift = anchor.reanchor(2105.7, 68.3, -2053.2)
        assertEquals(2105L - (2105L % 16L), anchor.anchorX)
        assertEquals(0, (anchor.anchorX % 16L).toInt())
        assertEquals(0, (anchor.anchorY % 16L).toInt())
        assertEquals(0, (anchor.anchorZ % 16L).toInt())
        assertEquals(shift.newVersion, anchor.version)
    }

    // --- Feature 8: Monotonic AnchorVersion (5 tests) ---

    @Test
    fun f8_versionIncrementsMonotonicallyOnReanchor() {
        val anchor = StationaryWorldAnchor(version = 10L)
        val s1 = anchor.reanchor(3000.0, 0.0, 0.0)
        assertEquals(11L, s1.newVersion)
        assertEquals(11L, anchor.version)

        val s2 = anchor.reanchor(6000.0, 0.0, 0.0)
        assertEquals(12L, s2.newVersion)
        assertEquals(12L, anchor.version)
    }

    @Test
    fun f8_versionDoesNotChangeWhenNotReanchored() {
        val anchor = StationaryWorldAnchor(version = 42L)
        anchor.shouldReanchor(500.0, 50.0, 500.0)
        assertEquals(42L, anchor.version)
    }

    @Test
    fun f8_multipleSubsystemsObserveIdenticalVersion() {
        val anchor = StationaryWorldAnchor(version = 5L)
        val versionCam = anchor.version
        val versionRayGen = anchor.version
        val versionEntities = anchor.version
        assertEquals(versionCam, versionRayGen)
        assertEquals(versionCam, versionEntities)
    }

    @Test
    fun f8_reanchorReturnsDeltaAndNewVersionConsistently() {
        val anchor = StationaryWorldAnchor(anchorX = 0L, anchorY = 0L, anchorZ = 0L, version = 1L)
        val shift = anchor.reanchor(2560.0, 0.0, 0.0)
        assertEquals(2560.0f, shift.deltaX)
        assertEquals(0.0f, shift.deltaY)
        assertEquals(0.0f, shift.deltaZ)
        assertEquals(2L, shift.newVersion)
    }

    @Test
    fun f8_negativeCoordinatesMaintainMonotonicVersionIncrement() {
        val anchor = StationaryWorldAnchor(version = 100L)
        val shift = anchor.reanchor(-4096.0, -128.0, -4096.0)
        assertEquals(101L, shift.newVersion)
        assertEquals(101L, anchor.version)
    }

    // --- Feature 9: Unified RayGen & Camera Contract (5 tests) ---

    @Test
    fun f9_rayGenOriginIsRelativeOffsetFromAnchor() {
        val anchor = StationaryWorldAnchor(anchorX = 160L, anchorY = 64L, anchorZ = 320L)
        val camWorldX = 175.5
        val camWorldY = 65.2
        val camWorldZ = 328.8
        val rayGenOrigin = AnchorCoordinateContract.computeRayGenOrigin(camWorldX, camWorldY, camWorldZ, anchor)

        assertEquals(15.5, rayGenOrigin[0], 1e-5)
        assertEquals(1.2, rayGenOrigin[1], 1e-5)
        assertEquals(8.8, rayGenOrigin[2], 1e-5)
    }

    @Test
    fun f9_cameraAnchorOffsetMatchesAnchorRelativeOrigin() {
        val anchor = StationaryWorldAnchor(anchorX = 1000L, anchorY = 100L, anchorZ = 500L)
        val offset = AnchorCoordinateContract.computeCameraAnchorOffset(1020.0, 105.0, 490.0, anchor)
        assertEquals(20.0f, offset[0])
        assertEquals(5.0f, offset[1])
        assertEquals(-10.0f, offset[2])
    }

    @Test
    fun f9_fp32PrecisionAt2048MetersIsSubMillimeter() {
        // At X=2048m, precision should be strictly < 0.25 mm (0.00025 m)
        val precision2048 = AnchorCoordinateContract.calculateFp32Precision(2048.0)
        assertTrue(precision2048 < 0.00025, "FP32 precision at 2048m must be < 0.25 mm (was $precision2048 m)")
    }

    @Test
    fun f9_fp32PrecisionAt1024MetersIsSubMillimeter() {
        // At X=1024m, precision should be strictly < 0.13 mm (0.00013 m)
        val precision1024 = AnchorCoordinateContract.calculateFp32Precision(1024.0)
        assertTrue(precision1024 < 0.00013, "FP32 precision at 1024m must be < 0.13 mm (was $precision1024 m)")
    }

    @Test
    fun f9_rayGenOriginContinuityAcrossSectionBoundaries() {
        val anchor = StationaryWorldAnchor(anchorX = 0L, anchorY = 0L, anchorZ = 0L)
        val originBefore = AnchorCoordinateContract.computeRayGenOrigin(15.99, 10.0, 0.0, anchor)
        val originAfter = AnchorCoordinateContract.computeRayGenOrigin(16.01, 10.0, 0.0, anchor)
        assertEquals(0.02, originAfter[0] - originBefore[0], 1e-4, "RayGen origin must vary continuously without jumps")
    }

    // --- Feature 10: Dynamic Entity Anchor Sync (5 tests) ---

    @Test
    fun f10_dynamicEntityOriginCalculatedRelativeToAnchor() {
        val anchor = StationaryWorldAnchor(anchorX = 256L, anchorY = 64L, anchorZ = 512L)
        val entityWorldX = 270.0
        val entityWorldY = 66.0
        val entityWorldZ = 510.0
        val localOrigin = AnchorCoordinateContract.computeDynamicEntityOrigin(entityWorldX, entityWorldY, entityWorldZ, anchor)

        assertEquals(14.0f, localOrigin[0])
        assertEquals(2.0f, localOrigin[1])
        assertEquals(-2.0f, localOrigin[2])
    }

    @Test
    fun f10_movingEntityUpdatesLocalOffsetConsistently() {
        val anchor = StationaryWorldAnchor(anchorX = 0L, anchorY = 0L, anchorZ = 0L)
        val t0 = AnchorCoordinateContract.computeDynamicEntityOrigin(10.0, 0.0, 0.0, anchor)
        val t1 = AnchorCoordinateContract.computeDynamicEntityOrigin(15.0, 0.0, 0.0, anchor)
        assertEquals(5.0f, t1[0] - t0[0])
    }

    @Test
    fun f10_dynamicEntityOriginPreservedAcrossStaticAnchor() {
        val anchor = StationaryWorldAnchor(anchorX = 100L, anchorY = 100L, anchorZ = 100L)
        val pos1 = AnchorCoordinateContract.computeDynamicEntityOrigin(150.0, 150.0, 150.0, anchor)
        val pos2 = AnchorCoordinateContract.computeDynamicEntityOrigin(150.0, 150.0, 150.0, anchor)
        assertEquals(pos1[0], pos2[0])
        assertEquals(pos1[1], pos2[1])
        assertEquals(pos1[2], pos2[2])
    }

    @Test
    fun f10_multipleEntitiesShareSameAnchorReference() {
        val anchor = StationaryWorldAnchor(anchorX = 500L, anchorY = 50L, anchorZ = 500L)
        val minecart = AnchorCoordinateContract.computeDynamicEntityOrigin(510.0, 50.0, 500.0, anchor)
        val arrow = AnchorCoordinateContract.computeDynamicEntityOrigin(520.0, 60.0, 505.0, anchor)
        assertEquals(10.0f, minecart[0])
        assertEquals(20.0f, arrow[0])
    }

    @Test
    fun f10_negativeWorldCoordinatesMappedCorrectlyToAnchor() {
        val anchor = StationaryWorldAnchor(anchorX = -100L, anchorY = -50L, anchorZ = -200L)
        val entity = AnchorCoordinateContract.computeDynamicEntityOrigin(-90.0, -45.0, -210.0, anchor)
        assertEquals(10.0f, entity[0])
        assertEquals(5.0f, entity[1])
        assertEquals(-10.0f, entity[2])
    }

    // --- Feature 11: Temporal Reprojection History Shift (5 tests) ---

    @Test
    fun f11_identityMatrixShiftedByDeltaTranslatesColumn3() {
        // Identity matrix in row-major
        val identity = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
        val shift = AnchorShift(deltaX = 2048f, deltaY = 0f, deltaZ = -1024f, newVersion = 2L)
        val adjusted = AnchorCoordinateContract.adjustTemporalReprojectionMatrix(identity, shift)

        // Column 3 for rows 0, 1, 2, 3
        assertEquals(2048f, adjusted[3])  // row 0, col 3
        assertEquals(0f, adjusted[7])     // row 1, col 3
        assertEquals(-1024f, adjusted[11])// row 2, col 3
        assertEquals(1f, adjusted[15])    // row 3, col 3
    }

    @Test
    fun f11_zeroDeltaProducesUnchangedReprojectionMatrix() {
        val matrix = floatArrayOf(
            2f, 0f, 0f, 5f,
            0f, 3f, 0f, 6f,
            0f, 0f, 4f, 7f,
            0f, 0f, 0f, 1f
        )
        val zeroShift = AnchorShift(deltaX = 0f, deltaY = 0f, deltaZ = 0f, newVersion = 2L)
        val adjusted = AnchorCoordinateContract.adjustTemporalReprojectionMatrix(matrix, zeroShift)
        assertContentEquals(matrix, adjusted)
    }

    @Test
    fun f11_reprojectionPreservesOrientationCoefficients() {
        val matrix = floatArrayOf(
            0.866f, -0.5f, 0f, 10f,
            0.5f, 0.866f, 0f, 20f,
            0f, 0f, 1f, 30f,
            0f, 0f, 0f, 1f
        )
        val shift = AnchorShift(deltaX = 100f, deltaY = 200f, deltaZ = 300f, newVersion = 2L)
        val adjusted = AnchorCoordinateContract.adjustTemporalReprojectionMatrix(matrix, shift)

        // Orientation parts unchanged
        assertEquals(0.866f, adjusted[0])
        assertEquals(-0.5f, adjusted[1])
        assertEquals(0.5f, adjusted[4])
        assertEquals(0.866f, adjusted[5])
    }

    @Test
    fun f11_successiveAnchorShiftsAccumulateConsistently() {
        val identity = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
        val s1 = AnchorShift(100f, 0f, 0f, 2L)
        val s2 = AnchorShift(200f, 0f, 0f, 3L)

        val m1 = AnchorCoordinateContract.adjustTemporalReprojectionMatrix(identity, s1)
        val m2 = AnchorCoordinateContract.adjustTemporalReprojectionMatrix(m1, s2)
        assertEquals(300f, m2[3])
    }

    @Test
    fun f11_throwsOnNon16FloatMatrix() {
        val badMatrix = FloatArray(9)
        val shift = AnchorShift(1f, 2f, 3f, 2L)
        assertFailsWith<IllegalArgumentException> {
            AnchorCoordinateContract.adjustTemporalReprojectionMatrix(badMatrix, shift)
        }
    }

    // --- Feature 12: Compute Re-Anchoring Kernel (5 tests) ---

    @Test
    fun f12_computeKernelShiftsInstanceTranslationsInPlace() {
        val instances = FloatArray(16) // 1 instance
        // row 0: tx at index 3
        instances[3] = 2048.0f
        // row 1: ty at index 7
        instances[7] = 64.0f
        // row 2: tz at index 11
        instances[11] = 1024.0f

        ComputeShiftKernelSimulator.dispatchShiftInstances(
            instances = instances,
            instanceCount = 1,
            deltaX = 2048.0f,
            deltaY = 0.0f,
            deltaZ = 512.0f
        )

        assertEquals(0.0f, instances[3], 1e-4f)
        assertEquals(64.0f, instances[7], 1e-4f)
        assertEquals(512.0f, instances[11], 1e-4f)
    }

    @Test
    fun f12_computeKernelLeavesRotationAndDescriptorsUntouched() {
        val instances = FloatArray(16)
        // Set rotation components
        instances[0] = 1.0f
        instances[5] = 1.0f
        instances[10] = 1.0f
        // Set customIndex/mask at 12 and blas address at 14, 15
        instances[12] = Float.fromBits(0x00FF0042)
        instances[14] = Float.fromBits(0x1234)
        instances[15] = Float.fromBits(0x5678)

        ComputeShiftKernelSimulator.dispatchShiftInstances(instances, 1, 100f, 200f, 300f)

        assertEquals(1.0f, instances[0])
        assertEquals(1.0f, instances[5])
        assertEquals(1.0f, instances[10])
        assertEquals(Float.fromBits(0x00FF0042), instances[12])
        assertEquals(Float.fromBits(0x1234), instances[14])
        assertEquals(Float.fromBits(0x5678), instances[15])
    }

    @Test
    fun f12_kernelProcessesAllInstancesUpToCount() {
        val instances = FloatArray(16 * 5)
        for (i in 0 until 5) {
            instances[i * 16 + 3] = 100.0f * (i + 1)
        }

        ComputeShiftKernelSimulator.dispatchShiftInstances(instances, 5, 50.0f, 0f, 0f)

        for (i in 0 until 5) {
            val expected = (100.0f * (i + 1)) - 50.0f
            assertEquals(expected, instances[i * 16 + 3])
        }
    }

    @Test
    fun f12_kernelZeroDeltaLeavesInstancesUnmodified() {
        val instances = FloatArray(32) { (it + 1).toFloat() }
        val copy = instances.copyOf()
        ComputeShiftKernelSimulator.dispatchShiftInstances(instances, 2, 0f, 0f, 0f)
        assertContentEquals(copy, instances)
    }

    @Test
    fun f12_instanceCountExceedingBufferSafelyClamped() {
        val instances = FloatArray(16) // Only 1 instance
        instances[3] = 10.0f
        // Request 100 instances
        ComputeShiftKernelSimulator.dispatchShiftInstances(instances, 100, 5.0f, 0f, 0f)
        assertEquals(5.0f, instances[3])
    }

    // --- Feature 13: Vulkan 1.3 Pipeline Barrier 2 (5 tests) ---

    @Test
    fun f13_validPipelineBarrier2ParametersPass() {
        val params = VulkanPipelineBarrier2Validator.BarrierParams(
            srcStageMask = VulkanPipelineBarrier2Validator.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            srcAccessMask = VulkanPipelineBarrier2Validator.VK_ACCESS_2_SHADER_WRITE_BIT,
            dstStageMask = VulkanPipelineBarrier2Validator.VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
            dstAccessMask = VulkanPipelineBarrier2Validator.VK_ACCESS_2_SHADER_READ_BIT,
            bufferOffset = 0L,
            bufferSize = 8192L * 64L
        )
        assertTrue(VulkanPipelineBarrier2Validator.validateShiftToAsBuildBarrier(params))
    }

    @Test
    fun f13_missingComputeSrcStageFailsValidation() {
        val params = VulkanPipelineBarrier2Validator.BarrierParams(
            srcStageMask = 0x00000001L, // Wrong stage (e.g. TOP_OF_PIPE)
            srcAccessMask = VulkanPipelineBarrier2Validator.VK_ACCESS_2_SHADER_WRITE_BIT,
            dstStageMask = VulkanPipelineBarrier2Validator.VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
            dstAccessMask = VulkanPipelineBarrier2Validator.VK_ACCESS_2_SHADER_READ_BIT,
            bufferOffset = 0L,
            bufferSize = 1024L
        )
        assertFalse(VulkanPipelineBarrier2Validator.validateShiftToAsBuildBarrier(params))
    }

    @Test
    fun f13_missingShaderWriteSrcAccessFailsValidation() {
        val params = VulkanPipelineBarrier2Validator.BarrierParams(
            srcStageMask = VulkanPipelineBarrier2Validator.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            srcAccessMask = 0x00000001L, // Read bit instead of Write
            dstStageMask = VulkanPipelineBarrier2Validator.VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
            dstAccessMask = VulkanPipelineBarrier2Validator.VK_ACCESS_2_SHADER_READ_BIT,
            bufferOffset = 0L,
            bufferSize = 1024L
        )
        assertFalse(VulkanPipelineBarrier2Validator.validateShiftToAsBuildBarrier(params))
    }

    @Test
    fun f13_missingAsBuildDstStageFailsValidation() {
        val params = VulkanPipelineBarrier2Validator.BarrierParams(
            srcStageMask = VulkanPipelineBarrier2Validator.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            srcAccessMask = VulkanPipelineBarrier2Validator.VK_ACCESS_2_SHADER_WRITE_BIT,
            dstStageMask = 0x00000080L, // Fragment shader instead of AS BUILD
            dstAccessMask = VulkanPipelineBarrier2Validator.VK_ACCESS_2_SHADER_READ_BIT,
            bufferOffset = 0L,
            bufferSize = 1024L
        )
        assertFalse(VulkanPipelineBarrier2Validator.validateShiftToAsBuildBarrier(params))
    }

    @Test
    fun f13_supportsBothShaderReadAndAsReadAccess() {
        val params = VulkanPipelineBarrier2Validator.BarrierParams(
            srcStageMask = VulkanPipelineBarrier2Validator.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            srcAccessMask = VulkanPipelineBarrier2Validator.VK_ACCESS_2_SHADER_WRITE_BIT,
            dstStageMask = VulkanPipelineBarrier2Validator.VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
            dstAccessMask = VulkanPipelineBarrier2Validator.VK_ACCESS_2_ACCELERATION_STRUCTURE_READ_BIT_KHR,
            bufferOffset = 0L,
            bufferSize = 2048L
        )
        assertTrue(VulkanPipelineBarrier2Validator.validateShiftToAsBuildBarrier(params))
    }
}
