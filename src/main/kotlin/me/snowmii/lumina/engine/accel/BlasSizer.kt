package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.vk.VulkanAlignments
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkAccelerationStructureBuildGeometryInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureBuildSizesInfoKHR
import org.lwjgl.vulkan.VkAccelerationStructureGeometryKHR
import org.lwjgl.vulkan.VkAccelerationStructureGeometryTrianglesDataKHR
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkDeviceOrHostAddressConstKHR
import org.lwjgl.vulkan.VkPhysicalDevice
import kotlin.math.max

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
        .vertexStride(12)
        .maxVertex(max(maxVertex, 0))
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

    @Volatile
    var activePhysicalDevice: VkPhysicalDevice? = null
        private set

    @Volatile
    var activeAlignments: VulkanAlignments? = null
        private set

    fun setContext(device: VkDevice, physicalDevice: VkPhysicalDevice, alignments: VulkanAlignments) {
        activeDevice = device
        activePhysicalDevice = physicalDevice
        activeAlignments = alignments
    }

    val micromapsEnabled: Boolean get() = activeDevice?.capabilities?.VK_EXT_opacity_micromap == true

    fun clear() {
        activeDevice = null
        activePhysicalDevice = null
        activeAlignments = null
    }

    fun querySizing(
        counts: IntArray,
        opaqueTriCount: Int,
        opacity: OpacityMicromapData = OpacityMicromapData.EMPTY,
        micromapHandle: Long = 0L,
    ): BlasSizing {
        val dev = activeDevice ?: return BlasSizing(counts.sum() * 64L, counts.sum() * 64L)
        return MemoryStack.stackPush().use { stack ->
            val geom = VkAccelerationStructureGeometryKHR.calloc(counts.size, stack)
            val sum = counts.sum()
            for (i in counts.indices) {
                fillTriangleGeom(
                    stack,
                    geom[i],
                    0L,
                    max(sum * 3 - 1, 0),
                    opaque = i == 0 && opaqueTriCount > 0,
                )
                attachOpacityMicromap(stack, geom[i].geometry().triangles(), opacity, i, micromapHandle, 0L)
            }
            val info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(stack)
                .sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
                .type(KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
                .flags(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
                .mode(KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
                .geometryCount(counts.size)
                .pGeometries(geom)
            val sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack)
                .sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_SIZES_INFO_KHR)
            KHRAccelerationStructure.vkGetAccelerationStructureBuildSizesKHR(
                dev,
                KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR,
                info,
                stack.ints(*counts),
                sizes,
            )
            val micromap = queryMicromapSizing(dev, opacity)
            BlasSizing(max(sizes.buildScratchSize(), micromap.scratchBytes),
                sizes.accelerationStructureSize(), micromap.storageBytes)
        }
    }

    fun computeCost(
        prepared: PreparedBlas,
        fallbackRecordWords: Int,
        sizing: BlasSizing,
        opacity: OpacityMicromapData = OpacityMicromapData.EMPTY,
    ): AccelerationBuildCost {
        val alignments = activeAlignments
        val addressAlignment = alignments?.bufferDeviceAddress() ?: 64L
        val storageAlignment = alignments?.accelerationStructureStorage() ?: 256L
        val scratchAlignment = alignments?.scratch() ?: 128L
        val vertices = budgetAligned(prepared.vertices.size.toLong() * Float.SIZE_BYTES, addressAlignment)
        val metadata = budgetAligned(fallbackRecordWords.toLong() * Int.SIZE_BYTES, addressAlignment)
        return AccelerationBuildCost(
            triangles = prepared.triangleCount,
            stagingBytes = vertices + metadata + opacity.uploadBytes,
            expandedVertexBytes = vertices + opacity.uploadBytes,
            metadataBytes = metadata,
            accelerationStorageBytes = budgetAligned(sizing.storageBytes, storageAlignment) +
                budgetAligned(sizing.micromapStorageBytes, OpacityMicromapData.ALIGNMENT),
            instanceBytes = 0L,
            scratchBytes = budgetAligned(sizing.scratchBytes, scratchAlignment),
        )
    }
}
