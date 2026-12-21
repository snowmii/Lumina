package me.snowmii.lumina.materials

import com.mojang.blaze3d.platform.NativeImage
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.api.textures.GpuTextureView
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.GpuImage
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.memory.DeviceBuffer
import net.minecraft.client.renderer.texture.Stitcher
import net.minecraft.client.renderer.texture.StitcherException
import net.minecraft.client.resources.metadata.animation.AnimationMetadataSection
import net.minecraft.resources.Identifier
import net.minecraft.util.Mth
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferImageCopy
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkImageMemoryBarrier
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal const val LOOKUP_MAX_LOG2_DIM = 14
internal const val UNPACKED_GRID_SHIFT = LOOKUP_MAX_LOG2_DIM + 1
internal const val LOOKUP_OFFSET_BIAS = 32768
private const val LOOKUP_MAX_DIM = 32767
private const val LOOKUP_MAX_ANISOTROPY = 16
private const val PBR_BUFFER_ALIGN = 16L
private const val MAX_REGIONS_PER_BATCH = 256
internal const val PBR_UPLOAD_BYTES_PER_SUBMIT = 32L * 1024L * 1024L

internal data class PbrAnimationFrame(val index: Int, val time: Int)

internal class PbrAnimation private constructor(val frames: List<PbrAnimationFrame>) {
    private var frame = 0
    private var subFrame = 0
    val currentIndex: Int get() = frames[frame].index

    fun tick(): Boolean {
        if (++subFrame < frames[frame].time) return false
        val previous = currentIndex
        subFrame = 0
        frame = (frame + 1) % frames.size
        return currentIndex != previous
    }

    companion object {
        fun create(metadata: AnimationMetadataSection, frameCount: Int): PbrAnimation? {
            val frames = metadata.frames().orElse(null)?.map {
                PbrAnimationFrame(it.index(), it.timeOr(metadata.defaultFrameTime()))
            } ?: List(frameCount) { PbrAnimationFrame(it, metadata.defaultFrameTime()) }
            val valid = frames.filter { it.index in 0..<frameCount && it.time > 0 }
            if (valid.size <= 1) return null
            return PbrAnimation(valid)
        }
    }
}

internal data class PbrSpriteFootprint(
    val id: Identifier, val x: Int, val y: Int, val width: Int, val height: Int, val padding: Int,
) : Stitcher.Entry {
    override fun name(): Identifier = id
    override fun width(): Int = width
    override fun height(): Int = height
}

internal class PbrAtlasPacking private constructor(
    val width: Int,
    val height: Int,
    val positions: Map<Identifier, Position>,
    val baseWidth: Int,
    val baseHeight: Int,
    val mip: Int,
    private val sprites: List<PbrSpriteFootprint>,
) {
    data class Position(val x: Int, val y: Int, val padding: Int)

    fun lookup(): NativeImage {
        val image = NativeImage(baseWidth shr mip, baseHeight shr mip, true)
        try {
            for (sprite in sprites) {
                val target = positions.getValue(sprite.id)
                val dx = target.x - sprite.x + LOOKUP_OFFSET_BIAS
                val dy = target.y - sprite.y + LOOKUP_OFFSET_BIAS
                val packed = ((dy and 255) shl 24) or ((dx ushr 8) shl 16) or ((dx and 255) shl 8) or (dy ushr 8)
                val x0 = sprite.x shr mip
                val y0 = sprite.y shr mip
                val xEnd = Mth.positiveCeilDiv(sprite.x + sprite.width + 2 * sprite.padding, 1 shl mip)
                val yEnd = Mth.positiveCeilDiv(sprite.y + sprite.height + 2 * sprite.padding, 1 shl mip)
                for (y in y0..<yEnd) for (x in x0..<xEnd) image.setPixel(x, y, packed)
            }
            return image
        } catch (failure: Throwable) {
            image.close()
            throw failure
        }
    }

    companion object {
        fun create(
            baseWidth: Int, baseHeight: Int, mip: Int, sprites: List<PbrSpriteFootprint>,
            sparse: Boolean = true,
        ): PbrAtlasPacking? {
            if (mip !in 0..LOOKUP_MAX_LOG2_DIM || baseWidth !in 1..LOOKUP_MAX_DIM || baseHeight !in 1..LOOKUP_MAX_DIM ||
                Integer.bitCount(baseWidth) != 1 || Integer.bitCount(baseHeight) != 1) return null
            val alignment = 1 shl mip
            if (alignment > minOf(baseWidth, baseHeight)) return null
            if (4L * (baseWidth shr mip) * (baseHeight shr mip) > PBR_UPLOAD_BYTES_PER_SUBMIT) return null
            if (sprites.isEmpty()) {
                return if (sparse) PbrAtlasPacking(alignment, alignment, emptyMap(), baseWidth, baseHeight, mip, emptyList()) else null
            }
            val padding = sprites[0].padding
            val anisotropy = padding / alignment
            if (padding % alignment != 0 || Integer.bitCount(anisotropy) != 1 || anisotropy > LOOKUP_MAX_ANISOTROPY) return null
            if (sprites.any {
                    it.padding != padding || it.x % alignment != 0 || it.y % alignment != 0 ||
                        it.x < 0 || it.y < 0 || it.x + it.width + 2 * padding > baseWidth ||
                        it.y + it.height + 2 * padding > baseHeight
                }) return null
            val limit = maxOf(baseWidth, baseHeight)
            val stitcher = Stitcher<PbrSpriteFootprint>(limit, limit, mip, Integer.numberOfTrailingZeros(anisotropy) + 1)
            for (sprite in sprites) stitcher.registerSprite(sprite)
            try {
                stitcher.stitch()
            } catch (_: StitcherException) {
                return null
            }
            val width = Mth.smallestEncompassingPowerOfTwo(maxOf(stitcher.width, alignment))
            val height = Mth.smallestEncompassingPowerOfTwo(maxOf(stitcher.height, alignment))
            if (width > limit || height > limit) return null
            if (!sparse && 3L * width * height >= 2L * baseWidth * baseHeight) return null
            val positions = HashMap<Identifier, Position>(sprites.size)
            stitcher.gatherSprites { sprite, x, y, border -> positions[sprite.id] = Position(x, y, border) }
            return PbrAtlasPacking(width, height, positions, baseWidth, baseHeight, mip, sprites)
        }
    }
}

internal data class MaterialAtlasUniform(
    val gridWidth: Int,
    val gridHeight: Int,
    val gridShift: Int,
    val invAtlasWidth: Float,
    val invAtlasHeight: Float,
    val maxLod: Float,
)

data class EmissionRegion(
    val id: Identifier,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val mipLevels: Int,
    val animated: Boolean,
)

internal class RawMipChain(
    val frameWidth: Int,
    val frameHeight: Int,
    val levels: Array<IntArray>,
    val levelWidths: IntArray,
    val levelHeights: IntArray,
    val constant: Boolean,
) {
    val frameCount: Int get() = (levelWidths[0] / frameWidth) * (levelHeights[0] / frameHeight)
}

internal class PreparedPbrSprite(
    val id: Identifier,
    val x: Int,
    val y: Int,
    val padding: Int,
    val normalAo: RawMipChain,
    val material: RawMipChain,
    val animation: AnimationMetadataSection?,
)

internal class PreparedEmissionSprite(
    val id: Identifier,
    val frameWidth: Int,
    val frameHeight: Int,
    val frames: Array<Array<ShortArray>>,
    val animation: AnimationMetadataSection?,
) {
    val mipLevels: Int get() = if (frames.isNotEmpty()) frames[0].size else 1
}

internal fun writePaddedPbrFrame(
    source: IntArray,
    srcWidth: Int,
    frameWidth: Int,
    frameHeight: Int,
    index: Int,
    padding: Int,
    out: ByteArray,
    dstOffset: Int = 0,
) {
    val columns = srcWidth / frameWidth
    val frameX = (index % columns) * frameWidth
    val frameY = (index / columns) * frameHeight
    val paddedWidth = frameWidth + padding * 2
    val paddedHeight = frameHeight + padding * 2
    var cursor = dstOffset
    for (y in 0..<paddedHeight) {
        val sy = frameY + (y - padding).coerceIn(0, frameHeight - 1)
        val rowBase = sy * srcWidth
        for (x in 0..<paddedWidth) {
            val sx = frameX + (x - padding).coerceIn(0, frameWidth - 1)
            val pixel = source[rowBase + sx]
            out[cursor++] = (pixel ushr 16).toByte()
            out[cursor++] = (pixel ushr 8).toByte()
            out[cursor++] = pixel.toByte()
            out[cursor++] = (pixel ushr 24).toByte()
        }
    }
}

internal fun emissionMipLevels(width: Int, height: Int): Int {
    val dim = maxOf(width, height).coerceAtLeast(1)
    return 32 - Integer.numberOfLeadingZeros(dim)
}

internal fun bakeEmissionPyramidMips(baseHalf: ShortArray, width: Int, height: Int, mipLevels: Int): Array<ShortArray> {
    val levels = Array(mipLevels) { ShortArray(0) }
    levels[0] = baseHalf
    var prevW = width
    var prevH = height
    var prev = baseHalf
    for (level in 1..<mipLevels) {
        val outW = maxOf(1, prevW shr 1)
        val outH = maxOf(1, prevH shr 1)
        val out = ShortArray(outW * outH)
        for (y in 0..<outH) {
            val sy0 = minOf(y * 2, prevH - 1)
            val sy1 = minOf(sy0 + 1, prevH - 1)
            for (x in 0..<outW) {
                val sx0 = minOf(x * 2, prevW - 1)
                val sx1 = minOf(sx0 + 1, prevW - 1)
                val sum = java.lang.Float.float16ToFloat(prev[sy0 * prevW + sx0]) +
                    java.lang.Float.float16ToFloat(prev[sy0 * prevW + sx1]) +
                    java.lang.Float.float16ToFloat(prev[sy1 * prevW + sx0]) +
                    java.lang.Float.float16ToFloat(prev[sy1 * prevW + sx1])
                out[y * outW + x] = java.lang.Float.floatToFloat16(sum * 0.25f)
            }
        }
        levels[level] = out
        prev = out
        prevW = outW
        prevH = outH
    }
    return levels
}

internal data class EmissionPackLayout(val width: Int, val height: Int, val positions: Map<Identifier, Pair<Int, Int>>)

internal fun packPowerOfTwoTiles(sprites: List<PreparedEmissionSprite>): EmissionPackLayout {
    if (sprites.isEmpty()) return EmissionPackLayout(1, 1, emptyMap())
    val sorted = sprites.sortedByDescending { maxOf(it.frameWidth, it.frameHeight) }
    val firstSize = Mth.smallestEncompassingPowerOfTwo(maxOf(sorted[0].frameWidth, sorted[0].frameHeight).coerceAtLeast(1))
    val area = sorted.sumOf {
        val s = Mth.smallestEncompassingPowerOfTwo(maxOf(it.frameWidth, it.frameHeight).coerceAtLeast(1)).toLong()
        s * s
    }
    var atlasDim = maxOf(firstSize, Mth.smallestEncompassingPowerOfTwo(kotlin.math.ceil(kotlin.math.sqrt(area.toDouble())).toInt().coerceAtLeast(1)))
    data class Slot(val x: Int, val y: Int, val size: Int)
    val free = ArrayList<Slot>()
    free.add(Slot(0, 0, atlasDim))
    val positions = HashMap<Identifier, Pair<Int, Int>>(sorted.size)
    for (sprite in sorted) {
        val needed = Mth.smallestEncompassingPowerOfTwo(maxOf(sprite.frameWidth, sprite.frameHeight).coerceAtLeast(1))
        var bestIdx = -1
        var bestSize = Int.MAX_VALUE
        for (i in free.indices) {
            val s = free[i].size
            if (s in needed..<bestSize) {
                bestSize = s
                bestIdx = i
            }
        }
        if (bestIdx < 0) {
            val old = atlasDim
            atlasDim = old * 2
            free.add(Slot(old, 0, old))
            free.add(Slot(0, old, old))
            free.add(Slot(old, old, old))
            bestIdx = free.lastIndex
        }
        var slot = free.removeAt(bestIdx)
        while (slot.size > needed) {
            val half = slot.size ushr 1
            free.add(Slot(slot.x + half, slot.y, half))
            free.add(Slot(slot.x, slot.y + half, half))
            free.add(Slot(slot.x + half, slot.y + half, half))
            slot = Slot(slot.x, slot.y, half)
        }
        positions[sprite.id] = slot.x to slot.y
    }
    return EmissionPackLayout(atlasDim, atlasDim, positions)
}

internal data class PbrAtlasBufferCopy(
    val bufferOffset: Long,
    val destination: Long,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val mipLevels: Int,
    val layer: Int,
    val bytesPerPixel: Int,
)

internal fun copyPbrAtlasBufferFrames(
    commandBuffer: VkCommandBuffer,
    srcBuffer: Long,
    copies: List<PbrAtlasBufferCopy>,
) {
    if (copies.isEmpty()) return
    var batchCap = 0
    for (copy in copies) {
        batchCap += copy.mipLevels
        if (batchCap >= MAX_REGIONS_PER_BATCH) {
            batchCap = MAX_REGIONS_PER_BATCH
            break
        }
    }
    if (batchCap == 0) return
    MemoryStack.stackPush().use { stack ->
        commandBuffer.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_MEMORY_WRITE_BIT,
            VK10.VK_ACCESS_TRANSFER_READ_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
        )
        val byDestination = HashMap<Long, MutableList<PbrAtlasBufferCopy>>()
        for (copy in copies) byDestination.getOrPut(copy.destination) { ArrayList() }.add(copy)
        val regions = VkBufferImageCopy.calloc(batchCap, stack)
        for ((destination, group) in byDestination) {
            var count = 0
            fun flushBatch() {
                if (count == 0) return
                regions.limit(count)
                VK10.vkCmdCopyBufferToImage(commandBuffer, srcBuffer, destination, VK10.VK_IMAGE_LAYOUT_GENERAL, regions)
                regions.limit(batchCap)
                count = 0
            }
            for (copy in group) {
                var offset = copy.bufferOffset
                for (level in 0..<copy.mipLevels) {
                    if (count == batchCap) flushBatch()
                    val mipW = maxOf(1, copy.width shr level)
                    val mipH = maxOf(1, copy.height shr level)
                    val region = regions[count++]
                    region.bufferOffset(offset).bufferRowLength(0).bufferImageHeight(0)
                    region.imageSubresource()
                        .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                        .mipLevel(level).baseArrayLayer(copy.layer).layerCount(1)
                    region.imageOffset().set(copy.x shr level, copy.y shr level, 0)
                    region.imageExtent().set(mipW, mipH, 1)
                    offset += mipW.toLong() * mipH.toLong() * copy.bytesPerPixel.toLong()
                }
            }
            flushBatch()
        }
        commandBuffer.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or
                VK10.VK_ACCESS_TRANSFER_READ_BIT or
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
        )
    }
}

private fun alignUp(value: Long, alignment: Long): Long = (value + alignment - 1L) and (alignment - 1L).inv()

private fun writePbrFrameMips(
    chain: RawMipChain,
    frameIndex: Int,
    padding: Int,
    mipLevels: Int,
    scratch: ByteArray,
): Int {
    var cursor = 0
    for (level in 0..<mipLevels) {
        val fw = maxOf(1, chain.frameWidth shr level)
        val fh = maxOf(1, chain.frameHeight shr level)
        val mp = padding shr level
        writePaddedPbrFrame(chain.levels[level], chain.levelWidths[level], fw, fh, frameIndex, mp, scratch, cursor)
        cursor += (fw + mp * 2) * (fh + mp * 2) * 4
    }
    return cursor
}

private fun transitionImageMipsToGeneral(cmd: VkCommandBuffer, image: Long, mipLevels: Int, layerCount: Int = 1) {
    MemoryStack.stackPush().use { stack ->
        val barrier = VkImageMemoryBarrier.calloc(1, stack)
            .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
            .image(image)
            .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
            .newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
            .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
            .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
            .dstAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
        barrier[0].subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(mipLevels).layerCount(layerCount)
        VK10.vkCmdPipelineBarrier(
            cmd, VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            0, null, null, barrier,
        )
    }
}

private fun uploadStripBuffer(
    context: VulkanContext,
    animBytes: Long,
    totalBytes: Long,
    fillStaging: (ByteBuffer) -> Unit,
    transition: ((VkCommandBuffer) -> Unit)?,
    initialCopies: List<PbrAtlasBufferCopy>,
): Pair<DeviceBuffer?, CompletionToken> {
    val staging = DeviceBuffer.createStaging(context.vkDevice, totalBytes)
    val deviceStrip = if (animBytes > 0L) {
        try {
            DeviceBuffer.createDeviceLocal(
                context.vkDevice, animBytes,
                VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                deviceAddress = false,
            )
        } catch (failure: Throwable) {
            staging.close()
            throw failure
        }
    } else null
    try {
        fillStaging(staging.mapped().order(ByteOrder.LITTLE_ENDIAN))
        val cmd = context.allocateRecordingCommandBuffer()
        transition?.invoke(cmd)
        if (deviceStrip != null) {
            cmd.copyBuffer(staging.handle(), deviceStrip.handle(), animBytes)
            cmd.memoryBarrier(
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_ACCESS_TRANSFER_WRITE_BIT, VK10.VK_ACCESS_TRANSFER_READ_BIT,
            )
        }
        copyPbrAtlasBufferFrames(cmd, staging.handle(), initialCopies)
        val token = context.enqueueOnEngineEncoder(cmd)
        context.retire(token) { staging.close() }
        return deviceStrip to token
    } catch (failure: Throwable) {
        deviceStrip?.close()
        staging.close()
        throw failure
    }
}

internal class PbrAtlas : AutoCloseable {
    private var texture: GpuTexture? = null
    var textureView: GpuTextureView? = null
        private set
    private var lookupTexture: GpuTexture? = null
    var lookupView: GpuTextureView? = null
        private set
    var atlasInfo: MaterialAtlasUniform? = null
        private set
    var emissionPyramid: GpuImage? = null
        private set
    private var emissionRegions: Map<Identifier, EmissionRegion> = emptyMap()
    private var animationBuffer: DeviceBuffer? = null
    private var animationToken: CompletionToken? = null
    private var emissionAnimBuffer: DeviceBuffer? = null
    private var emissionToken: CompletionToken? = null
    private val animations = ArrayList<AnimatedRegion>()
    private val emissionAnimations = ArrayList<AnimatedRegion>()
    private val pendingCopies = ArrayList<PbrAtlasBufferCopy>()
    private val pendingEmissionCopies = ArrayList<PbrAtlasBufferCopy>()

    fun emissionRegion(id: Identifier): EmissionRegion? = emissionRegions[id]

    fun upload(
        baseWidth: Int,
        baseHeight: Int,
        maxMip: Int,
        packing: PbrAtlasPacking,
        sprites: List<PreparedPbrSprite>,
        waitForRenderPearl: () -> Unit,
    ) {
        closeMaterials()
        val device = RenderSystem.getDevice()
        val mipLevels = maxMip + 1
        val context = checkNotNull(VulkanContext.getCurrent()) { "VulkanContext is not available" }
        val backend = checkNotNull(context.vulkanDevice) { "VulkanContext has no captured VulkanDevice" }
        var uploaded = false
        try {
            val destination = backend.createTexture(
                "lumina:textures/atlas/materials",
                GpuTexture.USAGE_COPY_DST or GpuTexture.USAGE_COPY_SRC or GpuTexture.USAGE_TEXTURE_BINDING,
                GpuFormat.RGBA8_UNORM, packing.width, packing.height, 2, mipLevels,
            )
            texture = destination
            val encoder = device.createCommandEncoder()
            packing.lookup().use { lookupPixels ->
                val lookupDestination = device.createTexture(
                    "lumina:textures/atlas/materials_lookup",
                    GpuTexture.USAGE_COPY_DST or GpuTexture.USAGE_TEXTURE_BINDING,
                    GpuFormat.RGBA8_UNORM, lookupPixels.width, lookupPixels.height, 1, 1,
                )
                lookupTexture = lookupDestination
                encoder.writeToTexture(lookupDestination, lookupPixels, 0, 0, 0, 0)
            }
            waitForRenderPearl()

            check(destination is VulkanGpuTexture)
            val dstImage = destination.vkImage()
            if (sprites.isEmpty()) {
                val cmd = context.allocateRecordingCommandBuffer()
                transitionImageMipsToGeneral(cmd, dstImage, mipLevels, layerCount = 2)
                cmd.memoryBarrier(
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK10.VK_ACCESS_SHADER_READ_BIT or
                        VK10.VK_ACCESS_TRANSFER_READ_BIT or
                        VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                )
                context.enqueueOnEngineEncoder(cmd)
            } else {
                class FrameWrite(
                    val x: Int, val y: Int, val paddedW: Int, val paddedH: Int, val padding: Int,
                    val layer: Int, val chain: RawMipChain, val frameIndex: Int, val bytes: Long, var offset: Long,
                )
                val animatedWrites = ArrayList<FrameWrite>()
                val animInitialCopies = ArrayList<PbrAtlasBufferCopy>()
                val staticWrites = ArrayList<FrameWrite>()
                var animCursor = 0L
                fun mipBytes(pw: Int, ph: Int): Long {
                    var b = 0L
                    for (level in 0..<mipLevels) b += maxOf(1, pw shr level).toLong() * maxOf(1, ph shr level).toLong() * 4L
                    return b
                }
                fun scheduleLayer(sprite: PreparedPbrSprite, chain: RawMipChain, layer: Int) {
                    val pw = chain.frameWidth + sprite.padding * 2
                    val ph = chain.frameHeight + sprite.padding * 2
                    val bytes = mipBytes(pw, ph)
                    val anim = if (!chain.constant && sprite.animation != null && chain.frameCount > 1) {
                        PbrAnimation.create(sprite.animation, chain.frameCount)
                    } else null
                    val initialIndex = anim?.currentIndex ?: 0
                    if (anim != null) {
                        val offsets = HashMap<Int, Long>()
                        for (index in anim.frames.map { it.index }.distinct()) {
                            val offset = alignUp(animCursor, PBR_BUFFER_ALIGN)
                            offsets[index] = offset
                            animatedWrites += FrameWrite(sprite.x, sprite.y, pw, ph, sprite.padding, layer, chain, index, bytes, offset)
                            animCursor = offset + bytes
                        }
                        animInitialCopies += PbrAtlasBufferCopy(offsets.getValue(initialIndex), dstImage, sprite.x, sprite.y, pw, ph, mipLevels, layer, 4)
                        animations += AnimatedRegion(sprite.x, sprite.y, pw, ph, mipLevels, layer, anim, offsets)
                    } else {
                        staticWrites += FrameWrite(sprite.x, sprite.y, pw, ph, sprite.padding, layer, chain, initialIndex, bytes, 0L)
                    }
                }
                for (sprite in sprites) {
                    scheduleLayer(sprite, sprite.normalAo, 0)
                    scheduleLayer(sprite, sprite.material, 1)
                }
                var scratch = ByteArray(0)
                var transitioned = false
                if (animCursor > 0L) {
                    val maxAnimFrame = animatedWrites.maxOf { it.bytes.toInt() }
                    scratch = ByteArray(maxAnimFrame)
                    val (strip, token) = uploadStripBuffer(
                        context, animCursor, animCursor,
                        fillStaging = { mapped ->
                            for (w in animatedWrites) {
                                val written = writePbrFrameMips(w.chain, w.frameIndex, w.padding, mipLevels, scratch)
                                mapped.position(w.offset.toInt())
                                mapped.put(scratch, 0, written)
                            }
                        },
                        transition = { cmd -> transitionImageMipsToGeneral(cmd, dstImage, mipLevels, layerCount = 2) },
                        initialCopies = animInitialCopies,
                    )
                    animationBuffer = strip
                    animationToken = token
                    transitioned = true
                }
                var i = 0
                while (i < staticWrites.size) {
                    val chunkStart = i
                    var chunkBytes = 0L
                    var maxChunkFrame = 0
                    while (i < staticWrites.size) {
                        val w = staticWrites[i]
                        val offset = alignUp(chunkBytes, PBR_BUFFER_ALIGN)
                        val end = offset + w.bytes
                        if (i > chunkStart && end > PBR_UPLOAD_BYTES_PER_SUBMIT) break
                        w.offset = offset
                        chunkBytes = end
                        val frameBytes = w.bytes.toInt()
                        if (frameBytes > maxChunkFrame) maxChunkFrame = frameBytes
                        i++
                    }
                    if (scratch.size < maxChunkFrame) scratch = ByteArray(maxChunkFrame)
                    val chunkEnd = i
                    val chunkCopies = ArrayList<PbrAtlasBufferCopy>(chunkEnd - chunkStart)
                    for (idx in chunkStart..<chunkEnd) {
                        val w = staticWrites[idx]
                        chunkCopies += PbrAtlasBufferCopy(w.offset, dstImage, w.x, w.y, w.paddedW, w.paddedH, mipLevels, w.layer, 4)
                    }
                    val chunkTransition: ((VkCommandBuffer) -> Unit)? = if (!transitioned) {
                        transitioned = true
                        { cmd -> transitionImageMipsToGeneral(cmd, dstImage, mipLevels, layerCount = 2) }
                    } else null
                    uploadStripBuffer(
                        context,
                        animBytes = 0L,
                        totalBytes = chunkBytes,
                        fillStaging = { mapped ->
                            for (idx in chunkStart..<chunkEnd) {
                                val w = staticWrites[idx]
                                val written = writePbrFrameMips(w.chain, w.frameIndex, w.padding, mipLevels, scratch)
                                mapped.position(w.offset.toInt())
                                mapped.put(scratch, 0, written)
                            }
                        },
                        transition = chunkTransition,
                        initialCopies = chunkCopies,
                    )
                }
            }
            lookupView = device.createTextureView(lookupTexture!!)
            textureView = device.createTextureView(destination)
            atlasInfo = MaterialAtlasUniform(
                gridWidth = baseWidth,
                gridHeight = baseHeight,
                gridShift = packing.mip,
                invAtlasWidth = 1f / packing.width,
                invAtlasHeight = 1f / packing.height,
                maxLod = maxMip.toFloat(),
            )
            uploaded = true
        } finally {
            if (!uploaded) closeMaterials()
        }
    }

    fun uploadEmissionPyramid(sprites: List<PreparedEmissionSprite>) {
        closeEmissionPyramid()
        if (sprites.isEmpty()) return
        val context = VulkanContext.getCurrent() ?: return
        val layout = packPowerOfTwoTiles(sprites)
        val maxDim = sprites.maxOf { maxOf(it.frameWidth, it.frameHeight) }.coerceAtLeast(1)
        val mipLevels = emissionMipLevels(maxDim, maxDim)
        val image = GpuImage.create2D(
            context.vkDevice, layout.width, layout.height, VK10.VK_FORMAT_R16_SFLOAT,
            VK10.VK_IMAGE_USAGE_SAMPLED_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
            mipLevels = mipLevels,
            sharedQueueFamilies = context.sharedComputeQueueFamilies,
        )
        val regions = HashMap<Identifier, EmissionRegion>(sprites.size)
        class EmWrite(val sprite: PreparedEmissionSprite, val frameIndex: Int, val offset: Long)
        val animWrites = ArrayList<EmWrite>()
        val staticWrites = ArrayList<EmWrite>()
        val initialCopies = ArrayList<PbrAtlasBufferCopy>(sprites.size)
        var animCursor = 0L
        var staticCursor = 0L
        for (sprite in sprites) {
            val (x, y) = layout.positions.getValue(sprite.id)
            val mips = sprite.mipLevels.coerceAtMost(mipLevels)
            val anim = if (sprite.frames.size > 1 && sprite.animation != null) {
                PbrAnimation.create(sprite.animation, sprite.frames.size)
            } else null
            regions[sprite.id] = EmissionRegion(sprite.id, x, y, sprite.frameWidth, sprite.frameHeight, mips, anim != null)
            val bytes = (0..<mips).sumOf { maxOf(1, sprite.frameWidth shr it).toLong() * maxOf(1, sprite.frameHeight shr it).toLong() * 2L }
            val initialIdx = anim?.currentIndex ?: 0
            if (anim != null) {
                val offsets = HashMap<Int, Long>()
                for (idx in anim.frames.map { it.index }.distinct()) {
                    val offset = alignUp(animCursor, PBR_BUFFER_ALIGN)
                    offsets[idx] = offset
                    animWrites += EmWrite(sprite, idx, offset)
                    animCursor = offset + bytes
                }
                initialCopies += PbrAtlasBufferCopy(offsets.getValue(initialIdx), image.image, x, y, sprite.frameWidth, sprite.frameHeight, mips, 0, 2)
                emissionAnimations += AnimatedRegion(x, y, sprite.frameWidth, sprite.frameHeight, mips, 0, anim, offsets)
            } else {
                val offset = alignUp(staticCursor, PBR_BUFFER_ALIGN)
                staticWrites += EmWrite(sprite, initialIdx, offset)
                initialCopies += PbrAtlasBufferCopy(offset, image.image, x, y, sprite.frameWidth, sprite.frameHeight, mips, 0, 2)
                staticCursor = offset + bytes
            }
        }
        val staticBase = alignUp(animCursor, PBR_BUFFER_ALIGN)
        val totalBytes = staticBase + staticCursor
        val adjustedInitial = initialCopies.map { copy ->
            val animated = emissionAnimations.any { it.x == copy.x && it.y == copy.y }
            if (animated) copy else copy.copy(bufferOffset = copy.bufferOffset + staticBase)
        }
        try {
            val (strip, token) = uploadStripBuffer(
                context, animCursor, totalBytes,
                fillStaging = { mapped ->
                    val shorts = mapped.asShortBuffer()
                    fun writeList(list: List<EmWrite>, base: Long) {
                        for (w in list) {
                            val mips = w.sprite.mipLevels.coerceAtMost(mipLevels)
                            var shortPos = ((base + w.offset) ushr 1).toInt()
                            for (level in 0..<mips) {
                                val data = w.sprite.frames[w.frameIndex][level]
                                shorts.position(shortPos)
                                shorts.put(data)
                                shortPos += data.size
                            }
                        }
                    }
                    writeList(animWrites, 0L)
                    writeList(staticWrites, staticBase)
                },
                transition = { cmd -> transitionImageMipsToGeneral(cmd, image.image, mipLevels) },
                initialCopies = adjustedInitial,
            )
            emissionPyramid = image
            emissionRegions = regions
            emissionAnimBuffer = strip
            emissionToken = token
        } catch (failure: Throwable) {
            image.close()
            emissionAnimations.clear()
            throw failure
        }
    }

    fun tick() {
        val context = VulkanContext.getCurrent() ?: return
        var cmd: VkCommandBuffer? = null
        val matDest = texture
        val matBuf = animationBuffer
        if (matDest is VulkanGpuTexture && matBuf != null && animations.isNotEmpty()) {
            pendingCopies.clear()
            for (sprite in animations) {
                if (!sprite.animation.tick()) continue
                pendingCopies += PbrAtlasBufferCopy(
                    sprite.frameOffsets.getValue(sprite.animation.currentIndex),
                    matDest.vkImage(), sprite.x, sprite.y, sprite.width, sprite.height, sprite.mipLevels, sprite.layer, 4,
                )
            }
            if (pendingCopies.isNotEmpty()) {
                val c = cmd ?: context.allocateRecordingCommandBuffer().also { cmd = it }
                copyPbrAtlasBufferFrames(c, matBuf.handle(), pendingCopies)
            }
        }
        val emDest = emissionPyramid
        val emBuf = emissionAnimBuffer
        if (emDest != null && emBuf != null && emissionAnimations.isNotEmpty()) {
            pendingEmissionCopies.clear()
            for (sprite in emissionAnimations) {
                if (!sprite.animation.tick()) continue
                pendingEmissionCopies += PbrAtlasBufferCopy(
                    sprite.frameOffsets.getValue(sprite.animation.currentIndex),
                    emDest.image, sprite.x, sprite.y, sprite.width, sprite.height, sprite.mipLevels, 0, 2,
                )
            }
            if (pendingEmissionCopies.isNotEmpty()) {
                val c = cmd ?: context.allocateRecordingCommandBuffer().also { cmd = it }
                copyPbrAtlasBufferFrames(c, emBuf.handle(), pendingEmissionCopies)
            }
        }
        cmd?.let { recorded ->
            val token = context.enqueueOnEngineEncoder(recorded)
            if (pendingCopies.isNotEmpty()) animationToken = token
            if (pendingEmissionCopies.isNotEmpty()) emissionToken = token
        }
    }

    private fun closeEmissionPyramid() {
        emissionAnimations.clear()
        emissionRegions = emptyMap()
        val context = VulkanContext.getCurrent()
        val token = emissionToken
        emissionToken = null
        emissionAnimBuffer?.let { retireOrClose(context, token, it) }
        emissionAnimBuffer = null
        emissionPyramid?.let { retireOrClose(context, token, it) }
        emissionPyramid = null
    }

    private fun closeMaterials() {
        animations.clear()
        val context = VulkanContext.getCurrent()
        val token = animationToken
        animationToken = null
        animationBuffer?.let { retireOrClose(context, token, it) }
        animationBuffer = null
        textureView?.close()
        textureView = null
        texture?.close()
        texture = null
        lookupView?.close()
        lookupView = null
        lookupTexture?.close()
        lookupTexture = null
        atlasInfo = null
    }

    private fun retireOrClose(context: VulkanContext?, token: CompletionToken?, resource: AutoCloseable) {
        if (context != null && token != null) context.retire(token) { resource.close() } else resource.close()
    }

    override fun close() {
        closeEmissionPyramid()
        closeMaterials()
    }

    private class AnimatedRegion(
        val x: Int, val y: Int, val width: Int, val height: Int,
        val mipLevels: Int, val layer: Int,
        val animation: PbrAnimation,
        val frameOffsets: Map<Int, Long>,
    )
}
