package me.snowmii.lumina

import me.snowmii.vklib.api.VulkanContext
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkAccelerationStructureBuildGeometryInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureBuildRangeInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureBuildSizesInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureCreateInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureDeviceAddressInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureGeometryKHR
import org.lwjgl.vulkan.VkAccelerationStructureGeometryTrianglesDataKHR
import org.lwjgl.vulkan.VkBufferDeviceAddressInfo
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkDeviceOrHostAddressConstKHR
import org.lwjgl.vulkan.VkDeviceOrHostAddressKHR
import org.lwjgl.vulkan.VkMemoryBarrier
import org.lwjgl.vulkan.VkPhysicalDevice
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max

/**
 * Section BLASes + scene TLAS for compute rayQuery.
 * Opaque solids use VK_GEOMETRY_OPAQUE_BIT; cutout/translucent live in a second
 * non-opaque geometry with a parallel attr SSBO for any-hit shading.
 */
internal class SceneAcceleration(context: VulkanContext) : AutoCloseable {
	private val device: VkDevice = context.requireVkDevice()
	private val physicalDevice: VkPhysicalDevice = context.requireVkPhysicalDevice()
	private val blasBySection = HashMap<Long, BlasEntry>()
	private var tlas: AsEntry? = null
	private var instances: VulkanRtBuffers.DeviceBuffer? = null
	private var scratch: VulkanRtBuffers.DeviceBuffer? = null
	private var scratchBytes = 0L
	private var nonOpaqueAttrs: VulkanRtBuffers.DeviceBuffer? = null
	private var epoch = 0
	// ponytail: fixed 3-frame retire; fence wait if frames-in-flight grows
	private val retireQueue = ArrayList<Pair<Int, AutoCloseable>>()
	private var cameraOriginX = Int.MIN_VALUE
	private var cameraOriginY = Int.MIN_VALUE
	private var cameraOriginZ = Int.MIN_VALUE

	@Volatile var ready: Boolean = false; private set
	fun tlasHandle(): Long = tlas?.handle ?: 0L
	fun nonOpaqueAttrsHandle(): Long = nonOpaqueAttrs?.handle ?: 0L

	fun sync(inputs: List<SectionAccelInput>, cameraBlockX: Int, cameraBlockY: Int, cameraBlockZ: Int, cmd: VkCommandBuffer) {
		epoch++
		flushRetired()
		var originChanged = false
		if (cameraBlockX != cameraOriginX || cameraBlockY != cameraOriginY || cameraBlockZ != cameraOriginZ) {
			cameraOriginX = cameraBlockX
			cameraOriginY = cameraBlockY
			cameraOriginZ = cameraBlockZ
			originChanged = true
		}

		val keep = inputs.mapTo(HashSet()) { it.key }
		var dirty = false
		blasBySection.keys.filter { it !in keep }.forEach {
			retire(blasBySection.remove(it))
			dirty = true
		}

		// Size scratch before recording any builds so we never free scratch mid-CB.
		var maxScratch = scratchBytes
		val rebuilds = ArrayList<Pair<SectionAccelInput, Mesh>>()
		for (input in inputs) {
			val old = blasBySection[input.key]
			if (old != null && old.revision == input.revision) continue
			val mesh = buildMesh(input)
			if (mesh.opaqueTriCount + mesh.nonOpaqueTriCount == 0) {
				retire(blasBySection.remove(input.key))
				MemoryUtil.memFree(mesh.vertices)
				MemoryUtil.memFree(mesh.attrs)
				dirty = true
				continue
			}
			maxScratch = max(maxScratch, queryBlasScratch(mesh))
			rebuilds += input to mesh
		}
		if (rebuilds.isNotEmpty() || dirty || tlas == null) {
			if (rebuilds.isNotEmpty() || dirty) {
				maxScratch = max(maxScratch, queryTlasScratch(max(blasBySection.size + rebuilds.size, 1)))
			}
			ensureScratch(maxScratch)
		}

		for ((input, mesh) in rebuilds) {
			retire(blasBySection.remove(input.key))
			try {
				blasBySection[input.key] = buildBlas(mesh, input.revision, cmd)
			} finally {
				MemoryUtil.memFree(mesh.vertices)
				MemoryUtil.memFree(mesh.attrs)
			}
			dirty = true
		}
		if (dirty || tlas == null || originChanged) buildTlas(cmd)
		ready = tlas != null && blasBySection.isNotEmpty()
	}

	private fun buildTlas(cmd: VkCommandBuffer) {
		retire(tlas)
		tlas = null
		if (blasBySection.isEmpty()) {
			ready = false
			retireBuffer(nonOpaqueAttrs)
			nonOpaqueAttrs = null
			return
		}

		var attrFloats = 0
		for ((_, blas) in blasBySection) attrFloats += blas.attrCount * NON_OPAQUE_ATTR_FLOATS
		val attrBytes = max(attrFloats * 4L, 64L)
		retireBuffer(nonOpaqueAttrs)
		nonOpaqueAttrs = allocHost(
			attrBytes,
			VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
		)
		val attrHost = MemoryUtil.memAlloc(attrBytes.toInt())
		val attrBaseByKey = HashMap<Long, Int>()
		try {
			attrHost.order(ByteOrder.LITTLE_ENDIAN)
			var triBase = 0
			for ((key, blas) in blasBySection) {
				attrBaseByKey[key] = triBase
				if (blas.attrCount > 0) {
					val src = blas.attrs!!.duplicate().order(ByteOrder.LITTLE_ENDIAN)
					while (src.hasRemaining()) attrHost.putFloat(src.float)
					triBase += blas.attrCount
				}
			}
			while (attrHost.hasRemaining()) attrHost.put(0)
			attrHost.flip()
			nonOpaqueAttrs!!.write(device, attrHost)
		} finally {
			MemoryUtil.memFree(attrHost)
		}

		val bytes = blasBySection.size * 64
		retireBuffer(instances)
		instances = allocHost(
			bytes.toLong(),
			VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT or
				KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR or
				VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
		)
		val host = MemoryUtil.memAlloc(bytes)
		try {
			host.order(ByteOrder.LITTLE_ENDIAN)
			for ((key, blas) in blasBySection) {
				// Absolute BLAS -> camera-block-relative TLAS (matches software ray space).
				translate(host, -cameraOriginX.toFloat(), -cameraOriginY.toFloat(), -cameraOriginZ.toFloat())
				val attrBase = attrBaseByKey[key] ?: 0
				host.putInt((0xFF shl 24) or (attrBase and 0xFFFFFF))
				host.putInt(
					KHRAccelerationStructure.VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR shl 24,
				)
				host.putLong(blas.address)
			}
			host.flip()
			instances!!.write(device, host)
		} finally {
			MemoryUtil.memFree(host)
		}

		MemoryStack.stackPush().use { stack ->
			val geom = VkAccelerationStructureGeometryKHR.calloc(1, stack)
			geom[0].sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_KHR)
			geom[0].geometryType(KHRAccelerationStructure.VK_GEOMETRY_TYPE_INSTANCES_KHR)
			// Opacity comes from BLAS geometry flags (cutout/glass must stay non-opaque).
			geom[0].flags(0)
			geom[0].geometry().instances()
				.sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_INSTANCES_DATA_KHR)
				.arrayOfPointers(false)
				.data(VkDeviceOrHostAddressConstKHR.calloc(stack).deviceAddress(bufferAddress(instances!!.handle)))

			val info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack)
			info[0].sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
				.type(KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR)
				.flags(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
				.mode(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
				.geometryCount(1).pGeometries(geom)

			val sizes = sizes(stack, info[0], blasBySection.size)
			ensureScratch(sizes.buildScratchSize())
			val storage = allocDevice(
				sizes.accelerationStructureSize(),
				KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR or
					VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
			)
			val handle = createAs(
				storage.handle,
				sizes.accelerationStructureSize(),
				KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR,
			)
			info[0].dstAccelerationStructure(handle)
			info[0].scratchData(VkDeviceOrHostAddressKHR.calloc(stack).deviceAddress(bufferAddress(scratch!!.handle)))
			val range = VkAccelerationStructureBuildRangeInfoKHR.calloc(1, stack)
			range[0].primitiveCount(blasBySection.size).primitiveOffset(0).firstVertex(0).transformOffset(0)
			KHRAccelerationStructure.vkCmdBuildAccelerationStructuresKHR(cmd, info, stack.pointers(range.address()))
			barrier(cmd)
			tlas = AsEntry(handle, storage, asAddress(handle))
		}
	}

	private fun buildBlas(mesh: Mesh, revision: Int, cmd: VkCommandBuffer): BlasEntry {
		val vbo = allocHost(
			mesh.vertices.remaining().toLong(),
			VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT or
				KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR or
				VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
		)
		vbo.write(device, mesh.vertices)
		val attrsCopy = if (mesh.attrCount > 0) {
			val copy = MemoryUtil.memAlloc(mesh.attrs.remaining()).order(ByteOrder.LITTLE_ENDIAN)
			MemoryUtil.memCopy(MemoryUtil.memAddress(mesh.attrs), MemoryUtil.memAddress(copy), mesh.attrs.remaining().toLong())
			copy.limit(mesh.attrs.remaining())
			copy
		} else {
			null
		}
		MemoryStack.stackPush().use { stack ->
			val geomCount = (if (mesh.opaqueTriCount > 0) 1 else 0) + (if (mesh.nonOpaqueTriCount > 0) 1 else 0)
			val geom = VkAccelerationStructureGeometryKHR.calloc(geomCount, stack)
			var gi = 0
			if (mesh.opaqueTriCount > 0) {
				fillTriangleGeom(stack, geom[gi], bufferAddress(vbo.handle), mesh.vertexCount, opaque = true)
				gi++
			}
			if (mesh.nonOpaqueTriCount > 0) {
				fillTriangleGeom(stack, geom[gi], bufferAddress(vbo.handle), mesh.vertexCount, opaque = false)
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
			val storage = allocDevice(
				sizes.accelerationStructureSize(),
				KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR or
					VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
			)
			val handle = createAs(
				storage.handle,
				sizes.accelerationStructureSize(),
				KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR,
			)
			info[0].dstAccelerationStructure(handle)
			info[0].scratchData(VkDeviceOrHostAddressKHR.calloc(stack).deviceAddress(bufferAddress(scratch!!.handle)))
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
			for (i in 0 until geomCount) {
				pRanges.put(i, range.address(i))
			}
			KHRAccelerationStructure.vkCmdBuildAccelerationStructuresKHR(cmd, info, pRanges)
			barrier(cmd)
			return BlasEntry(handle, storage, vbo, asAddress(handle), revision, mesh.attrCount, attrsCopy)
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

	private fun buildMesh(input: SectionAccelInput): Mesh {
		val opaque = ArrayList<Float>(4096)
		val nonOpaque = ArrayList<Float>(1024)
		val attrs = ArrayList<Float>(1024)
		val ox = input.sectionX * 16; val oy = input.sectionY * 16; val oz = input.sectionZ * 16
		fun solid(x: Int, y: Int, z: Int) =
			x in 0 until 16 && y in 0 until 16 && z in 0 until 16 && input.cells[x + y * 16 + z * 256].toInt() != 0
		fun q(
			dst: ArrayList<Float>,
			ax: Float, ay: Float, az: Float,
			bx: Float, by: Float, bz: Float,
			cx: Float, cy: Float, cz: Float,
			dx: Float, dy: Float, dz: Float,
		) {
			dst += ax; dst += ay; dst += az; dst += bx; dst += by; dst += bz; dst += cx; dst += cy; dst += cz
			dst += ax; dst += ay; dst += az; dst += cx; dst += cy; dst += cz; dst += dx; dst += dy; dst += dz
		}
		for (z in 0 until 16) for (y in 0 until 16) for (x in 0 until 16) {
			if (!solid(x, y, z)) continue
			val wx = (ox + x).toFloat(); val wy = (oy + y).toFloat(); val wz = (oz + z).toFloat()
			if (!solid(x - 1, y, z)) q(opaque, wx, wy, wz, wx, wy, wz + 1f, wx, wy + 1f, wz + 1f, wx, wy + 1f, wz)
			if (!solid(x + 1, y, z)) q(opaque, wx + 1f, wy, wz, wx + 1f, wy + 1f, wz, wx + 1f, wy + 1f, wz + 1f, wx + 1f, wy, wz + 1f)
			if (!solid(x, y - 1, z)) q(opaque, wx, wy, wz, wx + 1f, wy, wz, wx + 1f, wy, wz + 1f, wx, wy, wz + 1f)
			if (!solid(x, y + 1, z)) q(opaque, wx, wy + 1f, wz, wx, wy + 1f, wz + 1f, wx + 1f, wy + 1f, wz + 1f, wx + 1f, wy + 1f, wz)
			if (!solid(x, y, z - 1)) q(opaque, wx, wy, wz, wx, wy + 1f, wz, wx + 1f, wy + 1f, wz, wx + 1f, wy, wz)
			if (!solid(x, y, z + 1)) q(opaque, wx, wy, wz + 1f, wx + 1f, wy, wz + 1f, wx + 1f, wy + 1f, wz + 1f, wx, wy + 1f, wz + 1f)
		}
		var o = 0
		while (o + 24 <= input.triangles.size) {
			val material = input.triangles[o + 7]
			val dst = if (material < 0.5f) opaque else nonOpaque
			repeat(3) { v ->
				val b = o + v * 8
				dst += input.triangles[b] + ox; dst += input.triangles[b + 1] + oy; dst += input.triangles[b + 2] + oz
			}
			if (material >= 0.5f) {
				attrs += material
				attrs += 0f
				repeat(3) { v ->
					val b = o + v * 8
					attrs += input.triangles[b + 3] // u
					attrs += input.triangles[b + 4] // v
				}
				repeat(3) { v ->
					val b = o + v * 8
					attrs += input.triangles[b + 5] // packed rgb
				}
				repeat(3) { v ->
					val b = o + v * 8
					attrs += input.triangles[b + 6] // alpha
				}
				attrs += 0f
				attrs += 0f
			}
			o += 24
		}
		val opaqueTris = opaque.size / 9
		val nonOpaqueTris = nonOpaque.size / 9
		val verts = opaque + nonOpaque
		val vertBuf = MemoryUtil.memAlloc(max(verts.size, 3) * 4).order(ByteOrder.LITTLE_ENDIAN)
		verts.forEach { vertBuf.putFloat(it) }; vertBuf.flip()
		val attrBuf = MemoryUtil.memAlloc(max(attrs.size, NON_OPAQUE_ATTR_FLOATS) * 4).order(ByteOrder.LITTLE_ENDIAN)
		attrs.forEach { attrBuf.putFloat(it) }; attrBuf.flip()
		return Mesh(vertBuf, verts.size / 3, opaqueTris, nonOpaqueTris, attrBuf, nonOpaqueTris)
	}

	private fun translate(b: ByteBuffer, tx: Float, ty: Float, tz: Float) {
		b.putFloat(1f); b.putFloat(0f); b.putFloat(0f); b.putFloat(tx)
		b.putFloat(0f); b.putFloat(1f); b.putFloat(0f); b.putFloat(ty)
		b.putFloat(0f); b.putFloat(0f); b.putFloat(1f); b.putFloat(tz)
	}

	private fun createAs(buffer: Long, size: Long, type: Int): Long = MemoryStack.stackPush().use { stack ->
		val info = VkAccelerationStructureCreateInfoKHR.calloc(stack)
			.sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_CREATE_INFO_KHR)
			.buffer(buffer).size(size).type(type)
		val out = stack.mallocLong(1)
		VulkanRtBuffers.checkVk(KHRAccelerationStructure.vkCreateAccelerationStructureKHR(device, info, null, out), "createAS")
		out.get(0)
	}

	private fun asAddress(handle: Long): Long = MemoryStack.stackPush().use { stack ->
		val info = VkAccelerationStructureDeviceAddressInfoKHR.calloc(stack)
			.sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_DEVICE_ADDRESS_INFO_KHR)
			.accelerationStructure(handle)
		KHRAccelerationStructure.vkGetAccelerationStructureDeviceAddressKHR(device, info)
	}

	private fun bufferAddress(buffer: Long): Long = MemoryStack.stackPush().use { stack ->
		val info = VkBufferDeviceAddressInfo.calloc(stack)
			.sType(VK12.VK_STRUCTURE_TYPE_BUFFER_DEVICE_ADDRESS_INFO)
			.buffer(buffer)
		VK12.vkGetBufferDeviceAddress(device, info)
	}

	private fun barrier(cmd: VkCommandBuffer) = MemoryStack.stackPush().use { stack ->
		val b = VkMemoryBarrier.calloc(1, stack)
		b[0].sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER)
		b[0].srcAccessMask(KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR)
		b[0].dstAccessMask(
			KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR or
				KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR or
				VK10.VK_ACCESS_SHADER_READ_BIT,
		)
		VK10.vkCmdPipelineBarrier(
			cmd,
			KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
			KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR or
				VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
			0, b, null, null,
		)
	}

	private fun ensureScratch(needed: Long) {
		if (scratch != null && scratchBytes >= needed) return
		val old = scratch
		scratchBytes = max(needed, max(scratchBytes * 2, 256L * 1024L))
		scratch = allocDevice(
			scratchBytes,
			VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT,
		)
		retireBuffer(old)
	}

	private fun allocHost(size: Long, usage: Int) = VulkanRtBuffers.DeviceBuffer.create(
		device, physicalDevice, max(size, 256L), usage,
		VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
		deviceAddress = true,
	)

	private fun allocDevice(size: Long, usage: Int) = VulkanRtBuffers.DeviceBuffer.create(
		device, physicalDevice, max(size, 256L), usage,
		VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
		deviceAddress = true,
	)

	private fun retire(obj: AutoCloseable?) {
		if (obj != null) retireQueue += (epoch + 3) to obj
	}

	private fun retireBuffer(buf: VulkanRtBuffers.DeviceBuffer?) {
		if (buf != null) retireQueue += (epoch + 3) to AutoCloseable { buf.destroy(device) }
	}

	private fun flushRetired() {
		val it = retireQueue.iterator()
		while (it.hasNext()) {
			val (at, obj) = it.next()
			if (epoch >= at) {
				obj.close()
				it.remove()
			}
		}
	}

	override fun close() {
		blasBySection.values.forEach { it.close() }; blasBySection.clear()
		tlas?.close(); tlas = null
		instances?.destroy(device); instances = null
		nonOpaqueAttrs?.destroy(device); nonOpaqueAttrs = null
		scratch?.destroy(device); scratch = null
		retireQueue.forEach { it.second.close() }; retireQueue.clear()
		ready = false
	}

	private inner class BlasEntry(
		handle: Long,
		storage: VulkanRtBuffers.DeviceBuffer,
		private val vertices: VulkanRtBuffers.DeviceBuffer,
		address: Long,
		val revision: Int,
		val attrCount: Int,
		val attrs: ByteBuffer?,
	) : AsEntry(handle, storage, address) {
		override fun close() {
			super.close()
			vertices.destroy(device)
			attrs?.let { MemoryUtil.memFree(it) }
		}
	}

	private open inner class AsEntry(
		val handle: Long,
		private val storage: VulkanRtBuffers.DeviceBuffer,
		val address: Long,
	) : AutoCloseable {
		override fun close() {
			KHRAccelerationStructure.vkDestroyAccelerationStructureKHR(device, handle, null)
			storage.destroy(device)
		}
	}

	private class Mesh(
		val vertices: ByteBuffer,
		val vertexCount: Int,
		val opaqueTriCount: Int,
		val nonOpaqueTriCount: Int,
		val attrs: ByteBuffer,
		val attrCount: Int,
	)

	companion object {
		const val NON_OPAQUE_ATTR_FLOATS = 16
	}
}
