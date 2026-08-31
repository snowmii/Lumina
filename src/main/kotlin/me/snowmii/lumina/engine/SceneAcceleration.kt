package me.snowmii.lumina.engine
import me.snowmii.lumina.*

import me.snowmii.vklib.api.AccelerationStructure
import me.snowmii.vklib.api.DeviceBuffer
import me.snowmii.vklib.api.GpuBarriers
import me.snowmii.vklib.api.GpuBufferUploader
import me.snowmii.vklib.api.VulkanContext
import me.snowmii.vklib.api.VulkanMemory
import net.minecraft.core.SectionPos
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkAccelerationStructureBuildGeometryInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureBuildRangeInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureBuildSizesInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureGeometryKHR
import org.lwjgl.vulkan.VkAccelerationStructureGeometryTrianglesDataKHR
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkDeviceOrHostAddressConstKHR
import org.lwjgl.vulkan.VkDeviceOrHostAddressKHR
import org.lwjgl.vulkan.VkPhysicalDevice
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.util.IdentityHashMap
import kotlin.math.max

internal fun geometryTableIndex(sectionSlot: Int, geometryIndex: Int): Int =
	sectionSlot * SceneAcceleration.MAX_SECTION_GEOMETRIES + geometryIndex

internal fun transientBuildDeviceAddress(baseAddress: Long, offset: Long): Long = baseAddress + offset

internal fun geometrySlotCapacity(sectionRadius: Int): Int {
	val diameter = sectionRadius * 2 + 1
	return diameter * diameter * diameter + SceneAcceleration.MAX_BLAS_BUILDS_PER_FRAME * 3
}

internal fun shouldClusterCanonical(placementCount: Int, fallbackGeometries: Int): Boolean =
	false

internal fun canonicalLayerIsOpaque(layer: net.minecraft.client.renderer.chunk.ChunkSectionLayer): Boolean =
	layer == net.minecraft.client.renderer.chunk.ChunkSectionLayer.SOLID

internal class GeometrySlots {
	private var capacity = 0
	private var next = 0
	private val free = java.util.ArrayDeque<Int>()

	fun ensureCapacity(required: Int) {
		capacity = max(capacity, required)
	}

	fun acquire(): Int {
		free.pollLast()?.let { return it }
		check(next < capacity) { "geometry table exhausted ($capacity slots)" }
		return next++
	}
	fun release(slot: Int) {
		require(slot in 0 until next) { "invalid geometry slot $slot" }
		free.addLast(slot)
	}
}

/**
 * Per-section BLASes + scene TLAS for sections inside [LuminaConfig.hwAccelSectionRadius].
 *
 * Ownership: once a section mesh is uploaded, the BLAS lives only on the GPU.
 * CPU mesh is discarded. Rebuild only when that section's content revision changes
 * (or the BLAS is culled for leaving the accel radius).
 */
internal class SceneAcceleration(private val context: VulkanContext) : AutoCloseable {
	companion object {
		const val NON_OPAQUE_ATTR_FLOATS = 19
		private const val SECTION_BLOCK_SIZE = 16
		/** Spread BLAS uploads across frames so first-load / move spikes do not OOM VRAM. */
		internal const val MAX_BLAS_BUILDS_PER_FRAME = 8
		// ponytail: bound destruction bursts; use fence-backed retirement if one BLAS still exceeds frame budget.
		internal const val MAX_BLAS_RETIREMENTS_PER_FRAME = 8
		private const val MAX_BLAS_TRIANGLES_PER_FRAME = 100_000
		private const val MAX_SCRATCH_BYTES = 64L * 1024L * 1024L
		/** Six device addresses plus four uints; must match LuminaGeometryInfo in rt_query.glsl. */
		private const val GEOMETRY_INFO_BYTES = 64L
		private const val CANONICAL_MESH_INFO_BYTES = 24L
		private const val PLACEMENT_INFO_BYTES = 16L
		/** Opaque and non-opaque are the only normal section BLAS geometries. */
		internal const val MAX_SECTION_GEOMETRIES = 2
		/** High bit marks a reference into a section fallback attribute stream. */
		internal const val FALLBACK_PRIMITIVE_REF = Int.MIN_VALUE
		private const val MAX_CANONICAL_PLACEMENT_REF = 0x8000
		internal const val CANONICAL_PRIMITIVE_MASK = 0xFFFF
		private const val CANONICAL_MESH_CHUNK_BYTES = 4L * 1024L * 1024L
		private const val TRANSIENT_BUILD_PAGE_BYTES = 32L * 1024L * 1024L
		private const val SKIP_TLAS_BUILD_ENV = "LUMINA_SKIP_HW_TLAS_BUILD"
		private const val TLAS_INSTANCE_LIMIT_ENV = "LUMINA_HW_TLAS_INSTANCE_LIMIT"
		private const val TRACE_TLAS_ENV = "LUMINA_TRACE_HW_TLAS"
	}
	private val logger = LoggerFactory.getLogger("lumina-hwrt")
	private val device: VkDevice = context.requireVkDevice()
	private val physicalDevice: VkPhysicalDevice = context.requireVkPhysicalDevice()
	private val uploader = GpuBufferUploader(device, physicalDevice)
	private val scratchAlign = VulkanMemory.minAccelerationStructureScratchOffsetAlignment(physicalDevice).toLong()
	private val committedBlas = HashMap<Long, BlasEntry>()
	private val stateBlas: HashMap<Long, BlasEntry> get() = txBlas ?: committedBlas
	private var committedTlas: TlasEntry? = null
	private var committedInstances: DeviceBuffer? = null
	private val stateInstances: DeviceBuffer? get() = if (txBlas != null) txInstances else committedInstances
	private var committedScratch: DeviceBuffer? = null
	private val stateScratch: DeviceBuffer? get() = if (txBlas != null) txScratch else committedScratch
	private var committedScratchBytes = 0L
	private val stateScratchBytes: Long get() = if (txBlas != null) txScratchBytes else committedScratchBytes
	private var committedGeometryTable: DeviceBuffer? = null
	private var committedGeometryTableSlots = 0
	private val stateGeometryTable: DeviceBuffer? get() = if (txBlas != null) txGeometryTable else committedGeometryTable
	private val stateCanonicalMeshTable: DeviceBuffer? get() =
		if (txBlas != null) txCanonicalMeshTable else canonicalMeshTable
	private val geometrySlots = GeometrySlots()
	// Prepare transaction. Committed fields above stay untouched until commitUploads.
	private var txBlas: HashMap<Long, BlasEntry>? = null
	private var txTlas: TlasEntry? = null
	private var txInstances: DeviceBuffer? = null
	private var txGeometryTable: DeviceBuffer? = null
	private var txGeometryTableSlots = 0
	private var txScratch: DeviceBuffer? = null
	private var txScratchBytes = 0L
	private var txCameraSectionX = Int.MIN_VALUE
	private var txCameraSectionY = Int.MIN_VALUE
	private var txCameraSectionZ = Int.MIN_VALUE
	private var txQuickStamp = Long.MIN_VALUE
	private var txSkipTlas = false
	private var txRebuilt = ArrayList<SectionAccelBuild>(64)
	private var txCulled = ArrayList<Long>(64)
	private val txAllocatedGeometrySlots = ArrayList<Int>(64)
	private val txCreatedCanonicalMeshes = ArrayList<MeshId>(64)
	private var cameraSectionX = Int.MIN_VALUE
	private var cameraSectionY = Int.MIN_VALUE
	private var cameraSectionZ = Int.MIN_VALUE
	private var lastQuickStamp = Long.MIN_VALUE
	private val sortedInstanceScratch = ArrayList<BlasEntry>(256)
	private val rebuiltKeysScratch = ArrayList<SectionAccelBuild>(64)
	private val culledKeysScratch = ArrayList<Long>(64)
	/** Canonical source buffers live for one resource epoch and are shared by section BLASes. */
	private val canonicalGpu = HashMap<MeshId, CanonicalGpuMesh>()
	private val canonicalAttrChunks = ArrayList<CanonicalAttrChunk>()
	private val txCreatedCanonicalAttrChunks = ArrayList<CanonicalAttrChunk>()
	private val txCanonicalChunkUsedStarts = IdentityHashMap<CanonicalAttrChunk, Long>()
	private var canonicalMeshTable: DeviceBuffer? = null
	private var canonicalMeshTableSlots = 0
	private var txCanonicalMeshTable: DeviceBuffer? = null
	private var txCanonicalMeshTableSlots = 0
	private val txSupersededCanonicalMeshTables = ArrayList<DeviceBuffer>()

	@Volatile var ready: Boolean = false; private set
	fun tlasHandle(): Long = committedTlas?.handle ?: 0L
	fun geometryTableHandle(): Long = committedGeometryTable?.handle() ?: 0L

	fun currentSectionInstanceId(): Int {
		val target = SectionPos.asLong(cameraSectionX, cameraSectionY, cameraSectionZ)
		return committedBlas[target]?.geometrySlot ?: -1
	}

	fun debugSnapshot(): AccelDebugSnapshot {
		val blases = ArrayList<AccelDebugBlas>(committedBlas.size)
		for (entry in committedBlas.values) blases += entry.debugBounds
		return AccelDebugSnapshot(
			ready = ready && committedTlas != null,
			tlasInstanceCount = committedBlas.size,
			cameraSectionMinX = SectionPos.sectionToBlockCoord(cameraSectionX),
			cameraSectionMinY = SectionPos.sectionToBlockCoord(cameraSectionY),
			cameraSectionMinZ = SectionPos.sectionToBlockCoord(cameraSectionZ),
			blases = blases,
		)
	}
	fun beginFrame() = Unit

	/** Publish recorded build only after queue submission was accepted. */
	fun commitUploads() {
		val next = txBlas ?: run { uploader.retireStagings(context); return }
		if (txSkipTlas) {
			rebuiltKeysScratch.clear()
			rebuiltKeysScratch.addAll(txRebuilt)
			culledKeysScratch.clear()
			logger.warn(
				"[DEBUG-TLAS] skipped TLAS publication; discardedBlas={} retainedInstances={} retainedTlas={}",
				next.count { committedBlas[it.key] !== it.value },
				committedBlas.size,
				committedTlas?.handle ?: 0L,
			)
			discardSkippedTlasTransaction(next)
			uploader.retireStagings(context)
			ready = committedTlas != null && committedBlas.isNotEmpty()
			clearTx()
			return
		}
		for ((key, old) in committedBlas) if (next[key] !== old) retireBlas(old, recycleSlot = true)
		if (committedTlas !== txTlas) retire(committedTlas)
		if (committedInstances !== txInstances) retireBuffer(committedInstances)
		if (committedGeometryTable !== txGeometryTable) retireBuffer(committedGeometryTable)
		if (committedScratch !== txScratch) retireBuffer(committedScratch)
		if (canonicalMeshTable !== txCanonicalMeshTable) retireBuffer(canonicalMeshTable)
		for (table in txSupersededCanonicalMeshTables) retireBuffer(table)
		committedBlas.clear(); committedBlas.putAll(next)
		committedTlas = txTlas; committedInstances = txInstances
		committedGeometryTable = txGeometryTable; committedGeometryTableSlots = txGeometryTableSlots
		committedScratch = txScratch; committedScratchBytes = txScratchBytes
		canonicalMeshTable = txCanonicalMeshTable
		canonicalMeshTableSlots = txCanonicalMeshTableSlots
		cameraSectionX = txCameraSectionX; cameraSectionY = txCameraSectionY; cameraSectionZ = txCameraSectionZ
		lastQuickStamp = txQuickStamp
		rebuiltKeysScratch.clear(); rebuiltKeysScratch.addAll(txRebuilt)
		culledKeysScratch.clear(); culledKeysScratch.addAll(txCulled)
		ready = committedTlas != null && committedBlas.isNotEmpty()
		uploader.retireStagings(context)
		clearTx()
	}

	private fun discardSkippedTlasTransaction(next: Map<Long, BlasEntry>) {
		for ((key, value) in next) {
			if (committedBlas[key] !== value) retireBlas(value, recycleSlot = true)
		}
		if (txGeometryTable !== committedGeometryTable) retireBuffer(txGeometryTable)
		if (txScratch !== committedScratch) retireBuffer(txScratch)
		if (txCanonicalMeshTable !== canonicalMeshTable) retireBuffer(txCanonicalMeshTable)
		for (table in txSupersededCanonicalMeshTables) retireBuffer(table)
		for (id in txCreatedCanonicalMeshes) canonicalGpu.remove(id)
		for ((chunk, used) in txCanonicalChunkUsedStarts) chunk.used = used
		for (chunk in txCreatedCanonicalAttrChunks) {
			canonicalAttrChunks.remove(chunk)
			retireBuffer(chunk.buffer)
		}
	}

	/** Roll back unsubmitted resources; committed acceleration remains valid. */
	fun abandonUploads() {
		uploader.destroyStagingsNow()
		val next = txBlas ?: return
		for ((key, value) in next) if (committedBlas[key] !== value) value.close()
		if (txTlas !== committedTlas) txTlas?.close()
		if (txInstances !== committedInstances) txInstances?.destroy(device)
		if (txGeometryTable !== committedGeometryTable) txGeometryTable?.destroy(device)
		if (txScratch !== committedScratch) txScratch?.destroy(device)
		if (txCanonicalMeshTable !== canonicalMeshTable) txCanonicalMeshTable?.destroy(device)
		for (table in txSupersededCanonicalMeshTables) table.destroy(device)
		for (id in txCreatedCanonicalMeshes) canonicalGpu.remove(id)
		for ((chunk, used) in txCanonicalChunkUsedStarts) chunk.used = used
		for (chunk in txCreatedCanonicalAttrChunks) {
			canonicalAttrChunks.remove(chunk)
			chunk.buffer.destroy(device)
		}
		for (slot in txAllocatedGeometrySlots) geometrySlots.release(slot)
		clearTx()
		rebuiltKeysScratch.clear(); culledKeysScratch.clear()
		ready = committedTlas != null && committedBlas.isNotEmpty()
		lastQuickStamp = Long.MIN_VALUE
	}

	private fun clearTx() {
		txBlas = null; txTlas = null; txInstances = null; txGeometryTable = null; txScratch = null
		txCanonicalMeshTable = null
		txGeometryTableSlots = 0; txCanonicalMeshTableSlots = 0; txScratchBytes = 0L; txQuickStamp = Long.MIN_VALUE
		txSkipTlas = false
		txRebuilt.clear(); txCulled.clear(); txAllocatedGeometrySlots.clear(); txCreatedCanonicalMeshes.clear()
		txCreatedCanonicalAttrChunks.clear(); txCanonicalChunkUsedStarts.clear()
		txSupersededCanonicalMeshTables.clear()
	}

	/**
	 * @param pendingUploads section meshes that still live on the CPU and need a BLAS build.
	 *   Already-resident BLASes are not listed — GPU owns those until revision changes or cull.
	 */
	fun sync(
		pendingUploads: List<SectionAccelInput>,
		cameraSectionX: Int,
		cameraSectionY: Int,
		cameraSectionZ: Int,
		sectionRadius: Int,
		cmd: VkCommandBuffer,
	) {
		if (!needsSync(cameraSectionX, cameraSectionY, cameraSectionZ, sectionRadius, pendingUploads.isNotEmpty())) {
			return
		}
		val originChanged =
			cameraSectionX != this.cameraSectionX ||
				cameraSectionY != this.cameraSectionY ||
				cameraSectionZ != this.cameraSectionZ

		// Build against copy; committed state remains visible until commitUploads.
		txBlas = HashMap(committedBlas)
		txTlas = committedTlas
		txInstances = committedInstances
		txGeometryTable = committedGeometryTable
		txGeometryTableSlots = committedGeometryTableSlots
		txScratch = committedScratch
		txScratchBytes = committedScratchBytes
		txCanonicalMeshTable = canonicalMeshTable
		txCanonicalMeshTableSlots = canonicalMeshTableSlots
		txRebuilt.clear(); txCulled.clear()

		var dirty = false
		var cullsRemain = false
		var retiredBlases = 0
		// Bound retirement work: destroying a whole radius plane caused 100+ ms driver stalls.
		val cullIt = stateBlas.entries.iterator()
		while (cullIt.hasNext()) {
			val (key, _) = cullIt.next()
			val sx = SectionPos.x(key)
			val sy = SectionPos.y(key)
			val sz = SectionPos.z(key)
			if (
				kotlin.math.abs(sx - cameraSectionX) > sectionRadius ||
				kotlin.math.abs(sy - cameraSectionY) > sectionRadius ||
				kotlin.math.abs(sz - cameraSectionZ) > sectionRadius
			) {
				if (retiredBlases >= MAX_BLAS_RETIREMENTS_PER_FRAME) {
					cullsRemain = true
					break
				}
				cullIt.remove()
				txCulled += key
				retiredBlases++
				dirty = true
			}
		}

		var maxScratch = stateScratchBytes
		val pendingRebuilds = ArrayList<BlasRebuild>(minOf(pendingUploads.size, MAX_BLAS_BUILDS_PER_FRAME))
		var pendingTriangles = 0
		var pendingBuildBytes = 0L
		try {
			for (originalInput in pendingUploads) {
				// Always admit nearest item; skip later oversized items rather than starving it.
				if (pendingRebuilds.size >= MAX_BLAS_BUILDS_PER_FRAME) break
				if (originalInput.epoch != GeometryStore.epoch()) continue
				val input = GeometryStore.withCurrentEpoch(originalInput.epoch) {
					originalInput
				} ?: continue
				val inputTriangles = input.prepared.triangleCount
				val inputBuildBytes = inputTriangles.toLong() * 9L * Float.SIZE_BYTES + 16L
				if (inputBuildBytes > TRANSIENT_BUILD_PAGE_BYTES) continue
				if (pendingRebuilds.isNotEmpty() && pendingTriangles + inputTriangles > MAX_BLAS_TRIANGLES_PER_FRAME) continue
				if (pendingRebuilds.isNotEmpty() && pendingBuildBytes + inputBuildBytes > TRANSIENT_BUILD_PAGE_BYTES) continue
				val old = stateBlas[input.key]
				if (old != null && old.revision == input.revision) continue
				if (inputTriangles == 0) {
						if (old != null) {
							stateBlas.remove(input.key)
							txCulled += input.key
							dirty = true
						}
						txRebuilt += SectionAccelBuild(input.key, input.revision, input.epoch)
						continue
					}
					val blasScratch = queryBlasScratch(input)
					if (blasScratch > MAX_SCRATCH_BYTES) continue
					maxScratch = max(maxScratch, blasScratch)
					pendingRebuilds += BlasRebuild(
						key = input.key,
						input = input,
						revision = input.revision,
						debugBounds = sectionDebugBounds(input, inputTriangles),
					)
				pendingTriangles += inputTriangles
				pendingBuildBytes += inputBuildBytes
			}
			val instanceCount = stateBlas.size + pendingRebuilds.size
			if (pendingRebuilds.isNotEmpty() || dirty || txTlas == null) {
				maxScratch = max(maxScratch, queryTlasScratch(max(instanceCount, 1)))
				ensureScratch(maxScratch)
			}
		} catch (failure: Throwable) {
			throw failure
		}

		if (pendingRebuilds.isNotEmpty()) ensureGeometryTable(cmd, geometrySlotCapacity(sectionRadius))

		LuminaFrameProfiler.gpu(cmd, LuminaFrameProfiler.Zone.GPU_ACCEL_BLAS).use {
		LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_BLAS).use {
			var rebuildIndex = 0
			try {
				while (rebuildIndex < pendingRebuilds.size) {
					val rebuild = pendingRebuilds[rebuildIndex++]
					// Never rewrite a slot visible to an in-flight TLAS; old slots recycle after retirement.
					val slot = geometrySlots.acquire().also { txAllocatedGeometrySlots += it }
					val built = buildBlas(
						rebuild.input, rebuild.revision, rebuild.debugBounds, slot, cmd,
					)
					stateBlas[rebuild.key] = built
					txRebuilt += SectionAccelBuild(rebuild.key, rebuild.revision, rebuild.input.epoch)
					dirty = true
				}
			} finally {
				while (rebuildIndex < pendingRebuilds.size) rebuildIndex++
			}
		}
		}
		LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_TLAS).use {
			if (dirty || txTlas == null || originChanged) {
				// Geometry-table writes and per-BLAS uploads become visible before tracing.
				if (pendingRebuilds.isNotEmpty()) {
					// The per-BLAS barriers order successive builds; this one orders the
					// completed BLAS writes before the dependent TLAS build.
					GpuBarriers.afterAccelerationStructureBuild(cmd)
				}
				if (System.getenv(SKIP_TLAS_BUILD_ENV) == "1" && committedTlas != null) {
					txSkipTlas = true
					logger.warn(
						"[DEBUG-TLAS] recording BLAS changes without TLAS build: pending={} dirty={} originChanged={} oldTlas={}",
						pendingRebuilds.size,
						dirty,
						originChanged,
						committedTlas?.handle ?: 0L,
					)
				} else {
					buildTlas(cmd, cameraSectionX, cameraSectionY, cameraSectionZ)
				}
			}
		}
		txCameraSectionX = cameraSectionX
		txCameraSectionY = cameraSectionY
		txCameraSectionZ = cameraSectionZ
		txQuickStamp = if (cullsRemain) Long.MIN_VALUE else
			quickStamp(cameraSectionX, cameraSectionY, cameraSectionZ, sectionRadius)
	}


	/** Drop every GPU BLAS/TLAS (level change). Resources are retired, not freed mid-frame. */
	fun invalidateAll() {
		for (entry in stateBlas.values) retireBlas(entry, recycleSlot = true)
		stateBlas.clear()
		retire(committedTlas); committedTlas = null
		retireBuffer(committedInstances); committedInstances = null
		uploader.retireStagings(context)
		rebuiltKeysScratch.clear()
		culledKeysScratch.clear()
		lastQuickStamp = Long.MIN_VALUE
		ready = false
	}

	/** Clear canonical GPU source buffers at model/atlas reload; old addresses cannot cross epoch. */
	fun invalidateCanonicalEpoch() {
		invalidateAll()
		for (chunk in canonicalAttrChunks) retireBuffer(chunk.buffer)
		retireBuffer(canonicalMeshTable)
		canonicalGpu.clear()
		canonicalAttrChunks.clear()
		canonicalMeshTable = null
		canonicalMeshTableSlots = 0
	}

	/** Section keys whose BLAS was (re)built or retired empty this sync — CPU may drop those meshes. */
	fun takeRebuiltKeys(): List<SectionAccelBuild> {
		if (rebuiltKeysScratch.isEmpty()) return emptyList()
		val out = ArrayList(rebuiltKeysScratch)
		rebuiltKeysScratch.clear()
		return out
	}

	/** Sections whose GPU BLAS was culled — CPU must recapture before they can re-enter HW radius. */
	fun takeCulledKeys(): List<Long> {
		if (culledKeysScratch.isEmpty()) return emptyList()
		val out = ArrayList(culledKeysScratch)
		culledKeysScratch.clear()
		return out
	}

	fun needsSync(
		cameraSectionX: Int,
		cameraSectionY: Int,
		cameraSectionZ: Int,
		sectionRadius: Int,
		hasPendingUploads: Boolean,
	): Boolean {
		if (hasPendingUploads) return true
		if (committedBlas.isNotEmpty() && committedTlas == null) return true
		return quickStamp(cameraSectionX, cameraSectionY, cameraSectionZ, sectionRadius) != lastQuickStamp
	}

	private fun quickStamp(
		cameraSectionX: Int,
		cameraSectionY: Int,
		cameraSectionZ: Int,
		sectionRadius: Int,
	): Long {
		var stamp = SectionPos.asLong(cameraSectionX, cameraSectionY, cameraSectionZ)
		stamp = stamp * 31L + sectionRadius
		return stamp
	}

	private fun buildTlas(
		cmd: VkCommandBuffer,
		cameraSectionX: Int,
		cameraSectionY: Int,
		cameraSectionZ: Int,
	) {
		val allInstanceKeys = stateBlas.keys.toLongArray().apply { sort() }
		val instanceLimit = System.getenv(TLAS_INSTANCE_LIMIT_ENV)?.toIntOrNull()
			?.coerceIn(0, allInstanceKeys.size)
			?: allInstanceKeys.size
		val instanceKeys = allInstanceKeys.copyOf(instanceLimit)
		val instanceEntries = sortedBlasInstances(instanceKeys)
		if (instanceEntries.isEmpty()) {
			txTlas = null
			txInstances = null
			return
		}
		if (System.getenv(TRACE_TLAS_ENV) == "1") {
			logger.warn(
				"[DEBUG-TLAS] inputs allInstances={} selectedInstances={} instanceBytes={}",
				allInstanceKeys.size,
				instanceEntries.size,
				instanceEntries.size * 64L,
			)
			for (i in instanceEntries.indices) {
				logger.warn(
					"[DEBUG-TLAS] instance={} key={} slot={} blasHandle={} blasAddress={} triangles={} geometries={}",
					i,
					instanceKeys[i],
					instanceEntries[i].geometrySlot,
					instanceEntries[i].handle,
					instanceEntries[i].address,
					instanceEntries[i].triangleCount,
					instanceEntries[i].geometryCount,
				)
			}
		}

		LuminaFrameProfiler.gpu(cmd, LuminaFrameProfiler.Zone.GPU_ACCEL_METADATA).use {
		val bytes = instanceEntries.size * 64L
		txInstances = uploadToDevice(
			cmd,
			bytes,
			VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT or
				KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR or
				VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
		) { host ->
			val originX = SectionPos.sectionToBlockCoord(cameraSectionX)
			val originY = SectionPos.sectionToBlockCoord(cameraSectionY)
			val originZ = SectionPos.sectionToBlockCoord(cameraSectionZ)
			for (i in instanceEntries.indices) {
				val blas = instanceEntries[i]
				val sectionKey = instanceKeys[i]
				// BLAS vertices are section-local; move each section into camera-relative ray space.
				translate(
					host,
					SectionPos.sectionToBlockCoord(SectionPos.x(sectionKey)).toFloat() - originX,
					SectionPos.sectionToBlockCoord(SectionPos.y(sectionKey)).toFloat() - originY,
					SectionPos.sectionToBlockCoord(SectionPos.z(sectionKey)).toFloat() - originZ,
				)
				host.putInt((0xFF shl 24) or (blas.geometrySlot and 0xFFFFFF))
				host.putInt(KHRAccelerationStructure.VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR shl 24)
				host.putLong(blas.address)
			}
		}
		GpuBarriers.afterTransfer(cmd)
		}

		LuminaFrameProfiler.gpu(cmd, LuminaFrameProfiler.Zone.GPU_ACCEL_TLAS).use {
		MemoryStack.stackPush().use { stack ->
			val geom = VkAccelerationStructureGeometryKHR.calloc(1, stack)
			geom[0].sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_KHR)
			geom[0].geometryType(KHRAccelerationStructure.VK_GEOMETRY_TYPE_INSTANCES_KHR)
			// Opacity comes from BLAS geometry flags (cutout/glass must stay non-opaque).
			geom[0].flags(0)
			geom[0].geometry().instances()
				.sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_INSTANCES_DATA_KHR)
				.arrayOfPointers(false)
				.data(VkDeviceOrHostAddressConstKHR.calloc(stack).deviceAddress(stateInstances!!.deviceAddress(device)))

			val info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack)
			info[0].sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
				.type(KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR)
				.flags(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
				.mode(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
				.geometryCount(1).pGeometries(geom)

			val sizes = sizes(stack, info[0], instanceEntries.size)
			ensureScratch(sizes.buildScratchSize())
			val created = AccelerationStructure.create(
				device, physicalDevice, sizes.accelerationStructureSize(),
				KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR,
			)
			try {
				info[0].dstAccelerationStructure(created.handle())
				info[0].scratchData(VkDeviceOrHostAddressKHR.calloc(stack).deviceAddress(scratchAddress()))
				val range = VkAccelerationStructureBuildRangeInfoKHR.calloc(1, stack)
				range[0].primitiveCount(instanceEntries.size).primitiveOffset(0).firstVertex(0).transformOffset(0)
				KHRAccelerationStructure.vkCmdBuildAccelerationStructuresKHR(cmd, info, stack.pointers(range.address()))
				GpuBarriers.afterAccelerationStructureBuild(cmd)
				txTlas = TlasEntry(created, instanceKeys)
			} catch (failure: Throwable) {
				created.destroy()
				throw failure
			}
		}
		}
	}

	private fun sortedBlasInstances(keys: LongArray): List<BlasEntry> {
		sortedInstanceScratch.clear()
		for (key in keys) sortedInstanceScratch += stateBlas.getValue(key)
		return sortedInstanceScratch
	}

	private fun buildBlas(
		input: SectionAccelInput,
		revision: Int,
		debugBounds: AccelDebugBlas,
		geometrySlot: Int,
		cmd: VkCommandBuffer,
	): BlasEntry {
		check(GeometryStore.epoch() == input.epoch) { "geometry epoch changed before building section ${input.key}" }
		return buildBlasCurrent(input, revision, debugBounds, geometrySlot, cmd)
	}

	private fun buildBlasCurrent(
		input: SectionAccelInput,
		revision: Int,
		debugBounds: AccelDebugBlas,
		geometrySlot: Int,
		cmd: VkCommandBuffer,
	): BlasEntry {
		var fallbackAttrs: DeviceBuffer? = null
		var shadingDevice: DeviceBuffer? = null
		var placementsDevice: DeviceBuffer? = null
		var primitiveRefsDevice: DeviceBuffer? = null
		var positionsDevice: DeviceBuffer? = null
		var acceleration: AccelerationStructure? = null
		try {
			val placements = input.geometry.placements
			check(placements.size < MAX_CANONICAL_PLACEMENT_REF) {
				"section has ${placements.size} placements; canonical reference limit is ${MAX_CANONICAL_PLACEMENT_REF - 1}"
			}
			LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_MESH).use {
				placements.forEach { ensureCanonicalMesh(it.meshId, input.prepared.meshes.getValue(it.meshId), cmd) }
			}
			val flattened = input.prepared
			LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_UPLOAD).use {
				if (input.geometry.shading.isNotEmpty()) {
					shadingDevice = uploadFloatArray(cmd, input.geometry.shading, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT)
				}
				if (input.accel.triangleCount > 0) {
					fallbackAttrs = uploadFloatArray(
						cmd,
						input.accel.attrs,
						VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
					)
				}
				positionsDevice = uploadFloatArray(
					cmd,
					flattened.vertices,
					VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or
						VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT or
						KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR,
				)
				primitiveRefsDevice = uploadIntArray(
					cmd,
					flattened.primitiveRefs,
					VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
				)
				placementsDevice = uploadPlacements(cmd, placements)
				GpuBarriers.afterTransfer(cmd)
			}
			val result = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_RECORD).use {
				MemoryStack.stackPush().use { stack ->
				val geometryCount = flattened.geometryCounts.size
				val geom = VkAccelerationStructureGeometryKHR.calloc(geometryCount, stack)
				val ranges = VkAccelerationStructureBuildRangeInfoKHR.calloc(geometryCount, stack)
				val tableRecords = ArrayList<GeometryTableRecord>(geometryCount)
				val positionAddress = requireNotNull(positionsDevice).deviceAddress(device)
				val refsAddress = requireNotNull(primitiveRefsDevice).deviceAddress(device)
				val placementsAddress = requireNotNull(placementsDevice).deviceAddress(device)
				val meshTableAddress = stateCanonicalMeshTable?.deviceAddress(device) ?: 0L
				val fallbackAddress = fallbackAttrs?.deviceAddress(device) ?: 0L
				val shadingAddress = shadingDevice?.deviceAddress(device) ?: 0L
				var vertexBase = 0
				var refBase = 0
				for (i in flattened.geometryCounts.indices) {
					val opaque = i == 0 && flattened.opaqueTriCount > 0
					val count = flattened.geometryCounts[i]
					fillTriangleGeom(
						stack,
						geom[i],
						positionAddress + vertexBase * 12L,
						count * 3 - 1,
						opaque,
					)
					ranges[i].primitiveCount(count).primitiveOffset(0).firstVertex(0).transformOffset(0)
					tableRecords += GeometryTableRecord(
						refsAddress,
						placementsAddress,
						meshTableAddress,
						fallbackAddress,
						shadingAddress,
						positionAddress,
						refBase,
						count,
						0,
						revision,
					)
					vertexBase += count * 3
					refBase += count
				}
				updateGeometryTable(cmd, geometrySlot, tableRecords)
				val info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack)
			info[0].sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
				.type(KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
				.flags(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
				.mode(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
				.geometryCount(geometryCount).pGeometries(geom)
				val sizes = sizes(stack, info[0], stack.ints(*flattened.geometryCounts))
			ensureScratch(sizes.buildScratchSize())
			acceleration = AccelerationStructure.create(device, physicalDevice, sizes.accelerationStructureSize(), KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
			info[0].dstAccelerationStructure(acceleration.handle())
			info[0].scratchData(VkDeviceOrHostAddressKHR.calloc(stack).deviceAddress(scratchAddress()))
				val pRanges = stack.mallocPointer(geometryCount)
				for (i in 0 until geometryCount) pRanges.put(i, ranges.address(i))
				KHRAccelerationStructure.vkCmdBuildAccelerationStructuresKHR(cmd, info, pRanges)
				GpuBarriers.afterAccelerationStructureBuild(cmd)
					BlasEntry(
						acceleration,
						revision,
						fallbackAttrs,
						shadingDevice,
						placementsDevice,
						primitiveRefsDevice,
						positionsDevice,
						geometrySlot,
						flattened.opaqueTriCount,
						flattened.geometryCounts.sum(),
						flattened.geometryCounts.size,
						debugBounds,
					)
				}
			}
			acceleration = null
			fallbackAttrs = null
			shadingDevice = null
			placementsDevice = null
			primitiveRefsDevice = null
			positionsDevice = null
			return result
		} finally {
			acceleration?.destroy()
			fallbackAttrs?.destroy(device)
			shadingDevice?.destroy(device)
			placementsDevice?.destroy(device)
			primitiveRefsDevice?.destroy(device)
		positionsDevice?.destroy(device)
		}
	}

	private fun fillTriangleGeom(
		stack: MemoryStack,
		geom: VkAccelerationStructureGeometryKHR,
		vertexAddress: Long,
		maxVertex: Int,
		opaque: Boolean,
	) {
		val tris = VkAccelerationStructureGeometryTrianglesDataKHR.calloc(stack)
			.sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_TRIANGLES_DATA_KHR)
			.vertexFormat(VK10.VK_FORMAT_R32G32B32_SFLOAT)
			.vertexData(VkDeviceOrHostAddressConstKHR.calloc(stack).deviceAddress(vertexAddress))
			.vertexStride(12).maxVertex(max(maxVertex, 0))
			.indexType(KHRAccelerationStructure.VK_INDEX_TYPE_NONE_KHR)
		geom.sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_KHR)
		geom.geometryType(KHRAccelerationStructure.VK_GEOMETRY_TYPE_TRIANGLES_KHR)
		geom.flags(if (opaque) KHRAccelerationStructure.VK_GEOMETRY_OPAQUE_BIT_KHR else 0)
		geom.geometry().triangles(tris)
	}

	private fun queryBlasScratch(input: SectionAccelInput): Long {
		check(GeometryStore.epoch() == input.epoch) { "geometry epoch changed before sizing section ${input.key}" }
		return queryBlasScratchCurrent(input)
	}

	private fun queryBlasScratchCurrent(input: SectionAccelInput): Long = MemoryStack.stackPush().use { stack ->
		val flattened = input.prepared
		val counts = flattened.geometryCounts
		val geom = VkAccelerationStructureGeometryKHR.calloc(counts.size, stack)
		for (i in counts.indices) {
			fillTriangleGeom(
				stack,
				geom[i],
				0L,
				max(counts.sum() * 3 - 1, 0),
				opaque = i == 0 && flattened.opaqueTriCount > 0,
			)
		}
		val info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(stack)
			.sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
			.type(KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
			.flags(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
			.mode(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
			.geometryCount(counts.size).pGeometries(geom)
		sizes(stack, info, stack.ints(*counts)).buildScratchSize()
	}

	private fun queryTlasScratch(instanceCount: Int): Long = MemoryStack.stackPush().use { stack ->
		val geom = VkAccelerationStructureGeometryKHR.calloc(1, stack)
		geom[0].sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_KHR)
		geom[0].geometryType(KHRAccelerationStructure.VK_GEOMETRY_TYPE_INSTANCES_KHR)
		geom[0].flags(0)
		geom[0].geometry().instances()
			.sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_INSTANCES_DATA_KHR)
			.arrayOfPointers(false)
		val info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(stack)
			.sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
			.type(KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR)
			.flags(
				KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR or
					KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_UPDATE_BIT_KHR,
			)
			.mode(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
			.geometryCount(1).pGeometries(geom)
		val result = sizes(stack, info, instanceCount)
		max(result.buildScratchSize(), result.updateScratchSize())
	}

	private fun sizes(stack: MemoryStack, info: VkAccelerationStructureBuildGeometryInfoKHR, count: Int) =
		sizes(stack, info, stack.ints(count))

	private fun sizes(stack: MemoryStack, info: VkAccelerationStructureBuildGeometryInfoKHR, counts: java.nio.IntBuffer) =
		VkAccelerationStructureBuildSizesInfoKHR.calloc(stack)
			.sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_SIZES_INFO_KHR)
			.also {
				KHRAccelerationStructure.vkGetAccelerationStructureBuildSizesKHR(
					device,
					KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR,
					info,
					counts,
					it,
				)
			}

	private fun sectionDebugBounds(input: SectionAccelInput, triangleCount: Int): AccelDebugBlas {
		val minX = input.sectionX * SECTION_BLOCK_SIZE
		val minY = input.sectionY * SECTION_BLOCK_SIZE
		val minZ = input.sectionZ * SECTION_BLOCK_SIZE
		return AccelDebugBlas(
			minBlockX = minX,
			minBlockY = minY,
			minBlockZ = minZ,
			maxBlockX = minX + SECTION_BLOCK_SIZE,
			maxBlockY = minY + SECTION_BLOCK_SIZE,
			maxBlockZ = minZ + SECTION_BLOCK_SIZE,
			cluster = false,
			triangleCount = triangleCount,
		)
	}


	private fun translate(b: ByteBuffer, tx: Float, ty: Float, tz: Float) {
		b.putFloat(1f); b.putFloat(0f); b.putFloat(0f); b.putFloat(tx)
		b.putFloat(0f); b.putFloat(1f); b.putFloat(0f); b.putFloat(ty)
		b.putFloat(0f); b.putFloat(0f); b.putFloat(1f); b.putFloat(tz)
	}


	private fun ensureCanonicalMesh(id: MeshId, snapshot: CanonicalMeshSnapshot, cmd: VkCommandBuffer): CanonicalGpuMesh {
		canonicalGpu[id]?.let { return it }
		val mesh = snapshot.mesh
		val bytes = max(Float.SIZE_BYTES.toLong(), snapshot.attributes.size * Float.SIZE_BYTES.toLong())
		val chunk = canonicalAttrChunks.lastOrNull()?.takeIf { it.remaining >= bytes } ?: run {
			val created = CanonicalAttrChunk(
				DeviceBuffer.createDeviceLocal(
					device,
					physicalDevice,
					max(CANONICAL_MESH_CHUNK_BYTES, bytes),
					VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or
						VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT or
						VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
					true,
				),
				max(CANONICAL_MESH_CHUNK_BYTES, bytes),
			)
			canonicalAttrChunks += created
			txCreatedCanonicalAttrChunks += created
			created
		}
		txCanonicalChunkUsedStarts.putIfAbsent(chunk, chunk.used)
		val offset = chunk.used
		chunk.used += bytes
		uploader.uploadInto(cmd, chunk.buffer, offset, bytes) { dst ->
			dst.asFloatBuffer().put(snapshot.attributes)
			dst.position(bytes.toInt())
		}
		val result = CanonicalGpuMesh(
			chunk.buffer.deviceAddress(device) + offset,
			mesh.primitiveCount,
			mesh.flags,
		)
		canonicalGpu[id] = result
		txCreatedCanonicalMeshes += id
		ensureCanonicalMeshTable(cmd, id.value + 1)
		updateCanonicalMeshTable(cmd, id.value, result)
		return result
	}

	private fun ensureCanonicalMeshTable(cmd: VkCommandBuffer, requiredMeshes: Int) {
		if (stateCanonicalMeshTable != null && txCanonicalMeshTableSlots >= requiredMeshes) return
		val slots = max(requiredMeshes, max(256, txCanonicalMeshTableSlots * 2))
		val replacement = DeviceBuffer.createDeviceLocal(
			device,
			physicalDevice,
			slots * CANONICAL_MESH_INFO_BYTES,
			VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or
				VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT or
				VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT or VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
			true,
		)
		stateCanonicalMeshTable?.let { old ->
			MemoryStack.stackPush().use { stack ->
				GpuBarriers.afterTransfer(cmd)
				val region = VkBufferCopy.calloc(1, stack)
				region[0].srcOffset(0).dstOffset(0)
					.size(txCanonicalMeshTableSlots * CANONICAL_MESH_INFO_BYTES)
				VK10.vkCmdCopyBuffer(cmd, old.handle(), replacement.handle(), region)
			}
			if (old !== canonicalMeshTable) txSupersededCanonicalMeshTables += old
		}
		txCanonicalMeshTable = replacement
		txCanonicalMeshTableSlots = slots
		rewriteCanonicalMeshTablePointers(cmd, replacement.deviceAddress(device))
	}

	private fun updateCanonicalMeshTable(cmd: VkCommandBuffer, id: Int, mesh: CanonicalGpuMesh) {
		val table = requireNotNull(stateCanonicalMeshTable) { "canonical mesh table not allocated" }
		uploader.uploadInto(cmd, table, id * CANONICAL_MESH_INFO_BYTES, CANONICAL_MESH_INFO_BYTES) { host ->
			host.putLong(mesh.attributeAddress)
				.putInt(0)
				.putInt(mesh.primitiveCount)
				.putInt(mesh.flags)
				.putInt(0)
		}
	}

	private fun rewriteCanonicalMeshTablePointers(cmd: VkCommandBuffer, meshTableAddress: Long) {
		val table = stateGeometryTable ?: return
		for (blas in stateBlas.values) {
			repeat(blas.geometryCount) { geometry ->
				val offset = geometryTableIndex(blas.geometrySlot, geometry) * GEOMETRY_INFO_BYTES + 16L
				uploader.uploadInto(cmd, table, offset, Long.SIZE_BYTES.toLong()) { host ->
					host.putLong(meshTableAddress)
				}
			}
		}
	}

	private fun uploadFloatArray(cmd: VkCommandBuffer, data: FloatArray, usage: Int): DeviceBuffer =
		uploadToDevice(cmd, (data.size * 4).coerceAtLeast(4).toLong(), usage) { dst ->
			dst.asFloatBuffer().put(data)
			dst.position(data.size * 4)
		}

	private fun uploadIntArray(cmd: VkCommandBuffer, data: IntArray, usage: Int): DeviceBuffer =
		uploadToDevice(cmd, (data.size * Int.SIZE_BYTES).coerceAtLeast(Int.SIZE_BYTES).toLong(), usage) { dst ->
			dst.asIntBuffer().put(data)
			dst.position(data.size * Int.SIZE_BYTES)
		}

	private fun uploadPlacements(cmd: VkCommandBuffer, placements: Array<Placement>): DeviceBuffer =
		uploadToDevice(
			cmd,
			(placements.size * PLACEMENT_INFO_BYTES.toInt()).coerceAtLeast(PLACEMENT_INFO_BYTES.toInt()).toLong(),
			VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
		) { dst ->
			for (placement in placements) {
				dst.putInt(placement.meshId.value)
				dst.putInt(placement.shadingOffset)
				dst.putInt(if (placement.outputLayer == net.minecraft.client.renderer.chunk.ChunkSectionLayer.TRANSLUCENT) 1 else 0)
				dst.putInt(0)
			}
		}

	/** Host staging → device-local VRAM. Each call gets its own staging buffer for this CB. */
	private fun uploadToDevice(
		cmd: VkCommandBuffer,
		size: Long,
		deviceUsage: Int,
		fill: (ByteBuffer) -> Unit,
	): DeviceBuffer = uploader.upload(cmd, size, deviceUsage, true, fill)

	private fun ensureScratch(needed: Long) {
		// Padding lets scratchAddress align inside allocation.
		val neededWithAlign = needed + scratchAlign - 1L
		if (neededWithAlign > MAX_SCRATCH_BYTES) {
			error("AS scratch needed ${neededWithAlign}B exceeds cap ${MAX_SCRATCH_BYTES}B")
		}
		if (stateScratch != null && stateScratchBytes >= neededWithAlign) return
		val grown = max(neededWithAlign, max(stateScratchBytes, 256L * 1024L))
		txScratchBytes = grown.coerceAtMost(MAX_SCRATCH_BYTES)
		val previousTxScratch = txScratch
		val replacement = allocDevice(
			txScratchBytes,
			VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
		)
		txScratch = replacement
		if (previousTxScratch !== committedScratch) previousTxScratch?.destroy(device)
	}

	/** Scratch BDA aligned to minAccelerationStructureScratchOffsetAlignment. */
	private fun scratchAddress(): Long {
		val buf = stateScratch ?: error("AS stateScratch buffer missing")
		val base = buf.deviceAddress(device)
		return VulkanMemory.alignUp(base, scratchAlign)
	}

	private fun allocDevice(size: Long, usage: Int): DeviceBuffer =
		DeviceBuffer.createDeviceLocal(device, physicalDevice, size, usage, true)

	private fun ensureGeometryTable(cmd: VkCommandBuffer, requiredSlots: Int) {
		geometrySlots.ensureCapacity(requiredSlots)
		if (stateGeometryTable != null && txGeometryTableSlots >= requiredSlots) return
		val replacement = DeviceBuffer.createDeviceLocal(
			device,
			physicalDevice,
			requiredSlots * MAX_SECTION_GEOMETRIES * GEOMETRY_INFO_BYTES,
			VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or
				VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
			false,
		)
		stateGeometryTable?.let { old ->
			MemoryStack.stackPush().use { stack ->
				GpuBarriers.afterTransfer(cmd)
				val region = VkBufferCopy.calloc(1, stack)
				region[0].srcOffset(0).dstOffset(0).size(txGeometryTableSlots * MAX_SECTION_GEOMETRIES * GEOMETRY_INFO_BYTES)
				VK10.vkCmdCopyBuffer(cmd, old.handle(), replacement.handle(), region)
			}
		}
		txGeometryTable = replacement
		txGeometryTableSlots = requiredSlots
	}

	private fun updateGeometryTable(cmd: VkCommandBuffer, slot: Int, records: List<GeometryTableRecord>) {
		if (records.isEmpty()) return
		val table = requireNotNull(stateGeometryTable) { "geometry table not allocated" }
		val bytes = records.size * GEOMETRY_INFO_BYTES
		uploader.uploadInto(cmd, table, geometryTableIndex(slot, 0) * GEOMETRY_INFO_BYTES, bytes) { host ->
			for (record in records) {
				host.putLong(record.primitiveRefsAddress)
					.putLong(record.placementsAddress)
					.putLong(record.meshTableAddress)
					.putLong(record.fallbackAttrsAddress)
					.putLong(record.shadingAddress)
					.putLong(record.positionAddress)
				host.putInt(record.primitiveRefBase)
					.putInt(record.primitiveCount)
					.putInt(record.flags)
					.putInt(record.revision)
			}
		}
	}

	private fun retireBlas(blas: BlasEntry, recycleSlot: Boolean) {
		context.retireAfterCompletion {
			blas.close()
			if (recycleSlot) geometrySlots.release(blas.geometrySlot)
		}
	}

	private fun retire(obj: AutoCloseable?) {
		if (obj != null) context.retireAfterCompletion { obj.close() }
	}

	private fun retireBuffer(buf: DeviceBuffer?) {
		if (buf != null) context.retireAfterCompletion { buf.destroy(device) }
	}

	override fun close() {
		abandonUploads()
		context.waitForDeviceIdle()
		committedBlas.values.forEach { it.close() }; committedBlas.clear()
		committedTlas?.close(); committedTlas = null
		committedInstances?.destroy(device); committedInstances = null
		committedGeometryTable?.destroy(device); committedGeometryTable = null
		committedScratch?.destroy(device); committedScratch = null
		canonicalMeshTable?.destroy(device); canonicalMeshTable = null
		canonicalAttrChunks.forEach { it.buffer.destroy(device) }
		canonicalGpu.clear(); canonicalAttrChunks.clear()
		uploader.close()
		lastQuickStamp = Long.MIN_VALUE
		ready = false
	}

	private inner class BlasEntry(
		acceleration: AccelerationStructure,
		val revision: Int,
		private val fallbackAttrs: DeviceBuffer?,
		private val shading: DeviceBuffer?,
		private val placements: DeviceBuffer?,
		private val primitiveRefs: DeviceBuffer?,
		private val positions: DeviceBuffer?,
		val geometrySlot: Int,
		val opaqueTriCount: Int,
		val triangleCount: Int,
		val geometryCount: Int,
		val debugBounds: AccelDebugBlas,
	) : AsEntry(acceleration) {
		override fun close() {
			super.close()
			fallbackAttrs?.destroy(device)
			shading?.destroy(device)
			placements?.destroy(device)
			primitiveRefs?.destroy(device)
			positions?.destroy(device)
		}
	}

	private inner class TlasEntry(
		acceleration: AccelerationStructure,
		val instanceKeys: LongArray,
	) : AsEntry(acceleration)

	private open inner class AsEntry(private val acceleration: AccelerationStructure) : AutoCloseable {
		val handle: Long get() = acceleration.handle()
		val address: Long get() = acceleration.deviceAddress()
		override fun close() = acceleration.destroy()
	}

	private class BlasRebuild(
		val key: Long,
		val input: SectionAccelInput,
		val revision: Int,
		val debugBounds: AccelDebugBlas,
	)

	private data class GeometryTableRecord(
		val primitiveRefsAddress: Long,
		val placementsAddress: Long,
		val meshTableAddress: Long,
		val fallbackAttrsAddress: Long,
		val shadingAddress: Long,
		val positionAddress: Long,
		val primitiveRefBase: Int,
		val primitiveCount: Int,
		val flags: Int,
		val revision: Int,
	)

	private data class CanonicalGpuMesh(
		val attributeAddress: Long,
		val primitiveCount: Int,
		val flags: Int,
	)

	private class CanonicalAttrChunk(
		val buffer: DeviceBuffer,
		val capacity: Long,
		var used: Long = 0L,
	) {
		val remaining: Long get() = capacity - used
	}
}
