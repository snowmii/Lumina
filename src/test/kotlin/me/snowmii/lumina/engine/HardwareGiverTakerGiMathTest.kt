package me.snowmii.lumina.engine

import org.joml.Matrix3f
import org.joml.Matrix4f
import org.joml.Vector3f
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class HardwareGiverTakerGiMathTest {
	@Test
	fun backwardEvaluationCarriesTerminalThroughAllEdges() {
		val result = HardwareGiverTakerGiMath.backwardEvaluate(
			listOf(Vector3f(2f, 1f, 0.5f), Vector3f(0.5f, 3f, 2f)),
			Vector3f(4f, 2f, 1f),
		)
		assertEquals(Vector3f(4f, 6f, 1f), result)
	}

	@Test
	fun backwardIncidentValuesExcludeLocalEdgeAndPreserveOrdering() {
		val edges = listOf(Vector3f(2f), Vector3f(3f), Vector3f(5f))
		val terminal = Vector3f(7f)
		assertEquals(Vector3f(105f), HardwareGiverTakerGiMath.backwardIncidentRadiance(edges, terminal, 0))
		assertEquals(Vector3f(35f), HardwareGiverTakerGiMath.backwardIncidentRadiance(edges, terminal, 1))
		assertEquals(Vector3f(7f), HardwareGiverTakerGiMath.backwardIncidentRadiance(edges, terminal, 2))
	}

	@Test
	fun bounceBudgetOneAndManyResolveOnlyWithinBudget() {
		val edges = listOf(Vector3f(2f, 2f, 2f), Vector3f(3f, 3f, 3f))
		assertEquals(
			Vector3f(2f, 2f, 2f),
			HardwareGiverTakerGiMath.resolveTakerResult(1, 1, edges, Vector3f(1f, 1f, 1f)),
		)
		assertEquals(
			Vector3f(6f, 6f, 6f),
			HardwareGiverTakerGiMath.resolveTakerResult(2, 2, edges, Vector3f(1f, 1f, 1f)),
		)
	}

	@Test
	fun sourceRegistrationFailureStillLeavesTerminalResolutionIndependent() {
		// Registration/publication is side effect; fresh pixel resolve uses only path transport.
		assertEquals(
			Vector3f(24f, 16f, 20f),
			HardwareGiverTakerGiMath.resolveTakerResult(
				2, 2, listOf(Vector3f(2f), Vector3f(4f)), Vector3f(3f, 2f, 2.5f)
			),
		)
	}

	@Test
	fun giverBounceLoopIsBounded() {
		assertEquals(1, HardwareGiverTakerGiMath.giverBounceCount(0))
		assertEquals(8, HardwareGiverTakerGiMath.giverBounceCount(99))
	}

	@Test
	fun accumulationCasAndResolveKeepRawSumWithoutDivision() {
		assertEquals(6f, HardwareGiverTakerGiMath.accumulationCasSum(listOf(1f, 2f, 3f)).sum)
		assertEquals(0, HardwareGiverTakerGiMath.accumulationCasSum(listOf(Float.NaN)).collisions)
		assertEquals(Vector3f(11f, 22f, 33f), HardwareGiverTakerGiMath.resolveAccumulation(Vector3f(1f, 2f, 3f), Vector3f(10f, 20f, 30f), 2u))
		assertEquals(Vector3f(1f, 2f, 3f), HardwareGiverTakerGiMath.resolveAccumulation(Vector3f(1f, 2f, 3f), Vector3f(10f, 20f, 30f), 0u))
	}

	@Test
	fun noTerminalProducesZero() {
		assertEquals(
			Vector3f(),
			HardwareGiverTakerGiMath.resolveTakerResult(
				2, null, listOf(Vector3f(2f)), Vector3f(8f)
			),
		)
		assertEquals(
			Vector3f(),
			HardwareGiverTakerGiMath.resolveTakerResult(
				1, 2, listOf(Vector3f(2f), Vector3f(2f)), Vector3f(8f)
			),
		)
	}

	@Test
	fun sourceKeyAndHashAreTriangleSpecific() {
		val key = HardwareGiverTakerGiMath.sourceKey(7, -3, 12, 99, 1, 0x1234)
		assertEquals(key, HardwareGiverTakerGiMath.sourceKey(7, -3, 12, 99, 1, 0x1234))
		assertEquals(HardwareGiverTakerGiMath.sourceKeyHash(key), HardwareGiverTakerGiMath.sourceKeyHash(key))
		assertNotEquals(key, HardwareGiverTakerGiMath.sourceKey(7, -3, 12, 99, 0, 0x1234))
		assertNotEquals(key, HardwareGiverTakerGiMath.sourceKey(7, -3, 12, 99, 1, 0x1235))
	}

	@Test
	fun sameKeyRefreshKeepsGeneration() {
		val registry = PrimarySourceRegistryModel(capacity = 8)
		val key = HardwareGiverTakerGiMath.sourceKey(1, 2, 3, 4, 0, 5)
		val first = registry.register(key, 10u)!!
		val refresh = registry.register(key, 11u)!!
		assertEquals(first.slot, refresh.slot)
		assertTrue(refresh.refreshed)
		assertFalse(refresh.replaced)
	}

	@Test
	fun fullProbeReplacesOldestTriangleSource() {
		val registry = PrimarySourceRegistryModel(capacity = 2)
		val firstKey = HardwareGiverTakerGiMath.sourceKey(0, 0, 0, 0, 0, 0)
		val firstHash = HardwareGiverTakerGiMath.sourceKeyHash(firstKey).toLong() % 2
		val secondKey = (1..100).asSequence()
			.map { HardwareGiverTakerGiMath.sourceKey(0, 0, 0, 0, 0, it) }
			.first { HardwareGiverTakerGiMath.sourceKeyHash(it).toLong() % 2 != firstHash }
		val first = registry.register(firstKey, 1u)!!
		val second = registry.register(secondKey, 2u)!!
		val thirdKey = HardwareGiverTakerGiMath.sourceKey(0, 0, 0, 0, 0, 101)
		val third = registry.register(thirdKey, 3u)!!
		assertTrue(third.replaced)
		assertEquals(first.slot, third.slot)
		assertNotEquals(second.slot, third.slot)
		assertEquals(1, registry.overflowCount)
	}

	@Test
	fun packedTriangleSignatureRejectsChangedRecapturePayload() {
		val original = PackedTriangles(1, FloatArray(PackedTriangles.FLOATS_PER_TRI), intArrayOf(0))
		val same = PackedTriangles(1, original.posUvLight.copyOf(), original.meta.copyOf())
		val changed = PackedTriangles(1, original.posUvLight.copyOf().also { it[0] = 1f }, original.meta.copyOf())
		assertEquals(packedTrianglesSignature(original), packedTrianglesSignature(same))
		assertNotEquals(packedTrianglesSignature(original), packedTrianglesSignature(changed))
	}

	@Test
	fun unchangedAndNonEmissiveRecapturesEmitNoSourceChange() {
		val empty = PackedTriangles.EMPTY
		val emissive = PackedTriangles(1, FloatArray(PackedTriangles.FLOATS_PER_TRI), intArrayOf(0))
		assertFalse(emissiveGeometryChanged(empty, empty))
		assertFalse(emissiveGeometryChanged(emissive, PackedTriangles(1, FloatArray(PackedTriangles.FLOATS_PER_TRI), intArrayOf(0))))
		val queue = GiverTakerSourceChangeQueue()
		assertTrue(queue.drain().isEmpty)
	}

	@Test
	fun changedOrRemovedEmissiveGeometryEmitsSectionChange() {
		val emissive = PackedTriangles(1, FloatArray(PackedTriangles.FLOATS_PER_TRI), intArrayOf(0))
		val changed = PackedTriangles(1, FloatArray(PackedTriangles.FLOATS_PER_TRI).also { it[0] = 1f }, intArrayOf(0))
		assertTrue(emissiveGeometryChanged(null, emissive))
		assertTrue(emissiveGeometryChanged(emissive, changed))
		assertTrue(emissiveGeometryChanged(emissive, PackedTriangles.EMPTY))
	}

	@Test
	fun sourceChangeOverflowRequestsHardClearInsteadOfDroppingRecords() {
		val queue = GiverTakerSourceChangeQueue()
		repeat(GIVER_TAKER_SOURCE_CHANGE_CAPACITY + 1) { queue.offer(it.toLong()) }
		val changes = queue.drain()
		assertTrue(changes.overflow)
		assertEquals(GIVER_TAKER_SOURCE_CHANGE_CAPACITY, changes.sectionKeys.size)
	}

	@Test
	fun sectionInvalidationRemovesTriangleSources() {
		val registry = PrimarySourceRegistryModel(capacity = 8)
		val key = HardwareGiverTakerGiMath.sourceKey(4, 8, 9, 10, 1, 11)
		registry.register(key, 1u)
		assertEquals(1, registry.invalidateSection(4, 8, 9, 10))
		assertEquals(0, registry.invalidateSection(4, 8, 9, 10))
	}

	@Test
	fun actualVisibleSurfaceMatches() {
		val projection = Matrix4f().perspective(Math.toRadians(70.0).toFloat(), 1f, 0.1f, 100f)
		val hit = Vector3f(0f, 0f, -4f)
		val result = HardwareGiverTakerGiMath.projectVisibleHit(
			hit, Vector3f(), Matrix3f(), projection, 64, 64, hit
		)
		assertTrue(result.matched)
		assertEquals(32, result.pixelX)
		assertEquals(32, result.pixelY)
	}

	@Test
	fun occludedBehindSurfaceRejectsPosition() {
		val projection = Matrix4f().perspective(Math.toRadians(70.0).toFloat(), 1f, 0.1f, 100f)
		val result = HardwareGiverTakerGiMath.projectVisibleHit(
			Vector3f(0f, 0f, -8f), Vector3f(), Matrix3f(), projection,
			64, 64, Vector3f(0f, 0f, -4f)
		)
		assertFalse(result.matched)
		assertEquals(GiverProjectionRejection.POSITION, result.rejection)
	}

	@Test
	fun nearbyHitBehindVisiblePlaneStillRejects() {
		val projection = Matrix4f().perspective(Math.toRadians(70.0).toFloat(), 1f, 0.1f, 100f)
		val result = HardwareGiverTakerGiMath.projectVisibleHit(
			Vector3f(0f, 0f, -4.01f), Vector3f(), Matrix3f(), projection,
			64, 64, Vector3f(0f, 0f, -4f)
		)
		assertFalse(result.matched)
		assertEquals(GiverProjectionRejection.POSITION, result.rejection)
	}

	@Test
	fun offscreenHitRejectsBeforePositionComparison() {
		val projection = Matrix4f().perspective(Math.toRadians(70.0).toFloat(), 1f, 0.1f, 100f)
		val result = HardwareGiverTakerGiMath.projectVisibleHit(
			Vector3f(100f, 0f, -4f), Vector3f(), Matrix3f(), projection,
			64, 64, null
		)
		assertFalse(result.matched)
		assertEquals(GiverProjectionRejection.OFFSCREEN, result.rejection)
	}
}
