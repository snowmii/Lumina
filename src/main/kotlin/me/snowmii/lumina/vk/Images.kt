package me.snowmii.lumina.vk.commands

import com.mojang.renderpearl.api.textures.GpuTextureView
import com.mojang.renderpearl.backend.vulkan.VulkanConst
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.GpuMemoryLedger
import me.snowmii.lumina.vk.memory.VulkanMemory
import me.snowmii.lumina.vk.withStack
import org.lwjgl.util.vma.Vma
import org.lwjgl.util.vma.VmaAllocationCreateInfo
import org.lwjgl.util.vma.VmaAllocationInfo
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkBufferImageCopy
import org.lwjgl.vulkan.VkBufferMemoryBarrier
import org.lwjgl.vulkan.VkClearColorValue
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkImageCopy
import org.lwjgl.vulkan.VkImageCreateInfo
import org.lwjgl.vulkan.VkImageMemoryBarrier
import org.lwjgl.vulkan.VkImageSubresourceLayers
import org.lwjgl.vulkan.VkImageSubresourceRange
import org.lwjgl.vulkan.VkImageViewCreateInfo
import org.lwjgl.vulkan.VkMemoryBarrier

@JvmRecord
data class ImageBinding(val view: Long, val image: Long, val format: Int, val sampler: Long = VK10.VK_NULL_HANDLE)

fun imageBindingOf(view: GpuTextureView?): ImageBinding? = (view as? VulkanGpuTextureView)?.let {
    ImageBinding(it.vkImageView(), it.texture().vkImage(), VulkanConst.toVk(it.texture().format))
}

class ImageTransition(val image: Long, val from: Int, val to: Int, val srcAccess: Int, val dstAccess: Int)

class GpuImage private constructor(
    private val device: VkDevice, val image: Long, val view: Long, private val allocation: Long,
) : AutoCloseable {
    override fun close() = destroy(device, view, image, allocation)

    companion object {
        fun create2D(
            device: VkDevice, width: Int, height: Int, format: Int, usage: Int, requiredMemory: Int = 0,
            mipLevels: Int = 1, layers: Int = 1, sharedQueueFamilies: IntArray? = null, arrayView: Boolean = false,
        ): GpuImage = withStack { s ->
            val vma = VulkanMemory.allocatorOf(device)
            val create = VkImageCreateInfo.calloc(s).sType(VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                .imageType(VK10.VK_IMAGE_TYPE_2D).format(format).mipLevels(mipLevels).arrayLayers(layers)
                .samples(VK10.VK_SAMPLE_COUNT_1_BIT).tiling(VK10.VK_IMAGE_TILING_OPTIMAL).usage(usage)
                .initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
            if (sharedQueueFamilies != null && sharedQueueFamilies.size >= 2) create.sharingMode(VK10.VK_SHARING_MODE_CONCURRENT)
                .pQueueFamilyIndices(s.ints(*sharedQueueFamilies))
            else create.sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
            create.extent().set(width, height, 1)
            val placement =
                VmaAllocationCreateInfo.calloc(s).usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE).requiredFlags(requiredMemory)
            val handle = s.mallocLong(1)
            val alloc = s.mallocPointer(1)
            val info = VmaAllocationInfo.calloc(s)
            VulkanMemory.checkVk(Vma.vmaCreateImage(vma, create, placement, handle, alloc, info), "vmaCreateImage")
            try {
                GpuMemoryLedger.record(vma, alloc[0], info.size(), info.memoryType())
                GpuImage(
                    device,
                    handle[0],
                    createImageView(device, handle[0], format, 0, mipLevels, layers, arrayView),
                    alloc[0],
                )
            } catch (t: Throwable) {
                destroy(device, VK10.VK_NULL_HANDLE, handle[0], alloc[0]); throw t
            }
        }

        private fun destroy(device: VkDevice, view: Long, image: Long, alloc: Long) {
            if (view != VK10.VK_NULL_HANDLE) VK10.vkDestroyImageView(device, view, null)
            GpuMemoryLedger.release(alloc)
            Vma.vmaDestroyImage(VulkanMemory.allocatorOf(device), image, alloc)
        }
    }
}

fun createImageView(
    device: VkDevice,
    image: Long,
    format: Int,
    baseLevel: Int,
    levels: Int,
    layers: Int,
    arrayView: Boolean = false,
): Long = withStack { s ->
    val info = VkImageViewCreateInfo.calloc(s).sType(VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO).image(image).format(format)
        .viewType(if (arrayView || layers > 1) VK10.VK_IMAGE_VIEW_TYPE_2D_ARRAY else VK10.VK_IMAGE_VIEW_TYPE_2D)
    info.subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(baseLevel).levelCount(levels)
        .layerCount(layers)
    s.mallocLong(1).also { VulkanMemory.checkVk(VK10.vkCreateImageView(device, info, null, it), "vkCreateImageView") }[0]
}

class ResizableImage(
    private val context: VulkanContext, private val defaultFormat: Int = VK10.VK_FORMAT_UNDEFINED,
    private val usage: Int, private val requiredMemory: Int = VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
    private val dstStage: Int = VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
    private val dstAccess: Int = VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT,
) : AutoCloseable {
    var current: GpuImage? = null; private set
    var width: Int = 0; private set
    var height: Int = 0; private set
    var format: Int = VK10.VK_FORMAT_UNDEFINED; private set
    val binding: ImageBinding? get() = current?.let { ImageBinding(it.view, it.image, format) }
    fun bindingOrCreateDummy(command: VkCommandBuffer): ImageBinding =
        binding ?: run { ensure(command, 1, 1); checkNotNull(binding) }

    fun ensure(
        command: VkCommandBuffer,
        width: Int,
        height: Int,
        format: Int = defaultFormat,
        dstStage: Int = this.dstStage,
        dstAccess: Int = this.dstAccess,
    ): GpuImage {
        require(width > 0 && height > 0 && format != VK10.VK_FORMAT_UNDEFINED)
        current?.let { if (this.width == width && this.height == height && this.format == format) return it }
        val created = GpuImage.create2D(context.vkDevice, width, height, format, usage, requiredMemory)
        retire()
        current = created; this.width = width; this.height = height; this.format = format
        command.transitionToGeneral(dstStage, dstAccess, created.image)
        return created
    }

    fun retire() {
        release()?.let { prev -> context.retire(context.lastSubmittedToken()) { prev.close() } }
    }

    override fun close() {
        release()?.close()
    }

    private fun release(): GpuImage? = current.also { current = null; width = 0; height = 0; format = VK10.VK_FORMAT_UNDEFINED }
}

class Rgba8Patch(val x: Int, val y: Int, val width: Int, val height: Int, val rgba: ByteArray)

class StagedRgba8Texture(
    val texture: GpuImage,
    val staging: DeviceBuffer?,
    val clearArgb: Int,
    val patches: List<Rgba8Patch>,
    val fullCover: Boolean,
) : AutoCloseable {
    override fun close() {
        staging?.close(); texture.close()
    }
}

fun stageRgba8Texture(
    device: VkDevice,
    sharedQueueFamilies: IntArray?,
    width: Int,
    height: Int,
    rgba: ByteArray,
): StagedRgba8Texture =
    stagePatchedRgba8Texture(device, sharedQueueFamilies, width, height, 0, listOf(Rgba8Patch(0, 0, width, height, rgba)))

fun stagePatchedRgba8Texture(
    device: VkDevice,
    sharedQueueFamilies: IntArray?,
    width: Int,
    height: Int,
    clearArgb: Int,
    patches: List<Rgba8Patch>,
): StagedRgba8Texture {
    var total = 0L
    for (p in patches) {
        require(p.x >= 0 && p.y >= 0 && p.width > 0 && p.height > 0 && p.x + p.width <= width && p.y + p.height <= height && p.rgba.size == p.width * p.height * 4)
        total += p.rgba.size.toLong()
    }
    val fullCover = patches.size == 1 && patches[0].let { it.x == 0 && it.y == 0 && it.width == width && it.height == height }
    val tex = GpuImage.create2D(
        device,
        width,
        height,
        VK10.VK_FORMAT_R8G8B8A8_UNORM,
        VK10.VK_IMAGE_USAGE_SAMPLED_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT,
        sharedQueueFamilies = sharedQueueFamilies,
    )
    val staging = try {
        if (total > 0L) DeviceBuffer.createStaging(device, total)
            .also { b -> b.mapped().apply { patches.forEach { put(it.rgba) } } } else null
    } catch (t: Throwable) {
        tex.close(); throw t
    }
    return StagedRgba8Texture(tex, staging, clearArgb, patches, fullCover)
}

fun VkCommandBuffer.recordRgba8Copy(staged: StagedRgba8Texture, dstStage: Int, dstAccess: Int) {
    val img = staged.texture.image
    val dstOpt = VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL
    imageBarriers(
        VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
        VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
        listOf(ImageTransition(img, VK10.VK_IMAGE_LAYOUT_UNDEFINED, dstOpt, 0, VK10.VK_ACCESS_TRANSFER_WRITE_BIT)),
    )
    if (!staged.fullCover) {
        val c = staged.clearArgb
        clearColorImage(
            img,
            (c ushr 16 and 0xFF) / 255f,
            (c ushr 8 and 0xFF) / 255f,
            (c and 0xFF) / 255f,
            (c ushr 24 and 0xFF) / 255f,
            dstOpt,
        )
        if (staged.patches.isNotEmpty()) imageBarriers(
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            listOf(ImageTransition(img, dstOpt, dstOpt, VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT)),
        )
    }
    var offset = 0L
    var start = 0
    val src = staged.staging?.handle() ?: VK10.VK_NULL_HANDLE
    while (start < staged.patches.size) {
        val count = minOf(256, staged.patches.size - start)
        withStack { s ->
            val regions = VkBufferImageCopy.calloc(count, s)
            for (i in 0..<count) {
                val p = staged.patches[start + i]
                regions[i].bufferOffset(offset).imageSubresource().firstColorLevel()
                regions[i].imageOffset().set(p.x, p.y, 0); regions[i].imageExtent().set(p.width, p.height, 1)
                offset += p.rgba.size.toLong()
            }
            VK10.vkCmdCopyBufferToImage(this, src, img, dstOpt, regions)
        }
        start += count
    }
    imageBarriers(
        VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
        dstStage,
        listOf(ImageTransition(img, dstOpt, VK10.VK_IMAGE_LAYOUT_GENERAL, VK10.VK_ACCESS_TRANSFER_WRITE_BIT, dstAccess)),
    )
}

fun VulkanContext.createWhiteSampledTexture(): GpuImage =
    GpuImage.create2D(
        vkDevice,
        1,
        1,
        VK10.VK_FORMAT_R8G8B8A8_UNORM,
        VK10.VK_IMAGE_USAGE_SAMPLED_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT,
    ).also { tex ->
        try {
            val cmd = allocateRecordingCommandBuffer()
            cmd.transitionToGeneral(VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT, tex.image)
            cmd.clearColorImage(tex.image, 1f)
            cmd.imageBarriers(
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                shaderStages,
                listOf(
                    ImageTransition(
                        tex.image,
                        VK10.VK_IMAGE_LAYOUT_GENERAL,
                        VK10.VK_IMAGE_LAYOUT_GENERAL,
                        VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                        VK10.VK_ACCESS_SHADER_READ_BIT,
                    ),
                ),
            )
            enqueueOnEngineEncoder(cmd)
        } catch (t: Throwable) {
            tex.close(); throw t
        }
    }

private const val BUILD_STAGE = KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR
private const val CONSUMER_STAGES =
    BUILD_STAGE or VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT or VK10.VK_PIPELINE_STAGE_TRANSFER_BIT
private const val AS_READ = KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR

private fun VkImageSubresourceLayers.firstColorLevel() {
    aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1)
}

private fun VkImageMemoryBarrier.fill(
    image: Long,
    from: Int,
    to: Int,
    srcAccess: Int,
    dstAccess: Int,
    levels: Int,
    layers: Int,
) {
    sType(VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER).image(image).oldLayout(from).newLayout(to).srcAccessMask(srcAccess)
        .dstAccessMask(dstAccess)
        .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
        .subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(levels).layerCount(layers)
}

fun VkCommandBuffer.memoryBarrier(srcStage: Int, dstStage: Int, srcAccess: Int, dstAccess: Int) = withStack { s ->
    VK10.vkCmdPipelineBarrier(
        this,
        srcStage,
        dstStage,
        0,
        VkMemoryBarrier.calloc(1, s)
            .also { it[0].sType(VK10.VK_STRUCTURE_TYPE_MEMORY_BARRIER).srcAccessMask(srcAccess).dstAccessMask(dstAccess) },
        null,
        null,
    )
}

fun VkCommandBuffer.bufferBarrier(buffer: Long, size: Long, srcStage: Int, dstStage: Int, srcAccess: Int, dstAccess: Int) =
    withStack { s ->
        val b = VkBufferMemoryBarrier.calloc(1, s).also {
            it[0].sType(VK10.VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER).srcAccessMask(srcAccess).dstAccessMask(dstAccess)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .buffer(buffer).offset(0L).size(size)
        }
        VK10.vkCmdPipelineBarrier(this, srcStage, dstStage, 0, null, b, null)
    }

fun VkCommandBuffer.imageBarriers(srcStage: Int, dstStage: Int, transitions: List<ImageTransition>) = withStack { s ->
    val bs = VkImageMemoryBarrier.calloc(transitions.size, s)
    transitions.forEachIndexed { i, t ->
        bs[i].fill(
            t.image,
            t.from,
            t.to,
            t.srcAccess,
            t.dstAccess,
            VK10.VK_REMAINING_MIP_LEVELS,
            VK10.VK_REMAINING_ARRAY_LAYERS,
        )
    }
    VK10.vkCmdPipelineBarrier(this, srcStage, dstStage, 0, null, null, bs)
}

fun VkCommandBuffer.transitionToGeneral(
    dstStage: Int,
    dstAccess: Int,
    vararg images: Long,
    levelCount: Int = VK10.VK_REMAINING_MIP_LEVELS,
    layerCount: Int = VK10.VK_REMAINING_ARRAY_LAYERS,
) = withStack { s ->
    val bs = VkImageMemoryBarrier.calloc(images.size, s)
    images.forEachIndexed { i, img ->
        bs[i].fill(
            img,
            VK10.VK_IMAGE_LAYOUT_UNDEFINED,
            VK10.VK_IMAGE_LAYOUT_GENERAL,
            0,
            dstAccess,
            levelCount,
            layerCount,
        )
    }
    VK10.vkCmdPipelineBarrier(this, VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, dstStage, 0, null, null, bs)
}

inline fun VkCommandBuffer.transferBetweenShaders(shaderStages: Int, record: () -> Unit) {
    val stages = shaderStages or VK10.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT
    val rw = VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_SHADER_WRITE_BIT
    memoryBarrier(
        stages,
        VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
        rw,
        VK10.VK_ACCESS_TRANSFER_READ_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
    )
    record()
    memoryBarrier(
        VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
        stages,
        VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
        rw or VK10.VK_ACCESS_INDIRECT_COMMAND_READ_BIT,
    )
}

fun VkCommandBuffer.barrierAfterTransfer() = memoryBarrier(
    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
    CONSUMER_STAGES,
    VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
    AS_READ or VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_TRANSFER_READ_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
)

fun VkCommandBuffer.barrierAfterComputeWrites() = memoryBarrier(
    VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
    CONSUMER_STAGES,
    VK10.VK_ACCESS_SHADER_WRITE_BIT,
    VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_TRANSFER_READ_BIT,
)

fun VkCommandBuffer.barrierAfterAccelerationStructureBuild() =
    (AS_READ or KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR).let { rw ->
        memoryBarrier(
            BUILD_STAGE,
            CONSUMER_STAGES,
            rw,
            rw or VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_TRANSFER_READ_BIT,
        )
    }

fun VkCommandBuffer.copyBuffer(src: Long, dst: Long, size: Long, srcOff: Long = 0L, dstOff: Long = 0L) = withStack { s ->
    VK10.vkCmdCopyBuffer(
        this,
        src,
        dst,
        VkBufferCopy.calloc(1, s).also { it[0].srcOffset(srcOff).dstOffset(dstOff).size(size) },
    )
}

fun VkCommandBuffer.copyImage(src: Long, srcLayout: Int, dst: Long, dstLayout: Int, width: Int, height: Int) = withStack { s ->
    VK10.vkCmdCopyImage(
        this,
        src,
        srcLayout,
        dst,
        dstLayout,
        VkImageCopy.calloc(1, s).also {
            it[0].srcSubresource().firstColorLevel(); it[0].dstSubresource().firstColorLevel(); it[0].extent()
            .set(width, height, 1)
        },
    )
}

fun VkCommandBuffer.copyMipChain(
    src: Long,
    dst: Long,
    x: Int,
    y: Int,
    width: Int,
    height: Int,
    mipLevels: Int,
    layer: Int,
    regions: VkImageCopy.Buffer,
) {
    regions.limit(mipLevels)
    for (lvl in 0..<mipLevels) regions[lvl].apply {
        srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(lvl).baseArrayLayer(0).layerCount(1)
        dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(lvl).baseArrayLayer(layer).layerCount(1)
        dstOffset().set(x shr lvl, y shr lvl, 0); extent().set(maxOf(1, width shr lvl), maxOf(1, height shr lvl), 1)
    }
    VK10.vkCmdCopyImage(this, src, VK10.VK_IMAGE_LAYOUT_GENERAL, dst, VK10.VK_IMAGE_LAYOUT_GENERAL, regions)
}

fun VkCommandBuffer.copyImageToBuffer(image: Long, buffer: Long, offset: Long, width: Int, height: Int) = withStack { s ->
    VK10.vkCmdCopyImageToBuffer(
        this,
        image,
        VK10.VK_IMAGE_LAYOUT_GENERAL,
        buffer,
        VkBufferImageCopy.calloc(1, s).also {
            it[0].bufferOffset(offset).imageSubresource().firstColorLevel(); it[0].imageExtent().set(width, height, 1)
        },
    )
}

fun VkCommandBuffer.clearColorImage(image: Long, value: Float) =
    clearColorImage(image, value, value, value, value, VK10.VK_IMAGE_LAYOUT_GENERAL)

fun VkCommandBuffer.clearColorImage(
    image: Long,
    r: Float,
    g: Float,
    b: Float,
    a: Float,
    layout: Int = VK10.VK_IMAGE_LAYOUT_GENERAL,
) = withStack { s ->
    VK10.vkCmdClearColorImage(
        this,
        image,
        layout,
        VkClearColorValue.calloc(s).float32(0, r).float32(1, g).float32(2, b).float32(3, a),
        VkImageSubresourceRange.calloc(s).aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1),
    )
}
