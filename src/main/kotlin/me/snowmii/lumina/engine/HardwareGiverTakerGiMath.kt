package me.snowmii.lumina.engine

import org.joml.Matrix3f
import org.joml.Matrix3fc
import org.joml.Matrix4f
import org.joml.Matrix4fc
import org.joml.Vector3f
import org.joml.Vector3fc
import org.joml.Vector4f

/** CPU reference for triangle-source registry and projection rules; no Vulkan state. */
internal object HardwareGiverTakerGiMath {
	/** Triangle key stays stable across camera movement. */
	fun sourceKey(
		dimensionEpoch: Int,
		sectionX: Int,
		sectionY: Int,
		sectionZ: Int,
		geometryIndex: Int,
		packedPrimitiveRef: Int,
	): PrimarySourceKey = PrimarySourceKey(
		dimensionEpoch, sectionX, sectionY, sectionZ, geometryIndex, packedPrimitiveRef,
	)

	/** Must stay bit-for-bit equivalent to luminaSourceKeyHash in giver_taker_gi.glsl. */
	fun sourceKeyHash(key: PrimarySourceKey): UInt {
		var hash = 2_166_136_261u
		fun add(value: UInt) {
			hash = (hash xor value) * 16_777_619u
		}
		add(key.dimensionEpoch.toUInt())
		add(key.sectionX.toUInt())
		add(key.sectionY.toUInt())
		add(key.sectionZ.toUInt())
		add(key.geometryIndex.toUInt())
		add(key.packedPrimitiveRef.toUInt())
		hash = (hash xor (hash shr 16)) * 2_246_822_519u
		hash = (hash xor (hash shr 13)) * 3_266_489_917u
		return hash xor (hash shr 16)
	}

	fun primaryProbeSlots(key: PrimarySourceKey, capacity: Int): IntArray {
		require(capacity > 0) { "primary capacity must be positive" }
		val start = (sourceKeyHash(key).toLong() % capacity).toInt()
		return IntArray(minOf(HardwareGiverTakerGiLayout.PRIMARY_PROBE_COUNT, capacity)) { (start + it) % capacity }
	}

	fun giverBounceCount(configured: Int): Int = configured.coerceIn(1, 8)

	/** Sequential reference for the shader's uint-CAS float accumulation. */
	fun accumulationCasSum(values: List<Float>): AccumulationCasResult {
		var bits = 0
		var collisions = 0
		for (value in values) {
			if (!value.isFinite()) continue
			val next = Float.fromBits(bits) + value
			if (!next.isFinite()) break
			bits = next.toRawBits()
		}
		return AccumulationCasResult(Float.fromBits(bits), collisions)
	}

	fun resolveAccumulation(taker: Vector3fc, giver: Vector3fc, hitCount: UInt): Vector3f =
		if (hitCount == 0u) Vector3f(taker) else Vector3f(taker).add(giver)

	/** Pure reference for reverse path evaluation used by the taker kernel. */
	fun backwardEvaluate(edgeThroughputs: List<Vector3fc>, terminalRadiance: Vector3fc): Vector3f {
		return backwardIncidentRadiance(edgeThroughputs, terminalRadiance, -1)
	}

	/** Incident radiance at vertex before that vertex's local edge BSDF. */
	fun backwardIncidentRadiance(
		edgeThroughputs: List<Vector3fc>,
		terminalRadiance: Vector3fc,
		vertexIndex: Int,
	): Vector3f {
		require(vertexIndex in -1 until edgeThroughputs.size) { "vertex index must be in path" }
		val result = Vector3f(terminalRadiance)
		for (edge in (vertexIndex + 1) until edgeThroughputs.size) {
			result.mul(edgeThroughputs[edge])
		}
		return if (result.x.isFinite() && result.y.isFinite() && result.z.isFinite()) result else Vector3f()
	}

	/** No terminal, or terminal beyond configured budget, contributes zero. */
	fun resolveTakerResult(
		maxBounces: Int,
		terminalBounce: Int?,
		edgeThroughputs: List<Vector3fc>,
		terminalRadiance: Vector3fc,
	): Vector3f {
		require(maxBounces in 1..8) { "taker bounce budget must be 1..8" }
		if (terminalBounce == null || terminalBounce !in 1..maxBounces || edgeThroughputs.size < terminalBounce) {
			return Vector3f()
		}
		return backwardEvaluate(edgeThroughputs.take(terminalBounce), terminalRadiance)
	}

	fun projectVisibleHit(
		sceneHit: Vector3fc,
		cameraOffset: Vector3fc,
		viewToWorld: Matrix3fc,
		projection: Matrix4fc,
		width: Int,
		height: Int,
		rasterPosition: Vector3fc?,
		rasterNormal: Vector3fc = Vector3f(0f, 0f, 1f),
		rasterValid: Boolean = true,
	): GiverProjectionResult {
		require(width > 0 && height > 0) { "raster dimensions must be positive" }
		val view = Matrix3f(viewToWorld).transpose()
			.transform(Vector3f(sceneHit).sub(cameraOffset))
		val clip = Matrix4f(projection).transform(Vector4f(view, 1f))
		if (!finite(view) || !finite(clip) || view.z >= 0f || clip.w <= 0f) {
			return GiverProjectionResult.offscreen()
		}
		val ndcX = clip.x / clip.w
		val ndcY = clip.y / clip.w
		val ndcZ = clip.z / clip.w
		if (!finite(ndcX) || !finite(ndcY) || !finite(ndcZ) ||
			ndcX < -1f || ndcX > 1f || ndcY < -1f || ndcY > 1f || ndcZ < 0f || ndcZ > 1f
		) {
			return GiverProjectionResult.offscreen()
		}

		val pixelX = kotlin.math.floor((ndcX * 0.5f + 0.5f) * width).toInt()
		val pixelY = kotlin.math.floor((ndcY * 0.5f + 0.5f) * height).toInt()
		if (pixelX !in 0 until width || pixelY !in 0 until height) {
			return GiverProjectionResult.offscreen()
		}

		val footprintX = 2f * kotlin.math.abs(view.z) /
			maxOf(kotlin.math.abs(projection.m00()) * width, 1.0e-4f)
		val footprintY = 2f * kotlin.math.abs(view.z) /
			maxOf(kotlin.math.abs(projection.m11()) * height, 1.0e-4f)
		val tolerance = 1.5f * kotlin.math.sqrt(footprintX * footprintX + footprintY * footprintY)
		val delta = rasterPosition?.let { Vector3f(view).sub(it) }
		val planeTolerance = maxOf(0.002f, tolerance * 0.005f)
		val behindVisiblePlane = delta != null && finite(rasterNormal) && rasterNormal.lengthSquared() > 1.0e-8f &&
			kotlin.math.abs(delta.dot(Vector3f(rasterNormal).normalize())) > planeTolerance
		if (!rasterValid || rasterPosition == null || !finite(rasterPosition) || !finite(rasterNormal) ||
			Vector3f(view).distance(rasterPosition) > tolerance || behindVisiblePlane
		) {
			return GiverProjectionResult.positionRejected(pixelX, pixelY)
		}
		return GiverProjectionResult.matched(pixelX, pixelY)
	}

	private fun finite(value: Float): Boolean = value.isFinite()

	private fun finite(value: Vector3fc): Boolean =
		finite(value.x()) && finite(value.y()) && finite(value.z())

	private fun finite(value: Vector4f): Boolean =
		value.x.isFinite() && value.y.isFinite() && value.z.isFinite() && value.w.isFinite()
}

data class AccumulationCasResult(val sum: Float, val collisions: Int)

data class PrimarySourceKey(
	val dimensionEpoch: Int,
	val sectionX: Int,
	val sectionY: Int,
	val sectionZ: Int,
	val geometryIndex: Int,
	val packedPrimitiveRef: Int,
)

data class PrimaryRegistrationResult(
	val slot: Int,
	val refreshed: Boolean,
	val replaced: Boolean,
)

/** Small CPU model of triangle-source registry publication and invalidation. */
internal class PrimarySourceRegistryModel(
	private val capacity: Int = HardwareGiverTakerGiLayout.PRIMARY_CAPACITY,
	private val probeCount: Int = minOf(HardwareGiverTakerGiLayout.PRIMARY_PROBE_COUNT, capacity),
) {
	private data class Record(val key: PrimarySourceKey, var frame: UInt)
	private val records = arrayOfNulls<Record>(capacity)
	var overflowCount: Int = 0
		private set
	var collisionCount: Int = 0
		private set

	init {
		require(capacity > 0) { "primary capacity must be positive" }
		require(probeCount in 1..capacity) { "probe count must fit primary capacity" }
	}

	fun register(key: PrimarySourceKey, frame: UInt): PrimaryRegistrationResult? {
		val probes = HardwareGiverTakerGiMath.primaryProbeSlots(key, capacity).take(probeCount)
		var oldestSlot = -1
		var oldestFrame = UInt.MAX_VALUE
		for (slot in probes) {
			val record = records[slot]
			if (record == null) {
				records[slot] = Record(key, frame)
				return PrimaryRegistrationResult(slot, refreshed = false, replaced = false)
			}
			if (record.key == key) {
				record.frame = frame
				return PrimaryRegistrationResult(slot, refreshed = true, replaced = false)
			}
			collisionCount++
			if (record.frame < oldestFrame) {
				oldestFrame = record.frame
				oldestSlot = slot
			}
		}

		overflowCount++
		if (oldestSlot < 0) return null
		records[oldestSlot] = Record(key, frame)
		return PrimaryRegistrationResult(oldestSlot, refreshed = false, replaced = true)
	}

	fun invalidateSection(dimensionEpoch: Int, sectionX: Int, sectionY: Int, sectionZ: Int): Int {
		var count = 0
		records.indices.forEach { slot ->
			val record = records[slot] ?: return@forEach
			if (record.key.dimensionEpoch == dimensionEpoch &&
				record.key.sectionX == sectionX && record.key.sectionY == sectionY && record.key.sectionZ == sectionZ
			) {
				records[slot] = null
				count++
			}
		}
		return count
	}

}

enum class GiverProjectionRejection {
	NONE,
	POSITION,
	OFFSCREEN,
}

data class GiverProjectionResult(
	val matched: Boolean,
	val pixelX: Int,
	val pixelY: Int,
	val rejection: GiverProjectionRejection,
) {
	companion object {
		fun offscreen() = GiverProjectionResult(false, -1, -1, GiverProjectionRejection.OFFSCREEN)
		fun positionRejected(x: Int, y: Int) =
			GiverProjectionResult(false, x, y, GiverProjectionRejection.POSITION)
		fun matched(x: Int, y: Int) =
			GiverProjectionResult(true, x, y, GiverProjectionRejection.NONE)
	}
}
