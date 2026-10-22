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
    private const val DYNAMIC_SIZING_CACHE_ENTRIES = 256
    private val dynamicSizingCache = object : LinkedHashMap<Int, BlasSizing>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, BlasSizing>): Boolean =
            size > DYNAMIC_SIZING_CACHE_ENTRIES
    }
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
        MemoryStack.stackPush().use { stack ->
            val opacity = org.lwjgl.vulkan.VkPhysicalDeviceOpacityMicromapPropertiesEXT.calloc(stack)
                .sType(org.lwjgl.vulkan.EXTOpacityMicromap.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_OPACITY_MICROMAP_PROPERTIES_EXT)
            val properties = org.lwjgl.vulkan.VkPhysicalDeviceProperties2.calloc(stack)
                .sType(org.lwjgl.vulkan.VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2).pNext(opacity.address())
            org.lwjgl.vulkan.VK11.vkGetPhysicalDeviceProperties2(physicalDevice, properties)
            check(opacity.maxOpacity4StateSubdivisionLevel() >= OpacityMicromapData.LEVEL) {
                "Lumina requires four-state opacity micromaps at subdivision level ${OpacityMicromapData.LEVEL}"
            }
        }
        synchronized(dynamicSizingCache) {
            dynamicSizingCache.clear()
            activeDevice = device
            activePhysicalDevice = physicalDevice
            activeAlignments = alignments
        }
    }

    fun clear() {
        synchronized(dynamicSizingCache) {
            dynamicSizingCache.clear()
            activeDevice = null
            activePhysicalDevice = null
            activeAlignments = null
        }
    }

    /** Dynamic batches have one non-opaque geometry, fast-build flags and no micromap. */
    fun queryDynamicSizing(triangleCount: Int): BlasSizing = synchronized(dynamicSizingCache) {
        if (activeDevice == null) return@synchronized querySizing(intArrayOf(triangleCount), 0, fastBuild = true)
        dynamicSizingCache.getOrPut(triangleCount) {
            querySizing(intArrayOf(triangleCount), 0, fastBuild = true)
        }
    }

    fun querySizing(
        counts: IntArray,
        opaqueTriCount: Int,
        geometrySources: List<BlasGeometrySource> = emptyList(),
        opacity: OpacityMicromapData = OpacityMicromapData.EMPTY,
        micromapHandle: Long = 0L,
        fastBuild: Boolean = false,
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
                    opaque = geometrySources.getOrNull(i)?.opaque ?: (i == 0 && opaqueTriCount > 0),
                )
                attachOpacityMicromap(stack, geom[i].geometry().triangles(), opacity, i, micromapHandle, 0L)
            }
            val info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(stack)
                .sType(KHRAccelerationStructure.VK_STRUCTURE_TYPE_ACCELERATION_STRUCTURE_BUILD_GEOMETRY_INFO_KHR)
                .type(KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
                .flags(if (fastBuild) KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_BUILD_BIT_KHR
                    else KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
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
    ): AccelerationBuildCost = computeBuildCost(
        activeAlignments,
        prepared,
        fallbackRecordWords,
        sizing,
        opacity,
    )
}
