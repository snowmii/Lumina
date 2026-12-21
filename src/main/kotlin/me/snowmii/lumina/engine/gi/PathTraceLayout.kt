package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.gi.PathTraceDescriptorSet
import me.snowmii.lumina.vk.VulkanContext
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.VK10

object PathTraceLayout {
    const val SETTINGS_BINDING = 0
    const val OUTPUT_BINDING = 4
    const val TLAS_BINDING = 5
    const val TEXTURE_SAMPLER_BINDING = 6
    const val GEOMETRY_TABLE_BINDING = 7
    const val ACCUMULATION_BINDING = 13
    const val NORMAL_OUTPUT_BINDING = 17
    const val DIFFUSE_OUTPUT_BINDING = 18
    const val SPECULAR_OUTPUT_BINDING = 19
    const val DEPTH_OUTPUT_BINDING = 20
    const val SPECULAR_MOTION_OUTPUT_BINDING = 21
    const val SKY_CACHE_BINDING = 22
    const val WORLD_GRID_BINDING = 23
    const val NEE_AT_STORAGE_BINDING = 25
    const val STEP_TIMING_BINDING = 26
    const val PROXY_REQUEST_BINDING = 27
    const val PRIMARY_HIT_BINDING = 28
    const val PRIMARY_HIT_BYTES_PER_PIXEL = 268L
    const val SPECULAR_HIT_DISTANCE_BINDING = 29
    const val BIAS_CURRENT_COLOR_OUTPUT_BINDING = 30
    const val DESCRIPTOR_COUNT = 31

    const val SKY_CACHE_WIDTH = 256
    const val SKY_CACHE_HEIGHT = 129
    const val SKY_CACHE_GROUP_X = 16
    const val SKY_CACHE_GROUP_Y = 8
    const val SKY_CACHE_GROUPS_X = (SKY_CACHE_WIDTH + SKY_CACHE_GROUP_X - 1) / SKY_CACHE_GROUP_X
    const val SKY_CACHE_GROUPS_Y = (SKY_CACHE_HEIGHT + SKY_CACHE_GROUP_Y - 1) / SKY_CACHE_GROUP_Y
    const val SKY_CACHE_BYTES = (SKY_CACHE_WIDTH * SKY_CACHE_HEIGHT + 2) * 16L

    val OMITTED_BINDINGS = setOf(2, 3, 8, 9, 12, 14, 15, 16, 24)
    val STORAGE_BINDINGS = setOf(
        ACCUMULATION_BINDING, SKY_CACHE_BINDING, WORLD_GRID_BINDING, NEE_AT_STORAGE_BINDING, PROXY_REQUEST_BINDING,
        PRIMARY_HIT_BINDING, STEP_TIMING_BINDING,
    )
    val STORAGE_IMAGE_BINDINGS = setOf(
        NORMAL_OUTPUT_BINDING, DIFFUSE_OUTPUT_BINDING, SPECULAR_OUTPUT_BINDING, DEPTH_OUTPUT_BINDING,
        SPECULAR_MOTION_OUTPUT_BINDING, SPECULAR_HIT_DISTANCE_BINDING, BIAS_CURRENT_COLOR_OUTPUT_BINDING,
    )
    val GUIDE_FORMATS: Map<Int, Int> = mapOf(
        NORMAL_OUTPUT_BINDING to VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
        DIFFUSE_OUTPUT_BINDING to VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
        SPECULAR_OUTPUT_BINDING to VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
        DEPTH_OUTPUT_BINDING to VK10.VK_FORMAT_R32_SFLOAT,
        SPECULAR_MOTION_OUTPUT_BINDING to VK10.VK_FORMAT_R16G16_SFLOAT,
        SPECULAR_HIT_DISTANCE_BINDING to VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
        BIAS_CURRENT_COLOR_OUTPUT_BINDING to VK10.VK_FORMAT_R8_UNORM,
    )
    val PRESENT_BINDINGS: List<Int> = (0..<DESCRIPTOR_COUNT).filter { it !in OMITTED_BINDINGS }
    val BINDING_TYPES: List<Int> = PRESENT_BINDINGS.map { binding ->
        when (binding) {
            SETTINGS_BINDING -> VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
            OUTPUT_BINDING, in STORAGE_IMAGE_BINDINGS -> VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
            TEXTURE_SAMPLER_BINDING -> VK10.VK_DESCRIPTOR_TYPE_SAMPLER
            TLAS_BINDING -> KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR
            GEOMETRY_TABLE_BINDING, in STORAGE_BINDINGS -> VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
            else -> VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER
        }
    }
    val TEXTURE_SLOT_COUNT: Int = BINDING_TYPES.count { it == VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER }

    fun createDescriptorSet(
        context: VulkanContext,
        textureSetLayout: Long,
        textureSet: () -> Long,
    ): PathTraceDescriptorSet = PathTraceDescriptorSet(
        context = context,
        bindings = PRESENT_BINDINGS,
        bindingTypes = BINDING_TYPES,
        textureSetLayout = textureSetLayout,
        textureSet = textureSet,
        outputBinding = OUTPUT_BINDING,
        geometryTableBinding = GEOMETRY_TABLE_BINDING,
        textureSlotCount = TEXTURE_SLOT_COUNT,
        storageBindingCount = STORAGE_BINDINGS.size,
        storageImageBindingCount = STORAGE_IMAGE_BINDINGS.size,
    )
}
