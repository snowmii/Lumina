package me.snowmii.lumina.engine

import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.textures.GpuTextureView
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import me.snowmii.lumina.engine.gi.PathTraceLayout
import me.snowmii.lumina.vk.BufferSlice
import me.snowmii.lumina.vk.ComputePipeline
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.VulkanMemory
import me.snowmii.lumina.vk.accelerationStructure
import me.snowmii.lumina.vk.combinedImage
import me.snowmii.lumina.vk.createPipelineCache
import me.snowmii.lumina.vk.createPipelineLayout
import me.snowmii.lumina.vk.createPushDescriptorSetLayout
import me.snowmii.lumina.vk.sampler
import me.snowmii.lumina.vk.storageBuffer
import me.snowmii.lumina.vk.storageImage
import me.snowmii.lumina.vk.uniformBuffer
import me.snowmii.lumina.vk.imageBindingOf
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.KHRPushDescriptor
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkSamplerCreateInfo
import org.lwjgl.vulkan.VkWriteDescriptorSet
import java.nio.ByteBuffer

data class StorageBufferBinding(val handle: Long, val offset: Long = 0L, val size: Long = VK10.VK_WHOLE_SIZE)

internal class HardwareRayPipeline(
    private val context: VulkanContext,
    val shaderResource: String,
    private val descriptorCount: Int,
    private val tlasBinding: Int,
    private val geometryTableBinding: Int,
    private val extraStorageBufferBindings: Set<Int>,
    private val extraStorageImageBindings: Set<Int> = PathTraceLayout.STORAGE_IMAGE_BINDINGS,
    private val omittedBindings: Set<Int> = emptySet(),
    private val bindingSource: HardwareRayPipeline? = null,
    private val textureArray: TracerTextureArray? = null,
) : AutoCloseable {
    private val device: VkDevice = context.requireVkDevice()
    private val descriptorSetLayout: Long
    private val pipelineLayout: Long
    private val pipelineCache: Long
    private val compute: ComputePipeline
    private val sampler: Long
    private var settings: BufferSlice? = null
    private val reusableBindings = FrameBindings()
    private var frameBindings: FrameBindings? = null
    private var descriptorsDirty = true
    internal var bindingsVersion = 0L
        private set
    private var lastBoundCommandBuffer = 0L
    private var lastPushedSettings: BufferSlice? = null
    private val pushConstantScratch = MemoryUtil.memAllocInt(1)
    private val pushConstantAddress = MemoryUtil.memAddress(pushConstantScratch)
    private val storageBufferBindings = buildSet {
        if (geometryTableBinding >= 0) add(geometryTableBinding)
        addAll(extraStorageBufferBindings)
    }
    internal val presentBindings = (0..<descriptorCount).filter { it !in omittedBindings }
    private val textureSamplerBinding = if (textureArray != null) PathTraceLayout.TEXTURE_SAMPLER_BINDING else -1
    internal val bindingTypes = presentBindings.map { binding ->
        when (binding) {
            0 -> VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
            4 -> VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
            textureSamplerBinding -> VK10.VK_DESCRIPTOR_TYPE_SAMPLER
            tlasBinding -> KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR
            in storageBufferBindings -> VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
            in extraStorageImageBindings -> VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
            else -> VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER
        }
    }
    private val textureSlotCount = presentBindings.indices.count {
        presentBindings[it] >= 5 && bindingTypes[it] == VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER
    }

    init {
        require(extraStorageBufferBindings.none { it < 5 || it >= descriptorCount || it == tlasBinding || it == geometryTableBinding })
        require(omittedBindings.none { it == 0 || it == 4 || it == tlasBinding || it in storageBufferBindings || it in extraStorageImageBindings })
        require(presentBindings.size <= context.maxPushDescriptors) {
            "$shaderResource needs ${presentBindings.size} push descriptors, device allows ${context.maxPushDescriptors}"
        }
        if (bindingSource != null) {
            require(bindingSource.bindingSource == null) { "binding source must own its bindings" }
            require(bindingSource.presentBindings == presentBindings && bindingSource.bindingTypes == bindingTypes) {
                "$shaderResource layout differs from ${bindingSource.shaderResource}"
            }
            descriptorSetLayout = bindingSource.descriptorSetLayout
            pipelineLayout = bindingSource.pipelineLayout
            pipelineCache = bindingSource.pipelineCache
            sampler = VK10.VK_NULL_HANDLE
        } else {
            descriptorSetLayout = createPushDescriptorSetLayout(
                device, VK10.VK_SHADER_STAGE_COMPUTE_BIT, presentBindings, bindingTypes,
            )
            pipelineLayout = createPipelineLayout(
                device, VK10.VK_SHADER_STAGE_COMPUTE_BIT, Int.SIZE_BYTES,
                *listOfNotNull(descriptorSetLayout, textureArray?.layout).toLongArray(),
            )
            pipelineCache = createPipelineCache(device)
            sampler = createSampler()
        }
        compute = ComputePipeline(context, shaderResource, pipelineLayout, pipelineCache)
    }

    fun writeSettings(data: ByteBuffer) {
        require(data.remaining() == SETTINGS_SIZE) { "settings must be $SETTINGS_SIZE bytes, got ${data.remaining()}" }
        settings = context.uploadTransient(data, context.minUniformBufferOffsetAlignment, GpuBuffer.USAGE_UNIFORM)
        descriptorsDirty = true
        bindingsVersion++
        lastBoundCommandBuffer = 0L
    }

    fun useSettingsOf(source: HardwareRayPipeline) {
        settings = checkNotNull(source.settings) { "source settings must be uploaded before sharing" }
    }

    fun updateFrameBindings(
        albedo: ImageBinding?,
        normal: ImageBinding?,
        output: ImageBinding,
        tlas: Long = 0L,
        geometryTable: Long = 0L,
        geometryTableOffset: Long = 0L,
        geometryTableSize: Long = VK10.VK_WHOLE_SIZE,
        extraTextures: List<ImageBinding> = emptyList(),
        extraStorageBuffers: Map<Int, StorageBufferBinding> = emptyMap(),
        extraStorageImages: Map<Int, ImageBinding> = emptyMap(),
    ) {
        check(bindingSource == null) { "$shaderResource binds the descriptors of ${bindingSource?.shaderResource}" }
        check(extraTextures.size == textureSlotCount) { "expected $textureSlotCount textures, got ${extraTextures.size}" }
        check(extraStorageBuffers.keys == extraStorageBufferBindings) {
            "expected storage buffers $extraStorageBufferBindings, got ${extraStorageBuffers.keys}"
        }
        check(extraStorageImages.keys == extraStorageImageBindings) { "storage image bindings do not match pipeline" }
        reusableBindings.update(
            albedo, normal, output, tlas, geometryTable, geometryTableOffset, geometryTableSize,
            extraTextures, extraStorageBuffers, extraStorageImages,
        )
        frameBindings = reusableBindings
        descriptorsDirty = true
        bindingsVersion++
        lastBoundCommandBuffer = 0L
    }

    private class FrameBindings {
        var albedo: ImageBinding? = null
        var normal: ImageBinding? = null
        lateinit var output: ImageBinding
        var tlas: Long = 0L
        var geometryTable: Long = 0L
        var geometryTableOffset: Long = 0L
        var geometryTableSize: Long = 0L
        val extraTextures = ArrayList<ImageBinding>()
        val extraStorageBuffers = Int2ObjectOpenHashMap<StorageBufferBinding>()
        val extraStorageImages = Int2ObjectOpenHashMap<ImageBinding>()

        fun update(
            albedo: ImageBinding?,
            normal: ImageBinding?,
            output: ImageBinding,
            tlas: Long,
            geometryTable: Long,
            geometryTableOffset: Long,
            geometryTableSize: Long,
            textures: List<ImageBinding>,
            storageBuffers: Map<Int, StorageBufferBinding>,
            storageImages: Map<Int, ImageBinding>,
        ) {
            this.albedo = albedo
            this.normal = normal
            this.output = output
            this.tlas = tlas
            this.geometryTable = geometryTable
            this.geometryTableOffset = geometryTableOffset
            this.geometryTableSize = geometryTableSize
            extraTextures.clear()
            extraTextures.addAll(textures)
            extraStorageBuffers.clear()
            extraStorageBuffers.putAll(storageBuffers)
            extraStorageImages.clear()
            extraStorageImages.putAll(storageImages)
        }
    }

    fun dispatch(commandBuffer: VkCommandBuffer, width: Int, height: Int, phase: Int = 0) {
        require(width >= 0 && height >= 0) { "dispatch dimensions must be non-negative" }
        dispatchGroups(commandBuffer, (width + 7) / 8, (height + 7) / 8, phase)
    }

    fun dispatchGroups(commandBuffer: VkCommandBuffer, groupsX: Int, groupsY: Int, phase: Int = 0) {
        require(groupsX >= 0 && groupsY >= 0) { "dispatch group counts must be non-negative" }
        bindDispatch(commandBuffer, phase)
        VK10.vkCmdDispatch(commandBuffer, groupsX, groupsY, 1)
    }

    fun dispatchIndirect(commandBuffer: VkCommandBuffer, buffer: Long, offset: Long, phase: Int = 0) {
        bindDispatch(commandBuffer, phase)
        VK10.vkCmdDispatchIndirect(commandBuffer, buffer, offset)
    }

    private fun bindDispatch(commandBuffer: VkCommandBuffer, phase: Int) {
        val owner = bindingSource ?: this
        val cmdAddress = commandBuffer.address()
        if (owner.descriptorsDirty || owner.lastBoundCommandBuffer != cmdAddress || settings != owner.lastPushedSettings) {
            pushFrameDescriptors(commandBuffer, owner)
            owner.descriptorsDirty = false
            owner.lastBoundCommandBuffer = cmdAddress
            owner.lastPushedSettings = settings
        }
        compute.bind(commandBuffer, specialization)
        pushConstantScratch.put(0, phase)
        VK10.nvkCmdPushConstants(commandBuffer, pipelineLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, Int.SIZE_BYTES, pushConstantAddress)
    }

    internal fun pushDescriptorsTo(commandBuffer: VkCommandBuffer, bindPoint: Int, targetPipelineLayout: Long) {
        pushFrameDescriptors(commandBuffer, bindingSource ?: this, bindPoint, targetPipelineLayout)
    }

    private fun pushFrameDescriptors(
        commandBuffer: VkCommandBuffer,
        owner: HardwareRayPipeline,
        bindPoint: Int = VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
        targetPipelineLayout: Long = pipelineLayout,
    ) {
        val bindings = checkNotNull(owner.frameBindings) { "${owner.shaderResource} frame bindings were never updated" }
        MemoryStack.stackPush().use { stack ->
            val writes = VkWriteDescriptorSet.calloc(presentBindings.size, stack)
            settings?.let { writes.get().uniformBuffer(stack, 0, it.buffer, it.offset, it.size) }
            if (1 !in omittedBindings) writes.get().combinedImage(stack, 1, requireNotNull(bindings.albedo).view, owner.sampler)
            if (2 !in omittedBindings) writes.get().combinedImage(stack, 2, requireNotNull(bindings.normal).view, owner.sampler)
            writes.get().storageImage(stack, 4, bindings.output.view)
            var texIndex = 0
            for (binding in 5..<descriptorCount) {
                when (binding) {
                    in omittedBindings -> Unit
                    textureSamplerBinding -> writes.get().sampler(stack, binding, owner.sampler)
                    tlasBinding -> writes.get().accelerationStructure(stack, binding, bindings.tlas)
                    geometryTableBinding -> writes.get().storageBuffer(stack, binding,
                        bindings.geometryTable, bindings.geometryTableOffset, bindings.geometryTableSize)
                    in extraStorageBufferBindings -> bindings.extraStorageBuffers.getValue(binding).let { buffer ->
                        writes.get().storageBuffer(stack, binding, buffer.handle, buffer.offset, buffer.size)
                    }
                    in extraStorageImageBindings ->
                        writes.get().storageImage(stack, binding, bindings.extraStorageImages.getValue(binding).view)
                    else -> writes.get().combinedImage(stack, binding, bindings.extraTextures[texIndex++].view, owner.sampler)
                }
            }
            KHRPushDescriptor.vkCmdPushDescriptorSetKHR(
                commandBuffer, bindPoint, targetPipelineLayout, 0, writes.flip(),
            )
            textureArray?.let {
                VK10.vkCmdBindDescriptorSets(commandBuffer, bindPoint,
                    targetPipelineLayout, 1, stack.longs(it.set), null)
            }
        }
    }

    var specialization: Int = 0
        set(value) {
            field = value
            compute.compile(value)
        }

    fun isCompiled(spec: Int): Boolean = compute.isCompiled(spec)

    fun compile(spec: Int): Long = compute.compile(spec)

    fun reloadSpirv(bytes: ByteArray) = compute.reload(bytes)

    private fun createSampler(): Long {
        val createInfo = VkSamplerCreateInfo.calloc()
        val handle = MemoryUtil.memAllocLong(1)
        return try {
            createInfo.sType(VK10.VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO)
            createInfo.magFilter(VK10.VK_FILTER_NEAREST)
            createInfo.minFilter(VK10.VK_FILTER_NEAREST)
            createInfo.mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
            createInfo.maxLod(VK10.VK_LOD_CLAMP_NONE)
            createInfo.addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
            createInfo.addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
            createInfo.addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
            VulkanMemory.checkVk(VK10.vkCreateSampler(device, createInfo, null, handle), "vkCreateSampler")
            handle.get(0)
        } finally {
            createInfo.free()
            MemoryUtil.memFree(handle)
        }
    }

    override fun close() {
        MemoryUtil.memFree(pushConstantScratch)
        compute.close()
        if (bindingSource == null) {
            VK10.vkDestroySampler(device, sampler, null)
            VK10.vkDestroyPipelineCache(device, pipelineCache, null)
            VK10.vkDestroyPipelineLayout(device, pipelineLayout, null)
            VK10.vkDestroyDescriptorSetLayout(device, descriptorSetLayout, null)
        }
    }

    companion object {
        const val SETTINGS_SIZE = 464
    }
}

fun requireBinding(view: GpuTextureView?): ImageBinding =
    imageBindingOf(view) ?: error("Vulkan image binding required for hardware ray tracing")
