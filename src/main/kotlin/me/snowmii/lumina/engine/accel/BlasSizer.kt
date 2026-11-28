package me.snowmii.lumina.engine.accel

import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkAccelerationStructureBuildGeometryInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureBuildSizesInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureGeometryKHR
import org.lwjgl.vulkan.VkAccelerationStructureGeometryTrianglesDataKHR
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkDeviceOrHostAddressConstKHR

/** Sizing and building must pass identical flags; compaction needs ALLOW_COMPACTION at build time. */
internal const val TERRAIN_BLAS_BUILD_FLAGS = KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR or
    KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_COMPACTION_BIT_KHR
internal const val DYNAMIC_BLAS_BUILD_FLAGS = KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_BUILD_BIT_KHR
internal const val STATIC_FEATURE_BLAS_BUILD_FLAGS = KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR

internal fun fillTriangleGeom(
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
        .vertexStride(TerrainLayout.VERTEX_BYTES)
        .maxVertex(maxOf(maxVertex, 0))
        .indexType(KHRAccelerationStructure.VK_INDEX_TYPE_NONE_KHR)
    geom.sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_GEOMETRY_KHR)
    geom.geometryType(KHRAccelerationStructure.VK_GEOMETRY_TYPE_TRIANGLES_KHR)
    geom.flags(
        if (opaque) KHRAccelerationStructure.VK_GEOMETRY_OPAQUE_BIT_KHR
        else KHRAccelerationStructure.VK_GEOMETRY_NO_DUPLICATE_ANY_HIT_INVOCATION_BIT_KHR
    )
    geom.geometry().triangles(tris)
}

internal object BlasSizer {
    @Volatile
    var activeDevice: VkDevice? = null
        private set

    fun setContext(device: VkDevice) {
        activeDevice = device
    }

    val micromapsEnabled: Boolean get() = activeDevice?.capabilities?.VK_EXT_opacity_micromap == true

    fun clear() {
        activeDevice = null
    }

    fun querySizing(
        geometries: List<BlasGeometry>,
        opacity: OpacityMicromapData = OpacityMicromapData.EMPTY,
        micromapHandle: Long = 0L,
        flags: Int = TERRAIN_BLAS_BUILD_FLAGS,
        stackOverride: MemoryStack? = null,
    ): BlasSizing {
        if (geometries.isEmpty()) return BlasSizing.EMPTY
        val dev = checkNotNull(activeDevice) { "Non-empty terrain BLAS sizing requires a Vulkan device" }
        return (stackOverride?.push() ?: MemoryStack.stackPush()).use { stack ->
            val geom = VkAccelerationStructureGeometryKHR.calloc(geometries.size, stack)
            val counts = stack.mallocInt(geometries.size)
            for ((i, geometry) in geometries.withIndex()) {
                fillTriangleGeom(
                    stack,
                    geom[i],
                    0L,
                    geometry.triangleCount * TerrainLayout.VERTICES_PER_TRIANGLE - 1,
                    opaque = geometry.opaque,
                )
                counts.put(i, geometry.triangleCount)
                attachOpacityMicromap(stack, geom[i].geometry().triangles(), opacity, i, micromapHandle, 0L)
            }
            val info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(stack)
                .sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
                .type(KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
                .flags(flags)
                .mode(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
                .geometryCount(geometries.size)
                .pGeometries(geom)
            val sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack)
                .sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_SIZES_INFO_KHR)
            KHRAccelerationStructure.vkGetAccelerationStructureBuildSizesKHR(
                dev,
                KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR,
                info,
                counts,
                sizes,
            )
            val micromap = queryMicromapSizing(dev, opacity)
            BlasSizing(maxOf(sizes.buildScratchSize(), micromap.scratchBytes),
                sizes.accelerationStructureSize(), micromap.storageBytes)
        }
    }
}
