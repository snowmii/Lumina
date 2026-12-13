package me.snowmii.lumina.vk.accel

import me.snowmii.lumina.vk.memory.GrowableStack
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkAccelerationStructureBuildGeometryInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureBuildRangeInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureBuildSizesInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureGeometryKHR
import org.lwjgl.vulkan.VkAccelerationStructureGeometryTrianglesDataKHR
import org.lwjgl.vulkan.VkAccelerationStructureTrianglesOpacityMicromapEXT
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkDeviceOrHostAddressConstKHR
import org.lwjgl.vulkan.VkDeviceOrHostAddressKHR
import org.lwjgl.vulkan.VkMicromapUsageEXT
import java.nio.IntBuffer
import org.lwjgl.vulkan.KHRAccelerationStructure as AS

private const val VERTICES_PER_TRIANGLE = 3
private const val BUILD_BATCH_SIZE = 32
private const val STRUCT_ALIGNMENT = Long.SIZE_BYTES

private val BUILD_STACK_BYTES = listOf(
    VkAccelerationStructureBuildGeometryInfoKHR.SIZEOF, VkDeviceOrHostAddressKHR.SIZEOF, Long.SIZE_BYTES,
).sumOf { it + STRUCT_ALIGNMENT }
private val GEOMETRY_STACK_BYTES = listOf(
    VkAccelerationStructureGeometryKHR.SIZEOF, VkAccelerationStructureBuildRangeInfoKHR.SIZEOF,
    VkAccelerationStructureGeometryTrianglesDataKHR.SIZEOF, VkDeviceOrHostAddressConstKHR.SIZEOF,
    VkAccelerationStructureTrianglesOpacityMicromapEXT.SIZEOF, VkMicromapUsageEXT.SIZEOF,
).sumOf { it + STRUCT_ALIGNMENT }

/** One run of non-indexed triangles inside a bottom-level structure. */
interface TriangleRange {
    val triangleCount: Int
    val opaque: Boolean
}

/** Chains extra per-geometry data, such as an opacity micromap, onto a triangle geometry. */
fun interface TriangleExtension {
    fun attach(
        stack: MemoryStack,
        triangles: VkAccelerationStructureGeometryTrianglesDataKHR,
        geometry: Int,
        firstTriangle: Int,
    )
}

/**
 * A bottom-level build whose geometries read consecutive float3 vertices starting at [positions]; it refits
 * [refitSource] instead when one is given, which needs the same geometries and ALLOW_UPDATE in [flags].
 */
class TriangleBlasBuild(
    val destination: Long,
    val geometries: List<TriangleRange>,
    val positions: Long,
    val scratch: Long,
    val flags: Int,
    val extension: TriangleExtension? = null,
    val refitSource: Long = VK10.VK_NULL_HANDLE,
)

class AccelerationSizes(val structure: Long, val buildScratch: Long, val updateScratch: Long)

fun fillTriangleGeometry(
    stack: MemoryStack,
    geometry: VkAccelerationStructureGeometryKHR,
    vertexAddress: Long,
    vertexStride: Long,
    maxVertex: Int,
    opaque: Boolean,
) {
    val triangles = VkAccelerationStructureGeometryTrianglesDataKHR.calloc(stack)
        .sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_TRIANGLES_DATA_KHR)
        .vertexFormat(VK10.VK_FORMAT_R32G32B32_SFLOAT)
        .vertexData(VkDeviceOrHostAddressConstKHR.calloc(stack).deviceAddress(vertexAddress))
        .vertexStride(vertexStride)
        .maxVertex(maxOf(maxVertex, 0))
        .indexType(AS.VK_INDEX_TYPE_NONE_KHR)
    geometry.sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_KHR)
        .geometryType(AS.VK_GEOMETRY_TYPE_TRIANGLES_KHR)
        .flags(
            if (opaque) AS.VK_GEOMETRY_OPAQUE_BIT_KHR
            else AS.VK_GEOMETRY_NO_DUPLICATE_ANY_HIT_INVOCATION_BIT_KHR,
        )
    geometry.geometry().triangles(triangles)
}

/** Native stack needed by [triangleBlasSizes] for [geometryCount] geometries. */
fun triangleBlasSizingStackBytes(geometryCount: Int): Int =
    BUILD_STACK_BYTES + VkAccelerationStructureBuildSizesInfoKHR.SIZEOF + STRUCT_ALIGNMENT +
        geometryCount * (GEOMETRY_STACK_BYTES + Int.SIZE_BYTES)

fun triangleBlasSizes(
    device: VkDevice,
    stack: MemoryStack,
    geometries: List<TriangleRange>,
    vertexStride: Long,
    flags: Int,
    extension: TriangleExtension? = null,
): AccelerationSizes = stack.push().use { frame ->
    val filled = VkAccelerationStructureGeometryKHR.calloc(geometries.size, frame)
    val counts = frame.mallocInt(geometries.size)
    var firstTriangle = 0
    for ((index, geometry) in geometries.withIndex()) {
        fillTriangleGeometry(
            frame, filled[index], 0L, vertexStride,
            geometry.triangleCount * VERTICES_PER_TRIANGLE - 1, geometry.opaque,
        )
        counts.put(index, geometry.triangleCount)
        extension?.attach(frame, filled[index].geometry().triangles(), index, firstTriangle)
        firstTriangle += geometry.triangleCount
    }
    querySizes(device, frame, blasInfo(frame, filled, flags), counts)
}

fun VkCommandBuffer.buildTriangleBlases(builds: List<TriangleBlasBuild>, vertexStride: Long, stack: GrowableStack) {
    for (batch in builds.chunked(BUILD_BATCH_SIZE)) {
        val bytes = batch.sumOf { BUILD_STACK_BYTES + it.geometries.size * GEOMETRY_STACK_BYTES }
        stack.ofAtLeast(bytes).push().use { frame -> buildBatch(frame, batch, vertexStride) }
    }
}

private fun VkCommandBuffer.buildBatch(stack: MemoryStack, builds: List<TriangleBlasBuild>, vertexStride: Long) {
    val infos = VkAccelerationStructureBuildGeometryInfoKHR.calloc(builds.size, stack)
    val ranges = stack.mallocPointer(builds.size)
    for ((index, build) in builds.withIndex()) {
        val layout = build.geometries
        val geometries = VkAccelerationStructureGeometryKHR.calloc(layout.size, stack)
        val buildRanges = VkAccelerationStructureBuildRangeInfoKHR.calloc(layout.size, stack)
        var firstTriangle = 0
        for ((geometry, range) in layout.withIndex()) {
            val firstVertex = firstTriangle * VERTICES_PER_TRIANGLE
            fillTriangleGeometry(
                stack, geometries[geometry], build.positions + firstVertex * vertexStride, vertexStride,
                range.triangleCount * VERTICES_PER_TRIANGLE - 1, range.opaque,
            )
            build.extension?.attach(stack, geometries[geometry].geometry().triangles(), geometry, firstTriangle)
            buildRanges[geometry].primitiveCount(range.triangleCount)
            firstTriangle += range.triangleCount
        }
        fillBlasInfo(infos[index], geometries, build.flags)
        if (build.refitSource != VK10.VK_NULL_HANDLE) {
            infos[index].mode(AS.VK_BUILD_ACCELERATION_STRUCTURE_MODE_UPDATE_KHR).srcAccelerationStructure(build.refitSource)
        }
        infos[index].dstAccelerationStructure(build.destination)
            .scratchData(VkDeviceOrHostAddressKHR.calloc(stack).deviceAddress(build.scratch))
        ranges.put(index, buildRanges.address())
    }
    AS.vkCmdBuildAccelerationStructuresKHR(this, infos, ranges)
}

/** A bottom-level structure holding one procedural bounding box read from [address]. */
class BoxBlas(private val address: Long, private val stride: Long, private val flags: Int) {
    fun sizes(device: VkDevice): AccelerationSizes = MemoryStack.stackPush().use { stack ->
        querySizes(device, stack, info(stack), stack.ints(1))
    }

    fun build(command: VkCommandBuffer, destination: Long, scratch: Long) {
        MemoryStack.stackPush().use { stack ->
            val info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack)
            info.put(0, info(stack))
            info[0].dstAccelerationStructure(destination)
                .scratchData(VkDeviceOrHostAddressKHR.calloc(stack).deviceAddress(scratch))
            buildOne(command, stack, info, 1)
        }
    }

    private fun info(stack: MemoryStack): VkAccelerationStructureBuildGeometryInfoKHR {
        val geometry = VkAccelerationStructureGeometryKHR.calloc(1, stack)
        geometry[0].sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_KHR)
            .geometryType(AS.VK_GEOMETRY_TYPE_AABBS_KHR).flags(0)
        geometry[0].geometry().aabbs()
            .sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_AABBS_DATA_KHR)
            .data(VkDeviceOrHostAddressConstKHR.calloc(stack).deviceAddress(address))
            .stride(stride)
        return blasInfo(stack, geometry, flags)
    }
}

fun tlasSizes(device: VkDevice, instanceCount: Int, flags: Int): AccelerationSizes =
    MemoryStack.stackPush().use { stack ->
        querySizes(device, stack, tlasInfo(stack, 0L, flags)[0], stack.ints(instanceCount))
    }

/** Builds a top-level structure, or refits it from [updateSource] when one is given. */
fun VkCommandBuffer.buildTlas(
    destination: Long,
    instances: Long,
    instanceCount: Int,
    scratch: Long,
    flags: Int,
    updateSource: Long = VK10.VK_NULL_HANDLE,
) {
    MemoryStack.stackPush().use { stack ->
        val info = tlasInfo(stack, instances, flags)
        info[0].mode(
            if (updateSource != VK10.VK_NULL_HANDLE) AS.VK_BUILD_ACCELERATION_STRUCTURE_MODE_UPDATE_KHR
            else AS.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR,
        )
            .srcAccelerationStructure(updateSource)
            .dstAccelerationStructure(destination)
            .scratchData(VkDeviceOrHostAddressKHR.calloc(stack).deviceAddress(scratch))
        buildOne(this, stack, info, instanceCount)
    }
}

private fun tlasInfo(
    stack: MemoryStack,
    instances: Long,
    flags: Int,
): VkAccelerationStructureBuildGeometryInfoKHR.Buffer {
    val geometry = VkAccelerationStructureGeometryKHR.calloc(1, stack)
    geometry[0].sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_KHR)
        .geometryType(AS.VK_GEOMETRY_TYPE_INSTANCES_KHR)
    geometry[0].geometry().instances()
        .sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_INSTANCES_DATA_KHR)
        .arrayOfPointers(false)
        .data(VkDeviceOrHostAddressConstKHR.calloc(stack).deviceAddress(instances))
    val info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack)
    info[0].sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
        .type(AS.VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR)
        .flags(flags)
        .mode(AS.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
        .geometryCount(1).pGeometries(geometry)
    return info
}

private fun blasInfo(stack: MemoryStack, geometries: VkAccelerationStructureGeometryKHR.Buffer, flags: Int) =
    VkAccelerationStructureBuildGeometryInfoKHR.calloc(stack).also { fillBlasInfo(it, geometries, flags) }

private fun fillBlasInfo(
    info: VkAccelerationStructureBuildGeometryInfoKHR,
    geometries: VkAccelerationStructureGeometryKHR.Buffer,
    flags: Int,
) {
    info.sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
        .type(AS.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
        .flags(flags)
        .mode(AS.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
        .geometryCount(geometries.remaining())
        .pGeometries(geometries)
}

private fun querySizes(
    device: VkDevice,
    stack: MemoryStack,
    info: VkAccelerationStructureBuildGeometryInfoKHR,
    primitiveCounts: IntBuffer,
): AccelerationSizes {
    val sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack)
        .sType(AS.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_SIZES_INFO_KHR)
    AS.vkGetAccelerationStructureBuildSizesKHR(
        device, AS.VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR, info, primitiveCounts, sizes,
    )
    return AccelerationSizes(sizes.accelerationStructureSize(), sizes.buildScratchSize(), sizes.updateScratchSize())
}

private fun buildOne(
    command: VkCommandBuffer,
    stack: MemoryStack,
    info: VkAccelerationStructureBuildGeometryInfoKHR.Buffer,
    primitiveCount: Int,
) {
    val range = VkAccelerationStructureBuildRangeInfoKHR.calloc(1, stack)
    range[0].primitiveCount(primitiveCount)
    AS.vkCmdBuildAccelerationStructuresKHR(command, info, stack.pointers(range.address()))
}
