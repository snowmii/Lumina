package me.snowmii.lumina.engine
import me.snowmii.lumina.*

import me.snowmii.vklib.api.AccelerationStructure
import me.snowmii.vklib.api.DeviceBuffer
import me.snowmii.vklib.api.GpuBarriers
import me.snowmii.vklib.api.GpuBufferUploader
import me.snowmii.vklib.api.GpuRetireQueue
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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max

/**
 * Per-section BLASes + scene TLAS for sections inside [LuminaConfig.hwAccelSectionRadius].
 *
 * Ownership: once a section mesh is uploaded, the BLAS lives only on the GPU.
 * CPU mesh is discarded. Rebuild only when that section's content revision changes
 * (or the BLAS is culled for leaving the accel radius).
 */
internal class SceneAcceleration(private val context: VulkanContext) : AutoCloseable {
	companion object {
		const val NON_OPAQUE_ATTR_FLOATS = 16
		private const val SECTION_BLOCK_SIZE = 16
		/** Spread BLAS uploads across frames so first-load / move spikes do not OOM VRAM. */
		private const val MAX_BLAS_BUILDS_PER_FRAME = 8
		private const val MAX_BLAS_TRIANGLES_PER_FRAME = 100_000
		private const val MAX_SCRATCH_BYTES = 64L * 1024L * 1024L
	}
	private val device: VkDevice = context.requireVkDevice()
	private val physicalDevice: VkPhysicalDevice = context.requireVkPhysicalDevice()
	private val retireQueue = GpuRetireQueue()
	private val uploader = GpuBufferUploader(device, physicalDevice)
	private val scratchAlign = VulkanMemory.minAccelerationStructureScratchOffsetAlignment(physicalDevice).toLong()
	private val committedBlas = HashMap<Long, BlasEntry>()
	private val stateBlas: HashMap<Long, BlasEntry> get() = txBlas ?: committedBlas
	private var committedTlas: AsEntry? = null
	private var committedInstances: DeviceBuffer? = null
	private val stateInstances: DeviceBuffer? get() = if (txBlas != null) txInstances else committedInstances
	private var committedScratch: DeviceBuffer? = null
	private val stateScratch: DeviceBuffer? get() = if (txBlas != null) txScratch else committedScratch
	private var committedScratchBytes = 0L
	private val stateScratchBytes: Long get() = if (txBlas != null) txScratchBytes else committedScratchBytes
	private var committedAttrs: DeviceBuffer? = null
	// Prepare transaction. Committed fields above stay untouched until commitUploads.
	private var txBlas: HashMap<Long, BlasEntry>? = null
	private var txTlas: AsEntry? = null
	private var txInstances: DeviceBuffer? = null
	private var txAttrs: DeviceBuffer? = null
	private var txScratch: DeviceBuffer? = null
	private var txScratchBytes = 0L
	private var txCameraSectionX = Int.MIN_VALUE
	private var txCameraSectionY = Int.MIN_VALUE
	private var txCameraSectionZ = Int.MIN_VALUE
	private var txQuickStamp = Long.MIN_VALUE
	private var txRebuilt = ArrayList<SectionAccelBuild>(64)
	private var txCulled = ArrayList<Long>(64)
	private var cameraSectionX = Int.MIN_VALUE
	private var cameraSectionY = Int.MIN_VALUE
	private var cameraSectionZ = Int.MIN_VALUE
	private var lastQuickStamp = Long.MIN_VALUE
	private val sortedInstanceScratch = ArrayList<BlasEntry>(256)
	private val rebuiltKeysScratch = ArrayList<SectionAccelBuild>(64)
	private val culledKeysScratch = ArrayList<Long>(64)

	@Volatile var ready: Boolean = false; private set
	fun tlasHandle(): Long = committedTlas?.handle ?: 0L
	fun nonOpaqueAttrsHandle(): Long = committedAttrs?.handle() ?: 0L

	fun currentSectionInstanceId(): Int {
		val target = SectionPos.asLong(cameraSectionX, cameraSectionY, cameraSectionZ)
		return committedBlas.keys.sorted().indexOf(target)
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
	fun beginFrame() {
		retireQueue.beginFrame()
	}

	/** Publish recorded build only after queue submission was accepted. */
	fun commitUploads() {
		val next = txBlas ?: run { uploader.retireStagings(retireQueue); return }
		for ((key, old) in committedBlas) if (next[key] !== old) retire(old)
		if (committedTlas !== txTlas) retire(committedTlas)
		if (committedInstances !== txInstances) retireBuffer(committedInstances)
		if (committedAttrs !== txAttrs) retireBuffer(committedAttrs)
		if (committedScratch !== txScratch) retireBuffer(committedScratch)
		committedBlas.clear(); committedBlas.putAll(next)
		committedTlas = txTlas; committedInstances = txInstances; committedAttrs = txAttrs
		committedScratch = txScratch; committedScratchBytes = txScratchBytes
		cameraSectionX = txCameraSectionX; cameraSectionY = txCameraSectionY; cameraSectionZ = txCameraSectionZ
		lastQuickStamp = txQuickStamp
		rebuiltKeysScratch.clear(); rebuiltKeysScratch.addAll(txRebuilt)
		culledKeysScratch.clear(); culledKeysScratch.addAll(txCulled)
		ready = committedTlas != null && committedBlas.isNotEmpty()
		uploader.retireStagings(retireQueue)
		clearTx()
	}

	/** Roll back unsubmitted resources; committed acceleration remains valid. */
	fun abandonUploads() {
		uploader.destroyStagingsNow()
		val next = txBlas ?: return
		for ((key, value) in next) if (committedBlas[key] !== value) value.close()
		if (txTlas !== committedTlas) txTlas?.close()
		if (txInstances !== committedInstances) txInstances?.destroy(device)
		if (txAttrs !== committedAttrs) txAttrs?.destroy(device)
		if (txScratch !== committedScratch) txScratch?.destroy(device)
		clearTx()
		rebuiltKeysScratch.clear(); culledKeysScratch.clear()
		ready = committedTlas != null && committedBlas.isNotEmpty()
		lastQuickStamp = Long.MIN_VALUE
	}

	private fun clearTx() {
		txBlas = null; txTlas = null; txInstances = null; txAttrs = null; txScratch = null
		txScratchBytes = 0L; txQuickStamp = Long.MIN_VALUE
		txRebuilt.clear(); txCulled.clear()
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
		txAttrs = committedAttrs
		txScratch = committedScratch
		txScratchBytes = committedScratchBytes
		txRebuilt.clear(); txCulled.clear()

		var dirty = false
		// Cull BLASes that left the HW radius — no CPU mesh required.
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
				cullIt.remove()
				txCulled += key
				dirty = true
			}
		}

		var maxScratch = stateScratchBytes
		val pendingRebuilds = ArrayList<BlasRebuild>(minOf(pendingUploads.size, MAX_BLAS_BUILDS_PER_FRAME))
		var pendingTriangles = 0
		try {
			for (input in pendingUploads) {
				// Always admit nearest item; skip later oversized items rather than starving it.
				if (pendingRebuilds.size >= MAX_BLAS_BUILDS_PER_FRAME) break
				val inputTriangles = input.accel.triangleCount
				if (pendingRebuilds.isNotEmpty() && pendingTriangles + inputTriangles > MAX_BLAS_TRIANGLES_PER_FRAME) continue
				val old = stateBlas[input.key]
				if (old != null && old.revision == input.revision) continue
				val mesh = buildSectionMeshOwned(input)
				try {
					if (mesh.opaqueTriCount + mesh.nonOpaqueTriCount == 0) {
						if (old != null) {
							stateBlas.remove(input.key)
							txCulled += input.key
							dirty = true
						}
						txRebuilt += SectionAccelBuild(input.key, input.revision)
						continue
					}
					val blasScratch = queryBlasScratch(mesh)
					if (blasScratch > MAX_SCRATCH_BYTES) continue
					maxScratch = max(maxScratch, blasScratch)
					pendingRebuilds += BlasRebuild(
						key = input.key,
						mesh = mesh,
						revision = input.revision,
						debugBounds = sectionDebugBounds(input, mesh.opaqueTriCount + mesh.nonOpaqueTriCount),
					)
					pendingTriangles += inputTriangles
				} finally {
					if (pendingRebuilds.lastOrNull()?.mesh !== mesh) freeMesh(mesh)
				}
			}
			val instanceCount = stateBlas.size + pendingRebuilds.size
			if (pendingRebuilds.isNotEmpty() || dirty || txTlas == null) {
				maxScratch = max(maxScratch, queryTlasScratch(max(instanceCount, 1)))
				ensureScratch(maxScratch)
			}
		} catch (failure: Throwable) {
			pendingRebuilds.forEach { freeMesh(it.mesh) }
			throw failure
		}

		var rebuildIndex = 0
		try {
			while (rebuildIndex < pendingRebuilds.size) {
				val rebuild = pendingRebuilds[rebuildIndex++]
				stateBlas.remove(rebuild.key)
				try {
					stateBlas[rebuild.key] = buildBlas(rebuild.mesh, rebuild.revision, rebuild.debugBounds, cmd)
				} finally {
					freeMesh(rebuild.mesh)
				}
				txRebuilt += SectionAccelBuild(rebuild.key, rebuild.revision)
				dirty = true
			}
		} finally {
			while (rebuildIndex < pendingRebuilds.size) {
				val rebuild = pendingRebuilds[rebuildIndex++]
				freeMesh(rebuild.mesh)
			}
		}
		if (dirty || txTlas == null || originChanged) {
			// Attr copies read per-BLAS buffers written earlier in this CB.
			GpuBarriers.afterTransfer(cmd)
			buildTlas(cmd, cameraSectionX, cameraSectionY, cameraSectionZ, rebuildAttrs = dirty || txTlas == null)
		}
		txCameraSectionX = cameraSectionX
		txCameraSectionY = cameraSectionY
		txCameraSectionZ = cameraSectionZ
		txQuickStamp = quickStamp(cameraSectionX, cameraSectionY, cameraSectionZ, sectionRadius)
	}

	/** Drop every GPU BLAS/TLAS (level change). Resources are retired, not freed mid-frame. */
	fun invalidateAll() {
		for (entry in stateBlas.values) retire(entry)
		stateBlas.clear()
		retire(committedTlas); committedTlas = null
		retireBuffer(committedInstances); committedInstances = null
		retireBuffer(committedAttrs); committedAttrs = null
		uploader.retireStagings(retireQueue)
		rebuiltKeysScratch.clear()
		culledKeysScratch.clear()
		lastQuickStamp = Long.MIN_VALUE
		ready = false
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
		rebuildAttrs: Boolean,
	) {
		val instanceEntries = sortedBlasInstances()
		if (instanceEntries.isEmpty()) {
			txTlas = null
			txInstances = null
			txAttrs = null
			return
		}

		var attrFloats = 0
		for (blas in instanceEntries) attrFloats += blas.attrCount * NON_OPAQUE_ATTR_FLOATS
		val attrBytes = max(attrFloats * 4L, 64L)
		val attrBaseByInstance = IntArray(instanceEntries.size)
		var attrBase = 0
		for (i in instanceEntries.indices) {
			attrBaseByInstance[i] = attrBase
			attrBase += instanceEntries[i].attrCount
		}
		if (rebuildAttrs || txAttrs == null) {
			txAttrs = allocDevice(
				attrBytes,
				VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or
					VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT or
					VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
			)
			var attrByteOffset = 0L
			var triBase = 0
			for (blas in instanceEntries) {
				val src = blas.attrsDevice
				if (src != null && blas.attrCount > 0) {
					val bytes = blas.attrCount.toLong() * NON_OPAQUE_ATTR_FLOATS * 4L
					MemoryStack.stackPush().use { stack ->
						val region = VkBufferCopy.calloc(1, stack)
						region[0].srcOffset(0).dstOffset(attrByteOffset).size(bytes)
						VK10.vkCmdCopyBuffer(cmd, src.handle(), txAttrs!!.handle(), region)
					}
					attrByteOffset += bytes
					triBase += blas.attrCount
				}
			}
		}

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
				// Section-origin-relative TLAS (matches HW ray space); rebuild only when section changes.
				translate(host, -originX.toFloat(), -originY.toFloat(), -originZ.toFloat())
				val attrBase = attrBaseByInstance[i]
				host.putInt((0xFF shl 24) or (attrBase and 0xFFFFFF))
				// Reuse unused SBT offset as ray-query metadata: geometry 0 is opaque when set.
				host.putInt(
					(KHRAccelerationStructure.VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR shl 24) or
						(blas.opaqueTriCount and 0xFFFFFF),
				)
				host.putLong(blas.address)
			}
		}
		GpuBarriers.afterTransfer(cmd)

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
			val acceleration = AccelerationStructure.create(
				device, physicalDevice, sizes.accelerationStructureSize(),
				KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR,
			)
			try {
				info[0].dstAccelerationStructure(acceleration.handle())
				info[0].scratchData(VkDeviceOrHostAddressKHR.calloc(stack).deviceAddress(scratchAddress()))
				val range = VkAccelerationStructureBuildRangeInfoKHR.calloc(1, stack)
				range[0].primitiveCount(instanceEntries.size).primitiveOffset(0).firstVertex(0).transformOffset(0)
				KHRAccelerationStructure.vkCmdBuildAccelerationStructuresKHR(cmd, info, stack.pointers(range.address()))
				GpuBarriers.afterAccelerationStructureBuild(cmd)
				txTlas = AsEntry(acceleration)
			} catch (failure: Throwable) {
				acceleration.destroy()
				throw failure
			}
		}
	}

	private fun sortedBlasInstances(): List<BlasEntry> {
		sortedInstanceScratch.clear()
		for ((_, entry) in stateBlas.entries.sortedBy { it.key }) sortedInstanceScratch += entry
		return sortedInstanceScratch
	}

	private fun buildBlas(mesh: Mesh, revision: Int, debugBounds: AccelDebugBlas, cmd: VkCommandBuffer): BlasEntry {
		var vbo: DeviceBuffer? = null
		var attrsDevice: DeviceBuffer? = null
		var acceleration: AccelerationStructure? = null
		try {
			vbo = uploadToDevice(
				cmd,
				mesh.vertices.remaining().toLong(),
				VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT or
					KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR or
					VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
			) { dst ->
				val src = mesh.vertices.duplicate().order(ByteOrder.LITTLE_ENDIAN)
				MemoryUtil.memCopy(MemoryUtil.memAddress(src), MemoryUtil.memAddress(dst), src.remaining().toLong())
				dst.position(src.remaining())
			}
			GpuBarriers.afterTransfer(cmd)
			if (mesh.attrCount > 0) {
				attrsDevice = uploadToDevice(
					cmd,
					mesh.attrCount.toLong() * NON_OPAQUE_ATTR_FLOATS * 4L,
					VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or
						VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT or
						VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
				) { dst ->
					val src = mesh.attrs.duplicate().order(ByteOrder.LITTLE_ENDIAN)
					MemoryUtil.memCopy(MemoryUtil.memAddress(src), MemoryUtil.memAddress(dst), src.remaining().toLong())
					dst.position(src.remaining())
				}
				GpuBarriers.afterTransfer(cmd)
			}
			val result = MemoryStack.stackPush().use { stack ->
				val geomCount = (if (mesh.opaqueTriCount > 0) 1 else 0) + (if (mesh.nonOpaqueTriCount > 0) 1 else 0)
				val geom = VkAccelerationStructureGeometryKHR.calloc(geomCount, stack)
				var gi = 0
				if (mesh.opaqueTriCount > 0) {
					fillTriangleGeom(stack, geom[gi], vbo.deviceAddress(device), mesh.vertexCount, opaque = true)
					gi++
				}
				if (mesh.nonOpaqueTriCount > 0) {
					fillTriangleGeom(stack, geom[gi], vbo.deviceAddress(device), mesh.vertexCount, opaque = false)
				}
				val info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack)
				info[0].sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
					.type(KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
					.flags(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
					.mode(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
					.geometryCount(geomCount).pGeometries(geom)
				val primitiveCounts = stack.ints(*IntArray(geomCount) { i ->
					if (mesh.opaqueTriCount > 0 && i == 0) mesh.opaqueTriCount else mesh.nonOpaqueTriCount
				})
				val sizes = sizes(stack, info[0], primitiveCounts)
				ensureScratch(sizes.buildScratchSize())
				acceleration = AccelerationStructure.create(
					device, physicalDevice, sizes.accelerationStructureSize(),
					KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR,
				)
				info[0].dstAccelerationStructure(acceleration.handle())
				info[0].scratchData(VkDeviceOrHostAddressKHR.calloc(stack).deviceAddress(scratchAddress()))
				val range = VkAccelerationStructureBuildRangeInfoKHR.calloc(geomCount, stack)
				var ri = 0
				if (mesh.opaqueTriCount > 0) {
					range[ri].primitiveCount(mesh.opaqueTriCount).primitiveOffset(0).firstVertex(0).transformOffset(0)
					ri++
				}
				if (mesh.nonOpaqueTriCount > 0) {
					range[ri].primitiveCount(mesh.nonOpaqueTriCount).primitiveOffset(0)
						.firstVertex(mesh.opaqueTriCount * 3).transformOffset(0)
				}
				val pRanges = stack.mallocPointer(geomCount)
				for (i in 0 until geomCount) pRanges.put(i, range.address(i))
				KHRAccelerationStructure.vkCmdBuildAccelerationStructuresKHR(cmd, info, pRanges)
				GpuBarriers.afterAccelerationStructureBuild(cmd)
				BlasEntry(
					acceleration, vbo, revision, mesh.attrCount, attrsDevice,
					mesh.opaqueTriCount, mesh.opaqueTriCount + mesh.nonOpaqueTriCount, debugBounds,
				)
			}
			acceleration = null
			vbo = null
			attrsDevice = null
			return result
		} finally {
			acceleration?.destroy()
			vbo?.destroy(device)
			attrsDevice?.destroy(device)
		}
	}

	private fun fillTriangleGeom(
		stack: MemoryStack,
		geom: VkAccelerationStructureGeometryKHR,
		vertexAddress: Long,
		vertexCount: Int,
		opaque: Boolean,
	) {
		val tris = VkAccelerationStructureGeometryTrianglesDataKHR.calloc(stack)
			.sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_TRIANGLES_DATA_KHR)
			.vertexFormat(VK10.VK_FORMAT_R32G32B32_SFLOAT)
			.vertexData(VkDeviceOrHostAddressConstKHR.calloc(stack).deviceAddress(vertexAddress))
			.vertexStride(12).maxVertex(max(vertexCount - 1, 0))
			.indexType(KHRAccelerationStructure.VK_INDEX_TYPE_NONE_KHR)
		geom.sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_KHR)
		geom.geometryType(KHRAccelerationStructure.VK_GEOMETRY_TYPE_TRIANGLES_KHR)
		geom.flags(if (opaque) KHRAccelerationStructure.VK_GEOMETRY_OPAQUE_BIT_KHR else 0)
		geom.geometry().triangles(tris)
	}

	private fun queryBlasScratch(mesh: Mesh): Long = MemoryStack.stackPush().use { stack ->
		val geomCount = (if (mesh.opaqueTriCount > 0) 1 else 0) + (if (mesh.nonOpaqueTriCount > 0) 1 else 0)
		val geom = VkAccelerationStructureGeometryKHR.calloc(geomCount, stack)
		var gi = 0
		if (mesh.opaqueTriCount > 0) {
			fillTriangleGeom(stack, geom[gi], 0L, mesh.vertexCount, opaque = true)
			gi++
		}
		if (mesh.nonOpaqueTriCount > 0) {
			fillTriangleGeom(stack, geom[gi], 0L, mesh.vertexCount, opaque = false)
		}
		val info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(stack)
			.sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
			.type(KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
			.flags(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
			.mode(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
			.geometryCount(geomCount).pGeometries(geom)
		val counts = stack.ints(*IntArray(geomCount) { i ->
			if (mesh.opaqueTriCount > 0 && i == 0) mesh.opaqueTriCount else mesh.nonOpaqueTriCount
		})
		sizes(stack, info, counts).buildScratchSize()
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
			.flags(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
			.mode(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
			.geometryCount(1).pGeometries(geom)
		sizes(stack, info, instanceCount).buildScratchSize()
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


	private fun buildSectionMeshOwned(input: SectionAccelInput): Mesh {
		val accel = input.accel
		val vertFloats = max(accel.vertices.size, 3)
		val attrFloats = max(accel.attrs.size, NON_OPAQUE_ATTR_FLOATS)
		val vertBuf = MemoryUtil.memAlloc(vertFloats * 4).order(ByteOrder.LITTLE_ENDIAN)
		try {
			val attrBuf = MemoryUtil.memAlloc(attrFloats * 4).order(ByteOrder.LITTLE_ENDIAN)
			vertBuf.asFloatBuffer().put(accel.vertices)
			attrBuf.asFloatBuffer().put(accel.attrs)
			vertBuf.position(0).limit(accel.vertices.size * 4)
			attrBuf.position(0).limit(accel.attrs.size * 4)
			return Mesh(
				vertBuf,
				accel.vertices.size / 3,
				accel.opaqueTriCount,
				accel.nonOpaqueTriCount,
				attrBuf,
				accel.opaqueTriCount + accel.nonOpaqueTriCount,
			)
		} catch (failure: Throwable) {
			MemoryUtil.memFree(vertBuf)
			throw failure
		}
	}

	private fun freeMesh(mesh: Mesh) {
		MemoryUtil.memFree(mesh.vertices)
		MemoryUtil.memFree(mesh.attrs)
	}

	private fun translate(b: ByteBuffer, tx: Float, ty: Float, tz: Float) {
		b.putFloat(1f); b.putFloat(0f); b.putFloat(0f); b.putFloat(tx)
		b.putFloat(0f); b.putFloat(1f); b.putFloat(0f); b.putFloat(ty)
		b.putFloat(0f); b.putFloat(0f); b.putFloat(1f); b.putFloat(tz)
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

	private fun retire(obj: AutoCloseable?) {
		if (obj != null) retireQueue.retire(obj) { it.close() }
	}

	private fun retireBuffer(buf: DeviceBuffer?) {
		if (buf != null) retireQueue.retire(buf) { it.destroy(device) }
	}

	override fun close() {
		abandonUploads()
		context.waitForDeviceIdle()
		committedBlas.values.forEach { it.close() }; committedBlas.clear()
		committedTlas?.close(); committedTlas = null
		committedInstances?.destroy(device); committedInstances = null
		committedAttrs?.destroy(device); committedAttrs = null
		committedScratch?.destroy(device); committedScratch = null
		uploader.close()
		retireQueue.destroyAllNow()
		lastQuickStamp = Long.MIN_VALUE
		ready = false
	}

	private inner class BlasEntry(
		acceleration: AccelerationStructure,
		private val vertices: DeviceBuffer,
		val revision: Int,
		val attrCount: Int,
		val attrsDevice: DeviceBuffer?,
		val opaqueTriCount: Int,
		val triangleCount: Int,
		val debugBounds: AccelDebugBlas,
	) : AsEntry(acceleration) {
		override fun close() {
			super.close()
			vertices.destroy(device)
			attrsDevice?.destroy(device)
		}
	}

	private open inner class AsEntry(private val acceleration: AccelerationStructure) : AutoCloseable {
		val handle: Long get() = acceleration.handle()
		val address: Long get() = acceleration.deviceAddress()
		override fun close() = acceleration.destroy()
	}

	private class Mesh(
		val vertices: ByteBuffer,
		val vertexCount: Int,
		val opaqueTriCount: Int,
		val nonOpaqueTriCount: Int,
		val attrs: ByteBuffer,
		val attrCount: Int,
	)

	private class BlasRebuild(
		val key: Long,
		val mesh: Mesh,
		val revision: Int,
		val debugBounds: AccelDebugBlas,
	)
}
