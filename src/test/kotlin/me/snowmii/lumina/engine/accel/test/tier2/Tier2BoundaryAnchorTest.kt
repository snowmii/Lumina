package me.snowmii.lumina.engine.accel.test.tier2

import me.snowmii.lumina.engine.accel.test.harness.*
import kotlin.test.*

class Tier2BoundaryAnchorTest {

    // --- Feature 7 Boundaries (5 tests) ---

    @Test
    fun f7_bva_distanceExactly2048MetersDoesNotReanchor() {
        val anchor = StationaryWorldAnchor(0L, 0L, 0L, 1L)
        assertFalse(anchor.shouldReanchor(2048.0, 0.0, 0.0), "Exactly 2048m must not trigger re-anchor (strict > 2048)")
        assertFalse(anchor.shouldReanchor(0.0, 2048.0, 0.0))
        assertFalse(anchor.shouldReanchor(0.0, 0.0, 2048.0))
    }

    @Test
    fun f7_bva_distanceJustAbove2048MetersTriggersReanchor() {
        val anchor = StationaryWorldAnchor(0L, 0L, 0L, 1L)
        assertTrue(anchor.shouldReanchor(2048.0001, 0.0, 0.0))
        assertTrue(anchor.shouldReanchor(0.0, 2048.0001, 0.0))
        assertTrue(anchor.shouldReanchor(0.0, 0.0, 2048.0001))
    }

    @Test
    fun f7_bva_negativeDistanceBoundaries() {
        val anchor = StationaryWorldAnchor(0L, 0L, 0L, 1L)
        assertFalse(anchor.shouldReanchor(-2048.0, 0.0, 0.0))
        assertTrue(anchor.shouldReanchor(-2048.0001, 0.0, 0.0))
    }

    @Test
    fun f7_bva_sectionGridSnappingNegativeCoordinates() {
        // -1.0 snaps to -16L
        assertEquals(-16L, StationaryWorldAnchor.snapToSectionGrid(-1.0))
        assertEquals(-16L, StationaryWorldAnchor.snapToSectionGrid(-15.9))
        assertEquals(-16L, StationaryWorldAnchor.snapToSectionGrid(-16.0))
        assertEquals(-32L, StationaryWorldAnchor.snapToSectionGrid(-16.1))
    }

    @Test
    fun f7_bva_sectionGridSnappingPositiveCoordinates() {
        assertEquals(0L, StationaryWorldAnchor.snapToSectionGrid(0.0))
        assertEquals(0L, StationaryWorldAnchor.snapToSectionGrid(15.9))
        assertEquals(16L, StationaryWorldAnchor.snapToSectionGrid(16.0))
        assertEquals(16L, StationaryWorldAnchor.snapToSectionGrid(31.9))
    }

    // --- Feature 8 Boundaries (5 tests) ---

    @Test
    fun f8_bva_reanchorWithZeroSpatialDisplacementIncrementsVersion() {
        val anchor = StationaryWorldAnchor(16L, 16L, 16L, version = 1L)
        val shift = anchor.reanchor(16.0, 16.0, 16.0)
        assertEquals(2L, shift.newVersion)
        assertEquals(0f, shift.deltaX)
        assertEquals(0f, shift.deltaY)
        assertEquals(0f, shift.deltaZ)
    }

    @Test
    fun f8_bva_largeStartingVersionHandlesIncrementCleanly() {
        val largeVersion = 1_000_000_000L
        val anchor = StationaryWorldAnchor(version = largeVersion)
        val shift = anchor.reanchor(2500.0, 0.0, 0.0)
        assertEquals(largeVersion + 1L, shift.newVersion)
    }

    @Test
    fun f8_bva_rapidSuccessiveReanchorsMonotonicallyIncrement() {
        val anchor = StationaryWorldAnchor(version = 1L)
        for (i in 1..100) {
            val shift = anchor.reanchor(2100.0 * i, 0.0, 0.0)
            assertEquals(1L + i, shift.newVersion)
            assertEquals(1L + i, anchor.version)
        }
    }

    @Test
    fun f8_bva_queryShouldReanchorNeverMutatesVersion() {
        val anchor = StationaryWorldAnchor(version = 7L)
        for (i in 0 until 50) {
            anchor.shouldReanchor(100.0, 200.0, 300.0)
            anchor.shouldReanchor(3000.0, 3000.0, 3000.0)
        }
        assertEquals(7L, anchor.version)
    }

    @Test
    fun f8_bva_multiAxesSimultaneousShift() {
        val anchor = StationaryWorldAnchor(0L, 0L, 0L, 10L)
        val shift = anchor.reanchor(2050.0, 2050.0, 2050.0)
        assertEquals(11L, shift.newVersion)
        assertTrue(shift.deltaX > 2000f)
        assertTrue(shift.deltaY > 2000f)
        assertTrue(shift.deltaZ > 2000f)
    }

    // --- Feature 9 Boundaries (5 tests) ---

    @Test
    fun f9_bva_precisionAt4096MetersIsSubHalfMillimeter() {
        // At 4096m, precision should be strictly < 0.49 mm (0.00049 m)
        val prec = AnchorCoordinateContract.calculateFp32Precision(4096.0)
        assertTrue(prec < 0.00049, "FP32 precision at 4096m must be < 0.49 mm (was $prec m)")
    }

    @Test
    fun f9_bva_precisionAtOriginIsMinimumEpsilon() {
        val prec = AnchorCoordinateContract.calculateFp32Precision(0.0)
        assertTrue(prec > 0.0 && prec < 1e-6)
    }

    @Test
    fun f9_bva_cameraExactlyAtAnchorProducesZeroOffset() {
        val anchor = StationaryWorldAnchor(256L, 64L, 128L)
        val origin = AnchorCoordinateContract.computeRayGenOrigin(256.0, 64.0, 128.0, anchor)
        assertEquals(0.0, origin[0])
        assertEquals(0.0, origin[1])
        assertEquals(0.0, origin[2])
    }

    @Test
    fun f9_bva_cameraAtNegativeSubSectionCoordinates() {
        val anchor = StationaryWorldAnchor(0L, 0L, 0L)
        val origin = AnchorCoordinateContract.computeRayGenOrigin(-0.5, -0.25, -0.75, anchor)
        assertEquals(-0.5, origin[0])
        assertEquals(-0.25, origin[1])
        assertEquals(-0.75, origin[2])
    }

    @Test
    fun f9_bva_extremeCameraDistanceMaintainsDoublePrecisionInOrigin() {
        val anchor = StationaryWorldAnchor(0L, 0L, 0L)
        val camX = 1_000_000.123456789
        val origin = AnchorCoordinateContract.computeRayGenOrigin(camX, 0.0, 0.0, anchor)
        assertEquals(camX, origin[0], 1e-8)
    }

    // --- Feature 10 Boundaries (5 tests) ---

    @Test
    fun f10_bva_entityAtExactAnchorOriginProducesZeroLocalOffset() {
        val anchor = StationaryWorldAnchor(160L, 80L, 320L)
        val local = AnchorCoordinateContract.computeDynamicEntityOrigin(160.0, 80.0, 320.0, anchor)
        assertEquals(0.0f, local[0])
        assertEquals(0.0f, local[1])
        assertEquals(0.0f, local[2])
    }

    @Test
    fun f10_bva_entityAtBoundaryOfSection() {
        val anchor = StationaryWorldAnchor(0L, 0L, 0L)
        val local = AnchorCoordinateContract.computeDynamicEntityOrigin(15.999, 15.999, 15.999, anchor)
        assertEquals(15.999f, local[0], 1e-4f)
        assertEquals(15.999f, local[1], 1e-4f)
        assertEquals(15.999f, local[2], 1e-4f)
    }

    @Test
    fun f10_bva_entityCrossingSectionBoundaryMaintainsContinuity() {
        val anchor = StationaryWorldAnchor(0L, 0L, 0L)
        val posA = AnchorCoordinateContract.computeDynamicEntityOrigin(15.9, 0.0, 0.0, anchor)
        val posB = AnchorCoordinateContract.computeDynamicEntityOrigin(16.1, 0.0, 0.0, anchor)
        assertEquals(0.2f, posB[0] - posA[0], 1e-4f)
    }

    @Test
    fun f10_bva_negativeEntityCoordinatesOffset() {
        val anchor = StationaryWorldAnchor(100L, 100L, 100L)
        val local = AnchorCoordinateContract.computeDynamicEntityOrigin(-50.0, -20.0, -10.0, anchor)
        assertEquals(-150.0f, local[0])
        assertEquals(-120.0f, local[1])
        assertEquals(-110.0f, local[2])
    }

    @Test
    fun f10_bva_entityLargeDistanceOffset() {
        val anchor = StationaryWorldAnchor(0L, 0L, 0L)
        val local = AnchorCoordinateContract.computeDynamicEntityOrigin(2000.0, 100.0, 2000.0, anchor)
        assertEquals(2000.0f, local[0])
        assertEquals(100.0f, local[1])
        assertEquals(2000.0f, local[2])
    }

    // --- Feature 11 Boundaries (5 tests) ---

    @Test
    fun f11_bva_diagonalScalingMatrixAdjustedByShift() {
        val scaleMat = floatArrayOf(
            2f, 0f, 0f, 0f,
            0f, 3f, 0f, 0f,
            0f, 0f, 4f, 0f,
            0f, 0f, 0f, 1f
        )
        val shift = AnchorShift(10f, 20f, 30f, 2L)
        val adjusted = AnchorCoordinateContract.adjustTemporalReprojectionMatrix(scaleMat, shift)
        assertEquals(20f, adjusted[3])  // 2 * 10 = 20
        assertEquals(60f, adjusted[7])  // 3 * 20 = 60
        assertEquals(120f, adjusted[11])// 4 * 30 = 120
    }

    @Test
    fun f11_bva_largeShift100000Meters() {
        val identity = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
        val shift = AnchorShift(100_000f, -50_000f, 200_000f, 2L)
        val adjusted = AnchorCoordinateContract.adjustTemporalReprojectionMatrix(identity, shift)
        assertEquals(100_000f, adjusted[3])
        assertEquals(-50_000f, adjusted[7])
        assertEquals(200_000f, adjusted[11])
    }

    @Test
    fun f11_bva_negativeDeltaShift() {
        val identity = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
        val shift = AnchorShift(-2048f, -64f, -2048f, 2L)
        val adjusted = AnchorCoordinateContract.adjustTemporalReprojectionMatrix(identity, shift)
        assertEquals(-2048f, adjusted[3])
        assertEquals(-64f, adjusted[7])
        assertEquals(-2048f, adjusted[11])
    }

    @Test
    fun f11_bva_fractionalDeltasPrecision() {
        val identity = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
        val shift = AnchorShift(16.5f, 0.25f, -8.75f, 2L)
        val adjusted = AnchorCoordinateContract.adjustTemporalReprojectionMatrix(identity, shift)
        assertEquals(16.5f, adjusted[3])
        assertEquals(0.25f, adjusted[7])
        assertEquals(-8.75f, adjusted[11])
    }

    @Test
    fun f11_bva_successiveShiftCommutativity() {
        val identity = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
        val s1 = AnchorShift(100f, 50f, 0f, 2L)
        val s2 = AnchorShift(50f, -20f, 10f, 3L)

        // Apply s1 then s2
        val m1 = AnchorCoordinateContract.adjustTemporalReprojectionMatrix(identity, s1)
        val m12 = AnchorCoordinateContract.adjustTemporalReprojectionMatrix(m1, s2)

        // Apply combined shift
        val sCombined = AnchorShift(150f, 30f, 10f, 3L)
        val mDirect = AnchorCoordinateContract.adjustTemporalReprojectionMatrix(identity, sCombined)

        assertContentEquals(mDirect, m12)
    }

    // --- Feature 12 Boundaries (5 tests) ---

    @Test
    fun f12_bva_zeroInstanceCountProducesNoModification() {
        val instances = FloatArray(32) { 5.0f }
        val copy = instances.copyOf()
        ComputeShiftKernelSimulator.dispatchShiftInstances(instances, 0, 100f, 100f, 100f)
        assertContentEquals(copy, instances)
    }

    @Test
    fun f12_bva_exactBufferCapacityInstancesShifted() {
        val instances = FloatArray(16 * 4) // Exactly 4 instances
        for (i in 0 until 4) {
            instances[i * 16 + 3] = 10f
            instances[i * 16 + 7] = 20f
            instances[i * 16 + 11] = 30f
        }
        ComputeShiftKernelSimulator.dispatchShiftInstances(instances, 4, 5f, 10f, 15f)
        for (i in 0 until 4) {
            assertEquals(5f, instances[i * 16 + 3])
            assertEquals(10f, instances[i * 16 + 7])
            assertEquals(15f, instances[i * 16 + 11])
        }
    }

    @Test
    fun f12_bva_negativeShiftDeltas() {
        val instances = FloatArray(16)
        instances[3] = 100f
        ComputeShiftKernelSimulator.dispatchShiftInstances(instances, 1, -50f, 0f, 0f)
        assertEquals(150f, instances[3], "Subtracting negative delta should increase translation")
    }

    @Test
    fun f12_bva_largeTranslationFloats() {
        val instances = FloatArray(16)
        instances[3] = 100_000f
        ComputeShiftKernelSimulator.dispatchShiftInstances(instances, 1, 2048f, 0f, 0f)
        assertEquals(97952f, instances[3])
    }

    @Test
    fun f12_bva_emptyInstancesArray() {
        val empty = FloatArray(0)
        // Should not throw or crash
        ComputeShiftKernelSimulator.dispatchShiftInstances(empty, 0, 1f, 1f, 1f)
    }

    // --- Feature 13 Boundaries (5 tests) ---

    @Test
    fun f13_bva_minimumBufferSizeOneBytePasses() {
        val params = VulkanPipelineBarrier2Validator.BarrierParams(
            srcStageMask = VulkanPipelineBarrier2Validator.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            srcAccessMask = VulkanPipelineBarrier2Validator.VK_ACCESS_2_SHADER_WRITE_BIT,
            dstStageMask = VulkanPipelineBarrier2Validator.VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
            dstAccessMask = VulkanPipelineBarrier2Validator.VK_ACCESS_2_SHADER_READ_BIT,
            bufferOffset = 0L,
            bufferSize = 1L
        )
        assertTrue(VulkanPipelineBarrier2Validator.validateShiftToAsBuildBarrier(params))
    }

    @Test
    fun f13_bva_largeBufferSize64MbPasses() {
        val params = VulkanPipelineBarrier2Validator.BarrierParams(
            srcStageMask = VulkanPipelineBarrier2Validator.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            srcAccessMask = VulkanPipelineBarrier2Validator.VK_ACCESS_2_SHADER_WRITE_BIT,
            dstStageMask = VulkanPipelineBarrier2Validator.VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
            dstAccessMask = VulkanPipelineBarrier2Validator.VK_ACCESS_2_SHADER_READ_BIT,
            bufferOffset = 0L,
            bufferSize = 64L * 1024L * 1024L
        )
        assertTrue(VulkanPipelineBarrier2Validator.validateShiftToAsBuildBarrier(params))
    }

    @Test
    fun f13_bva_negativeOffsetFailsValidation() {
        val params = VulkanPipelineBarrier2Validator.BarrierParams(
            srcStageMask = VulkanPipelineBarrier2Validator.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            srcAccessMask = VulkanPipelineBarrier2Validator.VK_ACCESS_2_SHADER_WRITE_BIT,
            dstStageMask = VulkanPipelineBarrier2Validator.VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
            dstAccessMask = VulkanPipelineBarrier2Validator.VK_ACCESS_2_SHADER_READ_BIT,
            bufferOffset = -1L,
            bufferSize = 1024L
        )
        assertFalse(VulkanPipelineBarrier2Validator.validateShiftToAsBuildBarrier(params))
    }

    @Test
    fun f13_bva_zeroBufferSizeFailsValidation() {
        val params = VulkanPipelineBarrier2Validator.BarrierParams(
            srcStageMask = VulkanPipelineBarrier2Validator.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
            srcAccessMask = VulkanPipelineBarrier2Validator.VK_ACCESS_2_SHADER_WRITE_BIT,
            dstStageMask = VulkanPipelineBarrier2Validator.VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
            dstAccessMask = VulkanPipelineBarrier2Validator.VK_ACCESS_2_SHADER_READ_BIT,
            bufferOffset = 0L,
            bufferSize = 0L
        )
        assertFalse(VulkanPipelineBarrier2Validator.validateShiftToAsBuildBarrier(params))
    }

    @Test
    fun f13_bva_extraUnrelatedStageBitsStillValidIfRequiredPresent() {
        val extraStages = VulkanPipelineBarrier2Validator.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT or 0x00000001L // + TOP_OF_PIPE
        val params = VulkanPipelineBarrier2Validator.BarrierParams(
            srcStageMask = extraStages,
            srcAccessMask = VulkanPipelineBarrier2Validator.VK_ACCESS_2_SHADER_WRITE_BIT,
            dstStageMask = VulkanPipelineBarrier2Validator.VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
            dstAccessMask = VulkanPipelineBarrier2Validator.VK_ACCESS_2_SHADER_READ_BIT,
            bufferOffset = 0L,
            bufferSize = 4096L
        )
        assertTrue(VulkanPipelineBarrier2Validator.validateShiftToAsBuildBarrier(params))
    }
}
