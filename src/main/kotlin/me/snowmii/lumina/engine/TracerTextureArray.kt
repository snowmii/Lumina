package me.snowmii.lumina.engine

import com.mojang.renderpearl.api.textures.GpuTextureView
import it.unimi.dsi.fastutil.ints.IntArrayList
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.geometry.TriangleRecord
import me.snowmii.lumina.engine.material.PbrMaterialAtlases.FeatureMaterialImages
import me.snowmii.lumina.vk.GpuCompletionToken
import me.snowmii.lumina.vk.GpuMemoryLedger
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.VulkanMemory
import me.snowmii.lumina.vk.VulkanMemory.checkVk
import net.minecraft.client.resources.model.sprite.AtlasManager
import org.lwjgl.system.MemoryStack
import org.lwjgl.util.vma.Vma
import org.lwjgl.util.vma.VmaAllocationCreateInfo
import org.lwjgl.util.vma.VmaAllocationInfo
import org.lwjgl.vulkan.KHRRayTracingPipeline
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK11
import org.lwjgl.vulkan.VK12
import org.lwjgl.vulkan.VkBufferImageCopy
import org.lwjgl.vulkan.VkClearColorValue
import org.lwjgl.vulkan.VkCopyDescriptorSet
import org.lwjgl.vulkan.VkDescriptorImageInfo
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo
import org.lwjgl.vulkan.VkDescriptorPoolSize
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding
import org.lwjgl.vulkan.VkDescriptorSetLayoutBindingFlagsCreateInfo
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo
import org.lwjgl.vulkan.VkDescriptorSetVariableDescriptorCountAllocateInfo
import org.lwjgl.vulkan.VkImageCreateInfo
import org.lwjgl.vulkan.VkImageMemoryBarrier
import org.lwjgl.vulkan.VkImageSubresourceRange
import org.lwjgl.vulkan.VkImageViewCreateInfo
import org.lwjgl.vulkan.VkPhysicalDeviceDescriptorIndexingProperties
import org.lwjgl.vulkan.VkPhysicalDeviceMaintenance3Properties
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2
import org.lwjgl.vulkan.VkWriteDescriptorSet
import com.mojang.renderpearl.api.buffers.GpuBuffer
import java.nio.ByteBuffer
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal class TracerTextureArray(
    private val context: VulkanContext,
    pushedDescriptors: Int,
) : AutoCloseable {
    private data class DescriptorAllocation(val pool: Long, val set: Long, val capacity: Int)
    private class RetiredIndices(val token: GpuCompletionToken, val indices: IntArray)
    private data class OwnedTexture(val image: Long, val view: Long, val allocation: Long)
    private class CachedComposite(val index: Int, val texture: OwnedTexture, var lastCapture: Long)
    private class MaterialTextures(val normalAo: OwnedTexture, val material: OwnedTexture)

    private val device = context.requireVkDevice()
    private val deviceMaxCapacity = descriptorCapacity(pushedDescriptors)
    val layout: Long = createLayout()
    private var descriptors: DescriptorAllocation? = null
    val set: Long get() = checkNotNull(descriptors).set
    val capacity: Int get() = descriptors?.capacity ?: 0
    val usedCount: Int get() = (nextIndex - freeIndices.size).coerceAtLeast(0)
    private var whiteTexture: OwnedTexture? = null
    private var blockAtlasView = VK10.VK_NULL_HANDLE
    private val indices = IdentityHashMap<GpuTextureView, Int>()
    private val sizes = it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap()
    private val composites = HashMap<Any, CachedComposite>()
    private val materialTextures = HashMap<Int, MaterialTextures>()
    private var capture = 0L
    private val viewClosed = AtomicBoolean()
    private val retiredIndices = ArrayDeque<RetiredIndices>()
    private val freeIndices = IntArrayList()
    private var nextIndex = RESERVED_TEXTURE_COUNT
    var invalidationEpoch = 0L
        private set

    private fun allocateDescriptors(capacity: Int): DescriptorAllocation = MemoryStack.stackPush().use { stack ->
        val size = VkDescriptorPoolSize.calloc(1, stack)
            .type(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE).descriptorCount(capacity)
        val create = VkDescriptorPoolCreateInfo.calloc(stack)
            .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO)
            .flags(VK12.VK_DESCRIPTOR_POOL_CREATE_UPDATE_AFTER_BIND_BIT)
            .maxSets(1).pPoolSizes(size)
        val handle = stack.mallocLong(1)
        checkVk(VK10.vkCreateDescriptorPool(device, create, null, handle), "vkCreateDescriptorPool")
        val pool = handle[0]
        try {
            val count = VkDescriptorSetVariableDescriptorCountAllocateInfo.calloc(stack)
                .sType(VK12.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_VARIABLE_DESCRIPTOR_COUNT_ALLOCATE_INFO)
                .pDescriptorCounts(stack.ints(capacity))
            val allocate = VkDescriptorSetAllocateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
                .pNext(count.address()).descriptorPool(pool).pSetLayouts(stack.longs(layout))
            checkVk(VK10.vkAllocateDescriptorSets(device, allocate, handle), "vkAllocateDescriptorSets")
            DescriptorAllocation(pool, handle[0], capacity)
        } catch (failure: Throwable) {
            VK10.vkDestroyDescriptorPool(device, pool, null)
            throw failure
        }
    }

    /** Mip-0 size of the texture at [index] as `width shl 16 or height`, or 0 when unknown. */
    fun packedSize(index: Int): Int = sizes.get(index)

    fun setBlockAtlas(view: GpuTextureView, atlases: AtlasManager? = null) =
        setBlockAtlas(requireBinding(view), view.getWidth(0), view.getHeight(0), atlases)

    fun setBlockAtlas(atlas: ImageBinding, width: Int, height: Int, atlases: AtlasManager? = null) {
        sizes.put(TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX, packSize(width, height))
        if (blockAtlasView == atlas.view) return
        check(blockAtlasView == VK10.VK_NULL_HANDLE || context.isComplete(context.lastSubmittedToken())) {
            "Cannot replace the block atlas while tracer work is in flight"
        }
        ensureDescriptors(atlases)
        writeImage(set, TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX, atlas.view)
        blockAtlasView = atlas.view
    }

    /**
     * Registers [view]; when [materials] gives LabPBR images, they occupy the two indices after the
     * returned one (normal/AO, then material) and [hasMaterialTextures] reports it.
     */
    fun register(view: GpuTextureView, materials: () -> FeatureMaterialImages? = { null }): Int =
        registerView(view, materials) { requireBinding(view) }

    fun register(view: GpuTextureView, image: ImageBinding): Int = registerView(view, { null }) { image }

    fun hasMaterialTextures(index: Int): Boolean = index in materialTextures

    fun registerComposite(key: Any, build: () -> Pair<Pair<Int, Int>, ByteArray>?): Int? {
        composites[key]?.let { cached ->
            cached.lastCapture = capture
            return cached.index
        }
        val built = build() ?: return null
        val (dimensions, rgba) = built
        val (width, height) = dimensions
        if (width <= 0 || height <= 0) return null
        ensureDescriptors()
        reclaimIndices()
        val texture = createCompositeTexture(width, height, rgba)
        val index = allocateIndex()
        sizes.put(index, packSize(width, height))
        writeImage(set, index, texture.view)
        composites[key] = CachedComposite(index, texture, capture)
        return index
    }

    private fun allocateIndex(): Int =
        if (freeIndices.isEmpty) allocateRun(1) else freeIndices.removeInt(freeIndices.size - 1)

    private fun allocateRun(count: Int): Int {
        while (nextIndex + count > capacity) growDescriptors()
        return nextIndex.also { nextIndex += count }
    }

    private inline fun registerView(
        view: GpuTextureView, materials: () -> FeatureMaterialImages?, imageBinding: () -> ImageBinding,
    ): Int {
        check(!view.isClosed) { "Cannot register a closed tracer texture view" }
        indices[view]?.let { return it }
        val image = imageBinding()
        if (image.view == blockAtlasView) return TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX
        ensureDescriptors()
        reclaimIndices()
        val images = materials()
        val ownedMaterials = if (images != null) createMaterialTextures(images) else null
        val index = try {
            if (ownedMaterials == null) allocateIndex() else allocateRun(MATERIAL_TEXTURE_RUN)
        } catch (failure: Throwable) {
            ownedMaterials?.let(::destroy)
            throw failure
        }
        writeImage(set, index, image.view)
        if (ownedMaterials != null) {
            writeImage(set, index + 1, ownedMaterials.normalAo.view)
            writeImage(set, index + 2, ownedMaterials.material.view)
            materialTextures[index] = ownedMaterials
        }
        indices[view] = index
        sizes.put(index, packSize(view.getWidth(0), view.getHeight(0)))
        return index
    }

    private fun createMaterialTextures(images: FeatureMaterialImages): MaterialTextures {
        val normalAo = createCompositeTexture(images.width, images.height, rgba(images.normalAo))
        val material = try {
            createCompositeTexture(images.width, images.height, rgba(images.material))
        } catch (failure: Throwable) {
            destroyOwnedTexture(normalAo)
            throw failure
        }
        return MaterialTextures(normalAo, material)
    }

    private fun rgba(argb: IntArray): ByteArray = ByteBuffer.allocate(argb.size * Int.SIZE_BYTES).also { bytes ->
        val words = bytes.asIntBuffer()
        for (pixel in argb) words.put(Integer.rotateLeft(pixel, Byte.SIZE_BITS))
    }.array()

    private fun destroy(textures: MaterialTextures) {
        destroyOwnedTexture(textures.normalAo)
        destroyOwnedTexture(textures.material)
    }

    fun noteViewClosed() {
        viewClosed.set(true)
    }

    fun retireClosedViews(retireToken: GpuCompletionToken? = null): IntArray {
        if (!viewClosed.get()) return NO_CLOSED_INDICES
        viewClosed.getAndSet(false)
        val lastSubmission = context.lastSubmittedToken()
        val lastUse = if (retireToken != null) maxOf(retireToken, lastSubmission) else lastSubmission
        val iterator = indices.entries.iterator()
        val retired = IntArrayList()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (!entry.key.isClosed) continue
            val index = entry.value
            retired.add(index)
            val textures = materialTextures.remove(index)
            if (textures != null) {
                retired.add(index + 1)
                retired.add(index + 2)
                context.retire(lastUse) { destroy(textures) }
            }
            iterator.remove()
        }
        if (retired.size == 0) return NO_CLOSED_INDICES
        val closedIndices = retired.toIntArray()
        invalidationEpoch++
        retiredIndices.addLast(RetiredIndices(lastUse, closedIndices))
        return closedIndices
    }

    /** Frees the composites the capture that just finished did not use; returns their indices. */
    fun retireUnusedComposites(): IntArray {
        val finished = capture++
        val retired = IntArrayList()
        val lastUse = context.lastSubmittedToken()
        val iterator = composites.values.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.lastCapture == finished) continue
            iterator.remove()
            retired.add(entry.index)
            context.retire(lastUse) { destroyOwnedTexture(entry.texture) }
        }
        if (retired.size == 0) return NO_CLOSED_INDICES
        val indices = retired.toIntArray()
        retiredIndices.addLast(RetiredIndices(lastUse, indices))
        return indices
    }

    private fun reclaimIndices() {
        if (retiredIndices.isEmpty()) return
        val completed = context.completedToken()
        while (retiredIndices.firstOrNull()?.let { it.token <= completed } == true) {
            for (index in retiredIndices.removeFirst().indices) freeIndices.add(index)
        }
    }

    fun clearAfterCompletion() {
        check(context.isComplete(context.lastSubmittedToken())) { "Tracer work is in flight during atlas reload" }
        indices.clear()
        for (entry in composites.values) destroyOwnedTexture(entry.texture)
        composites.clear()
        materialTextures.values.forEach(::destroy)
        materialTextures.clear()
        retiredIndices.clear()
        freeIndices.clear()
        nextIndex = RESERVED_TEXTURE_COUNT
        blockAtlasView = VK10.VK_NULL_HANDLE
        invalidationEpoch++
    }

    private fun ensureDescriptors(atlases: AtlasManager? = null) {
        if (descriptors != null) return
        var atlasCount = 0
        atlases?.forEach { _, _ -> atlasCount++ }
        val required = maxOf(MIN_INITIAL_CAPACITY, atlasCount + RESERVED_TEXTURE_COUNT)
        val initialCapacity = Integer.highestOneBit(required - 1) * 2L
        val initial = allocateDescriptors(minOf(initialCapacity, deviceMaxCapacity.toLong()).toInt())
        var white: OwnedTexture? = null
        try {
            white = createWhiteTexture()
            writeImage(initial.set, WHITE_TEXTURE_INDEX, white.view)
            sizes.put(WHITE_TEXTURE_INDEX, packSize(1, 1))
            whiteTexture = white
            descriptors = initial
        } catch (failure: Throwable) {
            VK10.vkDestroyDescriptorPool(device, initial.pool, null)
            white?.let { texture -> context.retire(context.lastSubmittedToken()) { destroyOwnedTexture(texture) } }
            throw failure
        }
    }

    private fun growDescriptors() {
        val previous = checkNotNull(descriptors)
        check(previous.capacity < deviceMaxCapacity) { "Tracer texture array is full ($deviceMaxCapacity descriptors)" }
        val next = allocateDescriptors(minOf(previous.capacity * 2L, deviceMaxCapacity.toLong()).toInt())
        try {
            MemoryStack.stackPush().use { stack ->
                // vkUpdateDescriptorSets permits copies of destroyed and uninitialized entries in unused slots.
                val copies = VkCopyDescriptorSet.calloc(1, stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET).srcSet(previous.set).dstSet(next.set)
                    .descriptorCount(nextIndex)
                VK10.vkUpdateDescriptorSets(device, null, copies)
            }
        } catch (failure: Throwable) {
            VK10.vkDestroyDescriptorPool(device, next.pool, null)
            throw failure
        }
        descriptors = next
        context.retire(context.lastSubmittedToken()) { VK10.vkDestroyDescriptorPool(device, previous.pool, null) }
    }

    private fun writeImage(set: Long, index: Int, view: Long) = MemoryStack.stackPush().use { stack ->
        val info = VkDescriptorImageInfo.calloc(1, stack)
            .imageView(view).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
        val write = VkWriteDescriptorSet.calloc(1, stack)
            .sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
            .dstSet(set).dstBinding(0).dstArrayElement(index).descriptorCount(1)
            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE).pImageInfo(info)
        VK10.vkUpdateDescriptorSets(device, write, null)
    }

    private fun createWhiteTexture(): OwnedTexture = createOwnedTexture(1, 1) { stack, command, image, range ->
        val barriers = VkImageMemoryBarrier.calloc(1, stack)
        val barrier = barriers[0].sType(VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER).image(image)
            .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
            .subresourceRange(range[0])
            .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
            .dstAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
        VK10.vkCmdPipelineBarrier(
            command, VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            0, null, null, barriers,
        )
        val color = VkClearColorValue.calloc(stack)
        val channels = color.float32()
        while (channels.hasRemaining()) channels.put(1f)
        VK10.vkCmdClearColorImage(command, image, VK10.VK_IMAGE_LAYOUT_GENERAL, color, range)
        barrier.oldLayout(VK10.VK_IMAGE_LAYOUT_GENERAL).srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
            .dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT)
        val dstStage = VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or
            if (context.rayTracingPipelineEnabled) KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR else 0
        VK10.vkCmdPipelineBarrier(
            command, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, dstStage,
            0, null, null, barriers,
        )
    }

    private fun createCompositeTexture(width: Int, height: Int, rgba: ByteArray): OwnedTexture =
        createOwnedTexture(width, height) { stack, command, image, range ->
            val staging = ByteBuffer.allocateDirect(rgba.size).put(rgba).flip()
            val upload = context.uploadTransient(staging, 4L, GpuBuffer.USAGE_COPY_SRC)
            val barriers = VkImageMemoryBarrier.calloc(1, stack)
            val barrier = barriers[0].sType(VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER).image(image)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .subresourceRange(range[0])
                .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                .dstAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
            VK10.vkCmdPipelineBarrier(
                command, VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                0, null, null, barriers,
            )
            val region = VkBufferImageCopy.calloc(1, stack)
            region[0].bufferOffset(upload.offset).bufferRowLength(0).bufferImageHeight(0)
            region[0].imageSubresource()
                .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1)
            region[0].imageOffset().set(0, 0, 0)
            region[0].imageExtent().set(width, height, 1)
            VK10.vkCmdCopyBufferToImage(command, upload.buffer, image, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region)
            barrier.oldLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL).newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                .srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT)
            val dstStage = VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or
                if (context.rayTracingPipelineEnabled) KHRRayTracingPipeline.VK_PIPELINE_STAGE_RAY_TRACING_SHADER_BIT_KHR else 0
            VK10.vkCmdPipelineBarrier(
                command, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, dstStage,
                0, null, null, barriers,
            )
        }

    private inline fun createOwnedTexture(
        width: Int,
        height: Int,
        recordUpload: (MemoryStack, org.lwjgl.vulkan.VkCommandBuffer, Long, VkImageSubresourceRange.Buffer) -> Unit,
    ): OwnedTexture = MemoryStack.stackPush().use { stack ->
        val vma = VulkanMemory.allocatorOf(device)
        val format = VK10.VK_FORMAT_R8G8B8A8_UNORM
        val create = VkImageCreateInfo.calloc(stack).sType(VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
            .imageType(VK10.VK_IMAGE_TYPE_2D).format(format).mipLevels(1).arrayLayers(1)
            .samples(VK10.VK_SAMPLE_COUNT_1_BIT).tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
            .usage(VK10.VK_IMAGE_USAGE_SAMPLED_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT)
            .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE).initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
        create.extent().set(width, height, 1)
        val placement = VmaAllocationCreateInfo.calloc(stack).usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE)
        val handle = stack.mallocLong(1)
        val allocation = stack.mallocPointer(1)
        val info = VmaAllocationInfo.calloc(stack)
        checkVk(Vma.vmaCreateImage(vma, create, placement, handle, allocation, info), "vmaCreateImage (tracer owned)")
        val image = handle[0]
        val memory = allocation[0]
        var view = VK10.VK_NULL_HANDLE
        try {
            GpuMemoryLedger.record(vma, memory, info.size(), info.memoryType())
            val range = VkImageSubresourceRange.calloc(1, stack)
                .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1)
            val viewInfo = VkImageViewCreateInfo.calloc(stack).sType(VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                .image(image).viewType(VK10.VK_IMAGE_VIEW_TYPE_2D).format(format).subresourceRange(range[0])
            checkVk(VK10.vkCreateImageView(device, viewInfo, null, handle), "vkCreateImageView (tracer owned)")
            view = handle[0]
            val command = context.allocateRecordingCommandBuffer()
            recordUpload(stack, command, image, range)
            context.enqueueOnEngineEncoder(command)
            OwnedTexture(image, view, memory)
        } catch (failure: Throwable) {
            destroyOwnedTexture(OwnedTexture(image, view, memory))
            throw failure
        }
    }

    private fun destroyOwnedTexture(texture: OwnedTexture) {
        VK10.vkDestroyImageView(device, texture.view, null)
        GpuMemoryLedger.release(texture.allocation)
        Vma.vmaDestroyImage(VulkanMemory.allocatorOf(device), texture.image, texture.allocation)
    }

    private fun createLayout(): Long = MemoryStack.stackPush().use { stack ->
        val stages = VK10.VK_SHADER_STAGE_COMPUTE_BIT or if (context.rayTracingPipelineEnabled) {
            KHRRayTracingPipeline.VK_SHADER_STAGE_RAYGEN_BIT_KHR or
                KHRRayTracingPipeline.VK_SHADER_STAGE_ANY_HIT_BIT_KHR or
                KHRRayTracingPipeline.VK_SHADER_STAGE_CLOSEST_HIT_BIT_KHR or
                KHRRayTracingPipeline.VK_SHADER_STAGE_MISS_BIT_KHR
        } else 0
        val binding = VkDescriptorSetLayoutBinding.calloc(1, stack)
            .binding(0).descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE)
            .descriptorCount(deviceMaxCapacity).stageFlags(stages)
        val flags = VkDescriptorSetLayoutBindingFlagsCreateInfo.calloc(stack)
            .sType(VK12.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_BINDING_FLAGS_CREATE_INFO)
            .pBindingFlags(stack.ints(VK12.VK_DESCRIPTOR_BINDING_PARTIALLY_BOUND_BIT or
                VK12.VK_DESCRIPTOR_BINDING_UPDATE_AFTER_BIND_BIT or
                VK12.VK_DESCRIPTOR_BINDING_VARIABLE_DESCRIPTOR_COUNT_BIT))
        val create = VkDescriptorSetLayoutCreateInfo.calloc(stack)
            .sType(VK10.VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO)
            .flags(VK12.VK_DESCRIPTOR_SET_LAYOUT_CREATE_UPDATE_AFTER_BIND_POOL_BIT)
            .pNext(flags.address()).pBindings(binding)
        val handle = stack.mallocLong(1)
        checkVk(VK10.vkCreateDescriptorSetLayout(device, create, null, handle), "vkCreateDescriptorSetLayout")
        handle[0]
    }

    private fun descriptorCapacity(pushedDescriptors: Int): Int = MemoryStack.stackPush().use { stack ->
        val maintenance = VkPhysicalDeviceMaintenance3Properties.calloc(stack)
            .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MAINTENANCE_3_PROPERTIES)
        val indexing = VkPhysicalDeviceDescriptorIndexingProperties.calloc(stack)
            .sType(VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DESCRIPTOR_INDEXING_PROPERTIES)
            .pNext(maintenance.address())
        val properties = VkPhysicalDeviceProperties2.calloc(stack)
            .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2).pNext(indexing.address())
        VK11.vkGetPhysicalDeviceProperties2(context.requireVkPhysicalDevice(), properties)
        minOf(
            indexing.maxDescriptorSetUpdateAfterBindSampledImages().toUInt().toLong() - pushedDescriptors,
            indexing.maxPerStageDescriptorUpdateAfterBindSampledImages().toUInt().toLong() - pushedDescriptors,
            indexing.maxPerStageUpdateAfterBindResources().toUInt().toLong() - pushedDescriptors,
            // The geometric series of pending pools must fit maxUpdateAfterBindDescriptorsInAllPools.
            java.lang.Long.highestOneBit(indexing.maxUpdateAfterBindDescriptorsInAllPools().toUInt().toLong() / 2),
            maintenance.maxPerSetDescriptors().toUInt().toLong(),
            TriangleRecord.FEATURE_TEXTURE_CAPACITY.toLong(),
        ).also {
            check(it >= RESERVED_TEXTURE_COUNT) { "Device cannot bind the tracer's reserved sampled-image descriptors" }
        }.toInt()
    }

    override fun close() {
        val allocation = descriptors
        val white = whiteTexture
        val ownedComposites = composites.values.map { it.texture }
        composites.clear()
        val ownedMaterials = materialTextures.values.toList()
        materialTextures.clear()
        context.retire(context.lastSubmittedToken()) {
            if (allocation != null) VK10.vkDestroyDescriptorPool(device, allocation.pool, null)
            VK10.vkDestroyDescriptorSetLayout(device, layout, null)
            if (white != null) destroyOwnedTexture(white)
            for (texture in ownedComposites) destroyOwnedTexture(texture)
            ownedMaterials.forEach(::destroy)
        }
    }

    companion object {
        fun packSize(width: Int, height: Int): Int = width shl 16 or height
        const val WHITE_TEXTURE_INDEX = TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX + 1
        private const val RESERVED_TEXTURE_COUNT = WHITE_TEXTURE_INDEX + 1
        private const val MIN_INITIAL_CAPACITY = 64
        private const val MATERIAL_TEXTURE_RUN = 3
        private val NO_CLOSED_INDICES = IntArray(0)
    }
}
