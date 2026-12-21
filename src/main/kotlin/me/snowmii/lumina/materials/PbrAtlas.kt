package me.snowmii.lumina.materials

import com.mojang.blaze3d.platform.NativeImage
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.api.textures.GpuTextureView
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.commands.transitionToGeneral
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.VulkanMemory
import net.minecraft.client.renderer.texture.Stitcher
import net.minecraft.client.renderer.texture.StitcherException
import net.minecraft.client.resources.metadata.animation.AnimationMetadataSection
import net.minecraft.resources.Identifier
import net.minecraft.util.Mth
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferImageCopy
import org.lwjgl.vulkan.VkCommandBuffer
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
        ): PbrAtlasPacking? {
            if (mip !in 0..LOOKUP_MAX_LOG2_DIM || baseWidth !in 1..LOOKUP_MAX_DIM || baseHeight !in 1..LOOKUP_MAX_DIM ||
                Integer.bitCount(baseWidth) != 1 || Integer.bitCount(baseHeight) != 1) return null
            val alignment = 1 shl mip
            if (alignment > minOf(baseWidth, baseHeight)) return null
            if (4L * (baseWidth shr mip) * (baseHeight shr mip) > PBR_UPLOAD_BYTES_PER_SUBMIT) return null
            if (sprites.isEmpty()) {
                return PbrAtlasPacking(alignment, alignment, emptyMap(), baseWidth, baseHeight, mip, emptyList())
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

internal class PbrAtlas : AutoCloseable {
    private var texture: GpuTexture? = null
    var textureView: GpuTextureView? = null
        private set
    private var lookupTexture: GpuTexture? = null
    var lookupView: GpuTextureView? = null
        private set
    var atlasInfo: MaterialAtlasUniform? = null
        private set
    private var animationBuffer: DeviceBuffer? = null
    private var animationToken: CompletionToken? = null
    private val animations = ArrayList<AnimatedRegion>()
    private val pendingCopies = ArrayList<PbrAtlasBufferCopy>()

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
                cmd.transitionToGeneral(
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                    dstImage, levelCount = mipLevels, layerCount = 2,
                )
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
                    val layer: Int, val chain: RawMipChain, val frameIndex: Int, val bytes: Long,
                    var offset: Long = 0L, val isInitial: Boolean = true,
                )
                val animatedWrites = ArrayList<FrameWrite>()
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
                            val offset = VulkanMemory.alignUp(animCursor, PBR_BUFFER_ALIGN)
                            offsets[index] = offset
                            animatedWrites += FrameWrite(
                                sprite.x, sprite.y, pw, ph, sprite.padding, layer, chain, index, bytes,
                                offset = offset, isInitial = index == initialIndex,
                            )
                            animCursor = offset + bytes
                        }
                        animations += AnimatedRegion(sprite.x, sprite.y, pw, ph, mipLevels, layer, anim, offsets)
                    } else {
                        staticWrites += FrameWrite(sprite.x, sprite.y, pw, ph, sprite.padding, layer, chain, initialIndex, bytes)
                    }
                }
                for (sprite in sprites) {
                    scheduleLayer(sprite, sprite.normalAo, 0)
                    scheduleLayer(sprite, sprite.material, 1)
                }
                var scratch = ByteArray(0)
                var transitioned = false
                fun uploadChunk(
                    writes: List<FrameWrite>,
                    chunkStart: Int,
                    chunkEnd: Int,
                    chunkBytes: Long,
                    offsetOf: (FrameWrite) -> Long,
                    stripTarget: DeviceBuffer?,
                    stripDstOffset: Long,
                ): CompletionToken {
                    val staging = DeviceBuffer.createStaging(context.vkDevice, chunkBytes)
                    try {
                        val mapped = staging.mapped().order(ByteOrder.LITTLE_ENDIAN)
                        val chunkCopies = ArrayList<PbrAtlasBufferCopy>(chunkEnd - chunkStart)
                        for (idx in chunkStart..<chunkEnd) {
                            val w = writes[idx]
                            val stagingOffset = offsetOf(w)
                            val written = writePbrFrameMips(w.chain, w.frameIndex, w.padding, mipLevels, scratch)
                            mapped.position(stagingOffset.toInt())
                            mapped.put(scratch, 0, written)
                            if (w.isInitial) {
                                chunkCopies += PbrAtlasBufferCopy(
                                    stagingOffset, dstImage, w.x, w.y, w.paddedW, w.paddedH, mipLevels, w.layer, 4,
                                )
                            }
                        }
                        val cmd = context.allocateRecordingCommandBuffer()
                        if (!transitioned) {
                            transitioned = true
                            cmd.transitionToGeneral(
                                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                                dstImage, levelCount = mipLevels, layerCount = 2,
                            )
                        }
                        if (stripTarget != null) {
                            cmd.copyBuffer(
                                staging.handle(), stripTarget.handle(), chunkBytes,
                                sourceOffset = 0L, destinationOffset = stripDstOffset,
                            )
                        }
                        if (chunkCopies.isNotEmpty()) {
                            copyPbrAtlasBufferFrames(cmd, staging.handle(), chunkCopies)
                        } else if (stripTarget != null) {
                            cmd.memoryBarrier(
                                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                                VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                                VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                                VK10.VK_ACCESS_SHADER_READ_BIT or
                                    VK10.VK_ACCESS_TRANSFER_READ_BIT or
                                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                            )
                        }
                        val token = context.enqueueOnEngineEncoder(cmd)
                        context.retire(token) { staging.close() }
                        return token
                    } catch (failure: Throwable) {
                        staging.close()
                        throw failure
                    }
                }
                if (animCursor > 0L) {
                    val deviceStrip = DeviceBuffer.createDeviceLocal(
                        context.vkDevice, animCursor,
                        VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                        deviceAddress = false,
                    )
                    animationBuffer = deviceStrip
                    var i = 0
                    while (i < animatedWrites.size) {
                        val chunkStart = i
                        val chunkBase = animatedWrites[i].offset
                        var maxChunkFrame = 0
                        while (i < animatedWrites.size) {
                            val w = animatedWrites[i]
                            val end = w.offset + w.bytes - chunkBase
                            if (i > chunkStart && end > PBR_UPLOAD_BYTES_PER_SUBMIT) break
                            val frameBytes = w.bytes.toInt()
                            if (frameBytes > maxChunkFrame) maxChunkFrame = frameBytes
                            i++
                        }
                        if (scratch.size < maxChunkFrame) scratch = ByteArray(maxChunkFrame)
                        val last = animatedWrites[i - 1]
                        val chunkBytes = (last.offset + last.bytes) - chunkBase
                        animationToken = uploadChunk(
                            animatedWrites, chunkStart, i, chunkBytes,
                            offsetOf = { it.offset - chunkBase },
                            stripTarget = deviceStrip,
                            stripDstOffset = chunkBase,
                        )
                    }
                }
                var i = 0
                while (i < staticWrites.size) {
                    val chunkStart = i
                    var chunkBytes = 0L
                    var maxChunkFrame = 0
                    while (i < staticWrites.size) {
                        val w = staticWrites[i]
                        val offset = VulkanMemory.alignUp(chunkBytes, PBR_BUFFER_ALIGN)
                        val end = offset + w.bytes
                        if (i > chunkStart && end > PBR_UPLOAD_BYTES_PER_SUBMIT) break
                        w.offset = offset
                        chunkBytes = end
                        val frameBytes = w.bytes.toInt()
                        if (frameBytes > maxChunkFrame) maxChunkFrame = frameBytes
                        i++
                    }
                    if (scratch.size < maxChunkFrame) scratch = ByteArray(maxChunkFrame)
                    uploadChunk(
                        staticWrites, chunkStart, i, chunkBytes,
                        offsetOf = { it.offset },
                        stripTarget = null,
                        stripDstOffset = 0L,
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

    fun tick() {
        val context = VulkanContext.getCurrent() ?: return
        val matDest = texture as? VulkanGpuTexture ?: return
        val matBuf = animationBuffer ?: return
        if (animations.isEmpty()) return
        pendingCopies.clear()
        for (sprite in animations) {
            if (!sprite.animation.tick()) continue
            pendingCopies += PbrAtlasBufferCopy(
                sprite.frameOffsets.getValue(sprite.animation.currentIndex),
                matDest.vkImage(), sprite.x, sprite.y, sprite.width, sprite.height, sprite.mipLevels, sprite.layer, 4,
            )
        }
        if (pendingCopies.isEmpty()) return
        val cmd = context.allocateRecordingCommandBuffer()
        copyPbrAtlasBufferFrames(cmd, matBuf.handle(), pendingCopies)
        animationToken = context.enqueueOnEngineEncoder(cmd)
        pendingCopies.clear()
    }

    private fun closeMaterials() {
        animations.clear()
        pendingCopies.clear()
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
        closeMaterials()
    }

    private class AnimatedRegion(
        val x: Int, val y: Int, val width: Int, val height: Int,
        val mipLevels: Int, val layer: Int,
        val animation: PbrAnimation,
        val frameOffsets: Map<Int, Long>,
    )
}
