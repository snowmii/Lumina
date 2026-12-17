package me.snowmii.lumina.vk.commands

import com.mojang.renderpearl.api.buffers.GpuBuffer
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.GpuMemoryLedger
import me.snowmii.lumina.vk.memory.VulkanMemory
import org.lwjgl.system.MemoryStack
import org.lwjgl.util.vma.Vma
import org.lwjgl.util.vma.VmaAllocationCreateInfo
import org.lwjgl.util.vma.VmaAllocationInfo
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferImageCopy
import org.lwjgl.vulkan.VkClearColorValue
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkImageCopy
import org.lwjgl.vulkan.VkImageCreateInfo
import org.lwjgl.vulkan.VkImageSubresourceLayers
import org.lwjgl.vulkan.VkImageSubresourceRange
import org.lwjgl.vulkan.VkImageViewCreateInfo
import java.nio.ByteBuffer

/** A 2D colour image with a view over all its mips and layers, and its memory. */
class GpuImage private constructor(
    private val device: VkDevice, val image: Long, val view: Long, private val allocation: Long,
) : AutoCloseable {
    override fun close() = destroyImage(device, view, image, allocation)

    companion object {
        fun create2D(
            device: VkDevice, width: Int, height: Int, format: Int, usage: Int, requiredMemory: Int = 0,
            mipLevels: Int = 1, layers: Int = 1, sharedQueueFamilies: IntArray? = null,
        ): GpuImage =
            MemoryStack.stackPush().use { stack ->
                val vma = VulkanMemory.allocatorOf(device)
                val create = VkImageCreateInfo.calloc(stack).sType(VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                    .imageType(VK10.VK_IMAGE_TYPE_2D).format(format).mipLevels(mipLevels).arrayLayers(layers)
                    .samples(VK10.VK_SAMPLE_COUNT_1_BIT).tiling(VK10.VK_IMAGE_TILING_OPTIMAL).usage(usage)
                    .initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
                if (sharedQueueFamilies != null && sharedQueueFamilies.size > 1) {
                    create.sharingMode(VK10.VK_SHARING_MODE_CONCURRENT)
                        .pQueueFamilyIndices(stack.ints(*sharedQueueFamilies))
                } else {
                    create.sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
                }
                create.extent().set(width, height, 1)
                val placement = VmaAllocationCreateInfo.calloc(stack)
                    .usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE)
                    .requiredFlags(requiredMemory)
                val handle = stack.mallocLong(1)
                val allocation = stack.mallocPointer(1)
                val info = VmaAllocationInfo.calloc(stack)
                VulkanMemory.checkVk(
                    Vma.vmaCreateImage(vma, create, placement, handle, allocation, info), "vmaCreateImage",
                )
                val image = handle[0]
                try {
                    GpuMemoryLedger.record(vma, allocation[0], info.size(), info.memoryType())
                    GpuImage(device, image, createImageView(device, image, format, 0, mipLevels, layers), allocation[0])
                } catch (failure: Throwable) {
                    destroyImage(device, VK10.VK_NULL_HANDLE, image, allocation[0])
                    throw failure
                }
            }

        private fun destroyImage(device: VkDevice, view: Long, image: Long, allocation: Long) {
            if (view != VK10.VK_NULL_HANDLE) VK10.vkDestroyImageView(device, view, null)
            GpuMemoryLedger.release(allocation)
            Vma.vmaDestroyImage(VulkanMemory.allocatorOf(device), image, allocation)
        }
    }
}

/** A view of [levels] mips from [baseLevel]; an array view when the image has more than one layer. */
fun createImageView(device: VkDevice, image: Long, format: Int, baseLevel: Int, levels: Int, layers: Int): Long =
    MemoryStack.stackPush().use { stack ->
        val view = VkImageViewCreateInfo.calloc(stack).sType(VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
            .image(image).format(format)
            .viewType(if (layers > 1) VK10.VK_IMAGE_VIEW_TYPE_2D_ARRAY else VK10.VK_IMAGE_VIEW_TYPE_2D)
        view.subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
            .baseMipLevel(baseLevel).levelCount(levels).layerCount(layers)
        val handle = stack.mallocLong(1)
        VulkanMemory.checkVk(VK10.vkCreateImageView(device, view, null, handle), "vkCreateImageView")
        handle[0]
    }

private fun VkImageSubresourceLayers.firstColorLevel() {
    aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1)
}

fun VkCommandBuffer.copyImage(
    source: Long, sourceLayout: Int, destination: Long, destinationLayout: Int, width: Int, height: Int,
) {
    MemoryStack.stackPush().use { stack ->
        val region = VkImageCopy.calloc(1, stack)
        region[0].srcSubresource().firstColorLevel()
        region[0].dstSubresource().firstColorLevel()
        region[0].extent().set(width, height, 1)
        VK10.vkCmdCopyImage(this, source, sourceLayout, destination, destinationLayout, region)
    }
}

internal fun VkCommandBuffer.copyMipChain(
    source: Long, destination: Long, x: Int, y: Int, width: Int, height: Int,
    mipLevels: Int, layer: Int, regions: VkImageCopy.Buffer,
) {
    regions.limit(mipLevels)
    for (level in 0..<mipLevels) {
        val region = regions[level]
        region.srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
            .mipLevel(level).baseArrayLayer(0).layerCount(1)
        region.dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
            .mipLevel(level).baseArrayLayer(layer).layerCount(1)
        region.dstOffset().set(x shr level, y shr level, 0)
        region.extent().set(maxOf(1, width shr level), maxOf(1, height shr level), 1)
    }
    VK10.vkCmdCopyImage(
        this, source, VK10.VK_IMAGE_LAYOUT_GENERAL,
        destination, VK10.VK_IMAGE_LAYOUT_GENERAL, regions,
    )
}

/** For images in GENERAL layout, which RenderPearl and Lumina keep readable images in. */
fun VkCommandBuffer.copyImageToBuffer(image: Long, buffer: Long, offset: Long, width: Int, height: Int) {
    MemoryStack.stackPush().use { stack ->
        val region = VkBufferImageCopy.calloc(1, stack)
        region[0].bufferOffset(offset)
        region[0].imageSubresource().firstColorLevel()
        region[0].imageExtent().set(width, height, 1)
        VK10.vkCmdCopyImageToBuffer(this, image, VK10.VK_IMAGE_LAYOUT_GENERAL, buffer, region)
    }
}

/** Fills every channel of a GENERAL-layout colour image with [value]. */
fun VkCommandBuffer.clearColorImage(image: Long, value: Float) =
    clearColorImage(image, value, value, value, value, VK10.VK_IMAGE_LAYOUT_GENERAL)

fun VkCommandBuffer.clearColorImage(
    image: Long, r: Float, g: Float, b: Float, a: Float, layout: Int = VK10.VK_IMAGE_LAYOUT_GENERAL,
) {
    MemoryStack.stackPush().use { stack ->
        val color = VkClearColorValue.calloc(stack)
        color.float32(0, r).float32(1, g).float32(2, b).float32(3, a)
        val range = VkImageSubresourceRange.calloc(stack)
            .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1)
        VK10.vkCmdClearColorImage(this, image, layout, color, range)
    }
}

internal class Rgba8Patch(val x: Int, val y: Int, val width: Int, val height: Int, val rgba: ByteArray)

internal fun VulkanContext.createWhiteSampledTexture(): GpuImage = createSampledRgba8Image(1, 1) { command, image ->
    command.imageBarriers(
        VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
        listOf(
            ImageTransition(
                image, VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_GENERAL,
                0, VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
            ),
        ),
    )
    command.clearColorImage(image, 1f)
    makeSampled(command, image, VK10.VK_IMAGE_LAYOUT_GENERAL)
}.first

internal fun VulkanContext.createSampledRgba8Texture(width: Int, height: Int, rgba: ByteArray): GpuImage =
    createPatchedRgba8Texture(width, height, 0, listOf(Rgba8Patch(0, 0, width, height, rgba)))

private const val TRANSIENT_IMAGE_UPLOAD_BYTES = 4L * 1024L * 1024L
private const val IMAGE_COPY_REGION_BATCH = 256

internal class StagedRgba8Texture(
    val texture: GpuImage,
    val staging: DeviceBuffer?,
    val clearArgb: Int,
    val patches: List<Rgba8Patch>,
    val fullCover: Boolean,
) : AutoCloseable {
    override fun close() {
        staging?.close()
        texture.close()
    }
}

internal fun preparePatchedRgba8Texture(
    device: VkDevice,
    sharedQueueFamilies: IntArray?,
    width: Int,
    height: Int,
    clearArgb: Int,
    patches: List<Rgba8Patch>,
): StagedRgba8Texture {
    val totalBytes = validateRgba8Patches(width, height, patches)
    val fullCover = isFullCover(width, height, patches)
    val texture = GpuImage.create2D(
        device, width, height, VK10.VK_FORMAT_R8G8B8A8_UNORM,
        VK10.VK_IMAGE_USAGE_SAMPLED_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT,
        sharedQueueFamilies = sharedQueueFamilies,
    )
    val staging = try {
        if (totalBytes > 0L) {
            DeviceBuffer.createStaging(device, totalBytes).also { buffer ->
                val target = buffer.mapped()
                for (patch in patches) target.put(patch.rgba)
            }
        } else null
    } catch (failure: Throwable) {
        texture.close()
        throw failure
    }
    return StagedRgba8Texture(texture, staging, clearArgb, patches, fullCover)
}

internal fun VkCommandBuffer.recordPatchedRgba8Upload(
    staged: StagedRgba8Texture,
    dstStageMask: Int,
    dstAccessMask: Int,
) {
    recordPatchedRgba8Copy(
        staged.texture.image, staged.clearArgb, staged.patches, staged.fullCover,
        staged.staging?.handle() ?: VK10.VK_NULL_HANDLE, 0L, dstStageMask, dstAccessMask,
    )
}

internal fun VulkanContext.createPatchedRgba8Texture(
    width: Int,
    height: Int,
    clearArgb: Int,
    patches: List<Rgba8Patch>,
): GpuImage {
    val totalBytes = validateRgba8Patches(width, height, patches)
    val fullCover = isFullCover(width, height, patches)
    val staging = if (totalBytes > TRANSIENT_IMAGE_UPLOAD_BYTES) {
        DeviceBuffer.createStaging(requireVkDevice(), totalBytes).also { buffer ->
            val target = buffer.mapped()
            for (patch in patches) target.put(patch.rgba)
        }
    } else {
        null
    }
    val (texture, token) = try {
        createSampledRgba8Image(width, height) { command, image ->
            val srcBuffer: Long
            val baseOffset: Long
            if (patches.isEmpty()) {
                srcBuffer = VK10.VK_NULL_HANDLE
                baseOffset = 0L
            } else if (staging != null) {
                srcBuffer = staging.handle()
                baseOffset = 0L
            } else {
                val temp = ByteBuffer.allocateDirect(totalBytes.toInt())
                for (patch in patches) temp.put(patch.rgba)
                val upload = uploadTransient(temp.flip(), Int.SIZE_BYTES.toLong(), GpuBuffer.USAGE_COPY_SRC)
                srcBuffer = upload.buffer
                baseOffset = upload.offset
            }
            command.recordPatchedRgba8Copy(
                image, clearArgb, patches, fullCover, srcBuffer, baseOffset,
                shaderStages, VK10.VK_ACCESS_SHADER_READ_BIT,
            )
        }
    } catch (failure: Throwable) {
        staging?.close()
        throw failure
    }
    if (staging != null) retire(token) { staging.close() }
    return texture
}

private fun validateRgba8Patches(width: Int, height: Int, patches: List<Rgba8Patch>): Long {
    var totalBytes = 0L
    for (patch in patches) {
        require(
            patch.x >= 0 && patch.y >= 0 && patch.width > 0 && patch.height > 0 &&
                patch.x + patch.width <= width && patch.y + patch.height <= height &&
                patch.rgba.size == patch.width * patch.height * Int.SIZE_BYTES,
        ) { "RGBA8 patch (${patch.x},${patch.y} ${patch.width}x${patch.height}) does not fit ${width}x$height" }
        totalBytes += patch.rgba.size.toLong()
    }
    return totalBytes
}

private fun isFullCover(width: Int, height: Int, patches: List<Rgba8Patch>): Boolean =
    patches.size == 1 && patches[0].let { it.x == 0 && it.y == 0 && it.width == width && it.height == height }

private fun VkCommandBuffer.recordPatchedRgba8Copy(
    image: Long,
    clearArgb: Int,
    patches: List<Rgba8Patch>,
    fullCover: Boolean,
    srcBuffer: Long,
    baseOffset: Long,
    dstStageMask: Int,
    dstAccessMask: Int,
) {
    imageBarriers(
        VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
        listOf(
            ImageTransition(
                image, VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                0, VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
            ),
        ),
    )
    if (!fullCover) {
        clearColorImage(
            image,
            (clearArgb ushr 16 and 0xFF) / 255f,
            (clearArgb ushr 8 and 0xFF) / 255f,
            (clearArgb and 0xFF) / 255f,
            (clearArgb ushr 24 and 0xFF) / 255f,
            VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        )
        if (patches.isNotEmpty()) {
            imageBarriers(
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                listOf(
                    ImageTransition(
                        image, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                        VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                        VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                    ),
                ),
            )
        }
    }
    if (patches.isNotEmpty()) {
        var offset = baseOffset
        var start = 0
        while (start < patches.size) {
            val count = minOf(IMAGE_COPY_REGION_BATCH, patches.size - start)
            MemoryStack.stackPush().use { stack ->
                val regions = VkBufferImageCopy.calloc(count, stack)
                for (i in 0..<count) {
                    val patch = patches[start + i]
                    regions[i].bufferOffset(offset)
                    regions[i].imageSubresource().firstColorLevel()
                    regions[i].imageOffset().set(patch.x, patch.y, 0)
                    regions[i].imageExtent().set(patch.width, patch.height, 1)
                    offset += patch.rgba.size.toLong()
                }
                VK10.vkCmdCopyBufferToImage(
                    this, srcBuffer, image, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, regions,
                )
            }
            start += count
        }
    }
    imageBarriers(
        VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, dstStageMask,
        listOf(
            ImageTransition(
                image, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK10.VK_IMAGE_LAYOUT_GENERAL,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT, dstAccessMask,
            ),
        ),
    )
}

private fun VulkanContext.makeSampled(command: VkCommandBuffer, image: Long, from: Int) {
    command.imageBarriers(
        VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, shaderStages,
        listOf(
            ImageTransition(
                image, from, VK10.VK_IMAGE_LAYOUT_GENERAL,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_SHADER_READ_BIT,
            ),
        ),
    )
}

private inline fun VulkanContext.createSampledRgba8Image(
    width: Int,
    height: Int,
    recordUpload: (VkCommandBuffer, Long) -> Unit,
): Pair<GpuImage, CompletionToken> {
    val device = requireVkDevice()
    val texture = GpuImage.create2D(
        device, width, height, VK10.VK_FORMAT_R8G8B8A8_UNORM,
        VK10.VK_IMAGE_USAGE_SAMPLED_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT,
    )
    val token = try {
        val command = allocateRecordingCommandBuffer()
        recordUpload(command, texture.image)
        enqueueOnEngineEncoder(command)
    } catch (failure: Throwable) {
        texture.close()
        throw failure
    }
    return texture to token
}
