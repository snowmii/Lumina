package me.snowmii.lumina.gi

import com.mojang.renderpearl.api.buffers.GpuBuffer
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import me.snowmii.lumina.vk.BufferSlice
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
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

class PathTraceDescriptorSet(
    private val context: VulkanContext,
    private val bindings: List<Int>,
    private val bindingTypes: List<Int>,
    textureSetLayout: Long,
    private val textureSet: () -> Long,
    private val outputBinding: Int,
    private val geometryTableBinding: Int,
    private val textureSlotCount: Int,
    storageBindingCount: Int,
    storageImageBindingCount: Int,
) : AutoCloseable {
    val pushLayout: PushLayout
    val sampler: Long
    private var settings: BufferSlice? = null
    private lateinit var output: ImageBinding
    private var tlas: Long = 0L
    private var geometryTable: Long = 0L
    private val extraTextures = ArrayList<ImageBinding>(textureSlotCount)
    private val extraStorageBuffers = Int2ObjectOpenHashMap<StorageBufferBinding>(storageBindingCount)
    private val extraStorageImages = Int2ObjectOpenHashMap<ImageBinding>(storageImageBindingCount)
    private var hasBindings = false
    private var dirty = true
    private var lastCommandBuffer = 0L
    private var lastBindPoint = -1

    init {
        require(bindings.size <= context.maxPushDescriptors) {
            "PathTraceDescriptorSet needs ${bindings.size} push descriptors, device allows ${context.maxPushDescriptors}"
        }
        val stages = VK10.VK_SHADER_STAGE_COMPUTE_BIT or
            if (context.rayTracingPipelineEnabled) KHRRayTracingPipeline.VK_SHADER_STAGE_RAYGEN_BIT_KHR else 0
        pushLayout = PushLayout(
            context = context,
            stage = stages,
            bindings = bindings,
            types = bindingTypes,
            pushBytes = Int.SIZE_BYTES,
            extraSetLayout = textureSetLayout,
            withCache = true,
        )
        sampler = try {
            context.createSampler(VK10.VK_FILTER_NEAREST, maxLod = VK10.VK_LOD_CLAMP_NONE)
        } catch (failure: Throwable) {
            pushLayout.close()
            throw failure
        }
    }

    val pipelineLayout: Long get() = pushLayout.handle
    val pipelineCache: Long get() = pushLayout.cache

    fun createCompute(shaderResource: String): ComputePipeline =
        ComputePipeline(context, shaderResource, pushLayout.handle, pushLayout.cache)

    fun createRayGen(shaderResource: String, specMask: Int): RayGenPipeline =
        RayGenPipeline(context, shaderResource, pushLayout.handle, pushLayout.cache, specMask)

    fun writeSettings(data: ByteBuffer) {
        require(data.remaining() == SETTINGS_SIZE) { "settings must be $SETTINGS_SIZE bytes, got ${data.remaining()}" }
        settings = context.uploadTransient(data, context.minUniformBufferOffsetAlignment, GpuBuffer.USAGE_UNIFORM)
        markDirty()
    }

    fun updateFrameBindings(
        output: ImageBinding,
        tlas: Long,
        geometryTable: Long,
        extraTextures: List<ImageBinding>,
        extraStorageBuffers: Map<Int, StorageBufferBinding>,
        extraStorageImages: Map<Int, ImageBinding>,
    ) {
        check(extraTextures.size == textureSlotCount) {
            "expected $textureSlotCount textures, got ${extraTextures.size}"
        }
        this.output = output
        this.tlas = tlas
        this.geometryTable = geometryTable
        this.extraTextures.clear()
        this.extraTextures.addAll(extraTextures)
        this.extraStorageBuffers.clear()
        this.extraStorageBuffers.putAll(extraStorageBuffers)
        this.extraStorageImages.clear()
        this.extraStorageImages.putAll(extraStorageImages)
        hasBindings = true
        markDirty()
    }

    fun dispatch(
        commandBuffer: VkCommandBuffer,
        pipeline: ComputePipeline,
        width: Int,
        height: Int,
        phase: Int = 0,
        spec: Int = 0,
    ) {
        require(width >= 0 && height >= 0) { "dispatch dimensions must be non-negative" }
        dispatchGroups(commandBuffer, pipeline, (width + 7) / 8, (height + 7) / 8, phase, spec)
    }

    fun dispatchGroups(
        commandBuffer: VkCommandBuffer,
        pipeline: ComputePipeline,
        groupsX: Int,
        groupsY: Int,
        phase: Int = 0,
        spec: Int = 0,
    ) {
        require(groupsX >= 0 && groupsY >= 0) { "dispatch group counts must be non-negative" }
        bindCompute(commandBuffer, pipeline, phase, spec)
        VK10.vkCmdDispatch(commandBuffer, groupsX, groupsY, 1)
    }

    fun dispatchIndirect(
        commandBuffer: VkCommandBuffer,
        pipeline: ComputePipeline,
        buffer: Long,
        offset: Long,
        phase: Int = 0,
        spec: Int = 0,
    ) {
        bindCompute(commandBuffer, pipeline, phase, spec)
        VK10.vkCmdDispatchIndirect(commandBuffer, buffer, offset)
    }

    fun traceIndirect(
        commandBuffer: VkCommandBuffer,
        pipeline: RayGenPipeline,
        spec: Int,
        indirectDeviceAddress: Long,
        phase: Int,
    ) {
        val program = pipeline.compile(spec)
        ensureDescriptorsPushed(commandBuffer, RayGenPipeline.BIND_POINT)
        pushLayout.pushInt(commandBuffer, phase)
        pipeline.traceIndirect(commandBuffer, program, indirectDeviceAddress)
    }

    private fun bindCompute(commandBuffer: VkCommandBuffer, pipeline: ComputePipeline, phase: Int, spec: Int) {
        ensureDescriptorsPushed(commandBuffer, VK10.VK_PIPELINE_BIND_POINT_COMPUTE)
        pipeline.bind(commandBuffer, spec)
        pushLayout.pushInt(commandBuffer, phase)
    }

    private fun ensureDescriptorsPushed(commandBuffer: VkCommandBuffer, bindPoint: Int) {
        val cmdAddress = commandBuffer.address()
        if (!dirty && lastCommandBuffer == cmdAddress && lastBindPoint == bindPoint) return
        check(hasBindings) { "PathTraceDescriptorSet frame bindings were never updated" }
        val activeSettings = checkNotNull(settings) { "PathTraceDescriptorSet settings were never uploaded" }
        pushLayout.pushDescriptors(commandBuffer, bindPoint, bindings.size, textureSet()) { stack, writes ->
            var texIndex = 0
            for (i in bindings.indices) {
                val binding = bindings[i]
                when (bindingTypes[i]) {
                    VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER ->
                        writes.get().uniformBuffer(stack, binding, activeSettings.buffer, activeSettings.offset, activeSettings.size)
                    VK10.VK_DESCRIPTOR_TYPE_SAMPLER ->
                        writes.get().sampler(stack, binding, sampler)
                    KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR ->
                        writes.get().accelerationStructure(stack, binding, tlas)
                    VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER -> if (binding == geometryTableBinding) {
                        writes.get().storageBuffer(stack, binding, geometryTable, 0L, VK10.VK_WHOLE_SIZE)
                    } else {
                        val buffer = checkNotNull(extraStorageBuffers.get(binding)) {
                            "missing storage buffer binding $binding"
                        }
                        writes.get().storageBuffer(stack, binding, buffer.handle, buffer.offset, buffer.size)
                    }
                    VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE -> {
                        val image = if (binding == outputBinding) {
                            output
                        } else {
                            checkNotNull(extraStorageImages.get(binding)) {
                                "missing storage image binding $binding"
                            }
                        }
                        writes.get().storageImage(stack, binding, image.view)
                    }
                    else -> {
                        val texture = extraTextures[texIndex++]
                        val textureSampler = if (texture.sampler != VK10.VK_NULL_HANDLE) texture.sampler else sampler
                        writes.get().combinedImage(stack, binding, texture.view, textureSampler)
                    }
                }
            }
        }
        dirty = false
        lastCommandBuffer = cmdAddress
        lastBindPoint = bindPoint
    }

    private fun markDirty() {
        dirty = true
        lastCommandBuffer = 0L
        lastBindPoint = -1
    }

    override fun close() {
        VK10.vkDestroySampler(context.vkDevice, sampler, null)
        pushLayout.close()
    }

    companion object {
        const val SETTINGS_SIZE = 432
    }
}
