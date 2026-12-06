package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.material.opacity.OpacityMicromapData
import me.snowmii.lumina.engine.material.opacity.opacityExtension
import me.snowmii.lumina.vk.accel.queryMicromapSizing
import me.snowmii.lumina.vk.accel.triangleBlasSizes
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.VkDevice

/** Sizing and building must pass identical flags; compaction needs ALLOW_COMPACTION at build time. */
internal const val TERRAIN_BLAS_BUILD_FLAGS = KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR or
    KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_COMPACTION_BIT_KHR
internal const val DYNAMIC_BLAS_BUILD_FLAGS = KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_BUILD_BIT_KHR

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
            val sizes = triangleBlasSizes(
                dev, stack, geometries, TerrainLayout.VERTEX_BYTES, flags,
                opacityExtension(opacity, micromapHandle, 0L),
            )
            val micromap = queryMicromapSizing(dev, opacity.triangles.size, OpacityMicromapData.LEVEL)
            BlasSizing(maxOf(sizes.buildScratch, micromap.scratchBytes), sizes.structure, micromap.storageBytes)
        }
    }
}
