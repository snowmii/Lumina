package me.snowmii.lumina.gi

import com.mojang.renderpearl.api.buffers.GpuBuffer
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import me.snowmii.lumina.vk.BufferSlice
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.ImageBinding
import me.snowmii.lumina.vk.pipeline.ComputePipeline
import me.snowmii.lumina.vk.pipeline.PushLayout
import me.snowmii.lumina.vk.pipeline.RayGenPipeline
import me.snowmii.lumina.vk.pipeline.accelerationStructure
import me.snowmii.lumina.vk.pipeline.combinedImage
import me.snowmii.lumina.vk.pipeline.createSampler
import me.snowmii.lumina.vk.pipeline.sampler
import me.snowmii.lumina.vk.pipeline.storageBuffer
import me.snowmii.lumina.vk.pipeline.storageImage
import me.snowmii.lumina.vk.pipeline.uniformBuffer
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.KHRRayTracingPipeline
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteBuffer

data class StorageBufferBinding(val handle: Long, val offset: Long = 0L, val size: Long = VK10.VK_WHOLE_SIZE)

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
    const val SKY_CACHE_GROUPS_X = (SKY_CACHE_WIDTH + 15) / 16
    const val SKY_CACHE_GROUPS_Y = (SKY_CACHE_HEIGHT + 7) / 8
    const val SKY_CACHE_BYTES = (SKY_CACHE_WIDTH * SKY_CACHE_HEIGHT + 2) * 16L

    val OMITTED_BINDINGS = setOf(2, 3, 8, 9, 12, 14, 15, 16, 24)
    val STORAGE_BINDINGS = setOf(
        ACCUMULATION_BINDING, SKY_CACHE_BINDING, WORLD_GRID_BINDING, NEE_AT_STORAGE_BINDING,
        PROXY_REQUEST_BINDING, PRIMARY_HIT_BINDING, STEP_TIMING_BINDING,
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
    val BINDING_TYPES: List<Int> = PRESENT_BINDINGS.map { b ->
        when (b) {
            SETTINGS_BINDING -> VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
            OUTPUT_BINDING, in STORAGE_IMAGE_BINDINGS -> VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
            TEXTURE_SAMPLER_BINDING -> VK10.VK_DESCRIPTOR_TYPE_SAMPLER
            TLAS_BINDING -> KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR
            GEOMETRY_TABLE_BINDING, in STORAGE_BINDINGS -> VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
            else -> VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER
        }
    }
    val TEXTURE_SLOT_COUNT: Int = BINDING_TYPES.count { it == VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER }

    fun createDescriptorSet(context: VulkanContext, textureSetLayout: Long, textureSet: () -> Long) =
        PathTraceDescriptorSet(context, textureSetLayout, textureSet)
}

class PathTraceDescriptorSet(
    private val context: VulkanContext,
    textureSetLayout: Long,
    private val textureSet: () -> Long,
) : AutoCloseable {
    private val bindings = PathTraceLayout.PRESENT_BINDINGS
    private val bindingTypes = PathTraceLayout.BINDING_TYPES
    val pushLayout: PushLayout
    val sampler: Long
    private var settings: BufferSlice? = null
    private lateinit var output: ImageBinding
    private var tlas = 0L
    private var geometryTable = 0L
    private val extraTextures = ArrayList<ImageBinding>(PathTraceLayout.TEXTURE_SLOT_COUNT)
    private val extraStorageBuffers = Int2ObjectOpenHashMap<StorageBufferBinding>(PathTraceLayout.STORAGE_BINDINGS.size)
    private val extraStorageImages = Int2ObjectOpenHashMap<ImageBinding>(PathTraceLayout.STORAGE_IMAGE_BINDINGS.size)
    private var hasBindings = false
    private var dirty = true
    private var lastCommandBuffer = 0L
    private var lastBindPoint = -1

    init {
        require(bindings.size <= context.maxPushDescriptors) { "Needs ${bindings.size} push descriptors, max ${context.maxPushDescriptors}" }
        val stages =
            VK10.VK_SHADER_STAGE_COMPUTE_BIT or if (context.rayTracingPipelineEnabled) KHRRayTracingPipeline.VK_SHADER_STAGE_RAYGEN_BIT_KHR else 0
        pushLayout = PushLayout(context, stages, bindings, bindingTypes, Int.SIZE_BYTES, textureSetLayout, withCache = true)
        sampler = try {
            context.createSampler(VK10.VK_FILTER_NEAREST, maxLod = VK10.VK_LOD_CLAMP_NONE)
        } catch (t: Throwable) {
            pushLayout.close(); throw t
        }
    }

    val pipelineLayout: Long get() = pushLayout.handle
    val pipelineCache: Long get() = pushLayout.cache
    fun createCompute(shaderResource: String) = ComputePipeline(context, shaderResource, pushLayout.handle, pushLayout.cache)
    fun createRayGen(shaderResource: String, specMask: Int) =
        RayGenPipeline(context, shaderResource, pushLayout.handle, pushLayout.cache, specMask)

    fun writeSettings(data: ByteBuffer) {
        require(data.remaining() == SETTINGS_SIZE) { "settings must be $SETTINGS_SIZE bytes, got ${data.remaining()}" }
        settings = context.uploadTransient(data, context.minUniformBufferOffsetAlignment, GpuBuffer.USAGE_UNIFORM)
        markDirty()
    }

    fun updateFrameBindings(
        output: ImageBinding, tlas: Long, geometryTable: Long,
        extraTextures: List<ImageBinding>,
        extraStorageBuffers: Map<Int, StorageBufferBinding>,
        extraStorageImages: Map<Int, ImageBinding>,
    ) {
        check(extraTextures.size == PathTraceLayout.TEXTURE_SLOT_COUNT) { "Expected ${PathTraceLayout.TEXTURE_SLOT_COUNT} textures, got ${extraTextures.size}" }
        this.output = output; this.tlas = tlas; this.geometryTable = geometryTable
        this.extraTextures.clear(); this.extraTextures.addAll(extraTextures)
        this.extraStorageBuffers.clear(); this.extraStorageBuffers.putAll(extraStorageBuffers)
        this.extraStorageImages.clear(); this.extraStorageImages.putAll(extraStorageImages)
        hasBindings = true; markDirty()
    }

    fun dispatch(cmd: VkCommandBuffer, pipeline: ComputePipeline, width: Int, height: Int, phase: Int = 0, spec: Int = 0) {
        bindCompute(cmd, pipeline, phase, spec)
        VK10.vkCmdDispatch(cmd, (width + 7) / 8, (height + 7) / 8, 1)
    }

    fun dispatchGroups(cmd: VkCommandBuffer, pipeline: ComputePipeline, x: Int, y: Int, phase: Int = 0, spec: Int = 0) {
        bindCompute(cmd, pipeline, phase, spec)
        VK10.vkCmdDispatch(cmd, x, y, 1)
    }

    fun dispatchIndirect(
        cmd: VkCommandBuffer,
        pipeline: ComputePipeline,
        argsBuffer: Long,
        argsOffset: Long,
        phase: Int = 0,
        spec: Int = 0,
    ) {
        bindCompute(cmd, pipeline, phase, spec)
        VK10.vkCmdDispatchIndirect(cmd, argsBuffer, argsOffset)
    }

    fun traceIndirect(cmd: VkCommandBuffer, pipeline: RayGenPipeline, spec: Int, indirectAddress: Long, phase: Int) {
        val program = pipeline.compile(spec)
        ensurePushed(cmd, RayGenPipeline.BIND_POINT)
        pushLayout.pushInt(cmd, phase)
        pipeline.traceIndirect(cmd, program, indirectAddress)
    }

    private fun bindCompute(cmd: VkCommandBuffer, pipeline: ComputePipeline, phase: Int, spec: Int) {
        ensurePushed(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE)
        pipeline.bind(cmd, spec)
        pushLayout.pushInt(cmd, phase)
    }

    private fun ensurePushed(cmd: VkCommandBuffer, bindPoint: Int) {
        val addr = cmd.address()
        if (!dirty && lastCommandBuffer == addr && lastBindPoint == bindPoint) return
        check(hasBindings) { "Frame bindings not updated" }
        val activeSettings = checkNotNull(settings) { "Settings not uploaded" }
        pushLayout.pushDescriptors(cmd, bindPoint, bindings.size, textureSet()) { stack, writes ->
            var texIdx = 0
            for (i in bindings.indices) {
                val b = bindings[i]
                when (bindingTypes[i]) {
                    VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER -> writes.get()
                        .uniformBuffer(stack, b, activeSettings.buffer, activeSettings.offset, activeSettings.size)

                    VK10.VK_DESCRIPTOR_TYPE_SAMPLER -> writes.get().sampler(stack, b, sampler)
                    KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR -> writes.get()
                        .accelerationStructure(stack, b, tlas)

                    VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER -> if (b == PathTraceLayout.GEOMETRY_TABLE_BINDING) writes.get()
                        .storageBuffer(stack, b, geometryTable, 0L, VK10.VK_WHOLE_SIZE)
                    else checkNotNull(extraStorageBuffers.get(b)) { "Missing SSBO $b" }.let {
                        writes.get().storageBuffer(stack, b, it.handle, it.offset, it.size)
                    }

                    VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE -> (if (b == PathTraceLayout.OUTPUT_BINDING) output else checkNotNull(
                        extraStorageImages.get(b),
                    ) { "Missing storage image $b" }).let { writes.get().storageImage(stack, b, it.view) }

                    else -> extraTextures[texIdx++].let {
                        writes.get()
                            .combinedImage(stack, b, it.view, if (it.sampler != VK10.VK_NULL_HANDLE) it.sampler else sampler)
                    }
                }
            }
        }
        dirty = false; lastCommandBuffer = addr; lastBindPoint = bindPoint
    }

    private fun markDirty() {
        dirty = true; lastCommandBuffer = 0L; lastBindPoint = -1
    }

    override fun close() {
        VK10.vkDestroySampler(context.vkDevice, sampler, null)
        pushLayout.close()
    }

    companion object {
        const val SETTINGS_SIZE = 432
    }
}
