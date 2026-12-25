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
internal const val PBR_UPLOAD_BYTES_PER_SUBMIT = 32L * 1024L * 1024L
private const val PBR_BUFFER_ALIGN = 16L
private const val MAX_REGIONS_PER_BATCH = 256
private const val POST_TRANSFER_ACCESS =
    VK10.VK_ACCESS_SHADER_READ_BIT or VK10.VK_ACCESS_TRANSFER_READ_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT

internal data class PbrAnimationFrame(val index: Int, val time: Int)
internal class PbrAnimation private constructor(val frames: List<PbrAnimationFrame>) {
    private var frame = 0
    private var subFrame = 0
    val currentIndex: Int get() = frames[frame].index
    fun tick(): Boolean {
        if (++subFrame < frames[frame].time) return false
        val prev = currentIndex; subFrame = 0; frame = (frame + 1) % frames.size
        return currentIndex != prev
    }

    companion object {
        fun create(metadata: AnimationMetadataSection, frameCount: Int): PbrAnimation? {
            val raw =
                metadata.frames().orElse(null)?.map { PbrAnimationFrame(it.index(), it.timeOr(metadata.defaultFrameTime())) }
                    ?: List(frameCount) { PbrAnimationFrame(it, metadata.defaultFrameTime()) }
            return raw.filter { it.index in 0..<frameCount && it.time > 0 }.takeIf { it.size > 1 }?.let(::PbrAnimation)
        }
    }
}

internal data class PbrSpriteFootprint(
    val id: Identifier,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val padding: Int,
) : Stitcher.Entry {
    override fun name() = id
    override fun width() = width
    override fun height() = height
}

/** Where each sprite's material sits, and a table of cells that leads from a block atlas texel to it. */
internal class PbrAtlasPacking private constructor(
    val width: Int, val height: Int, val positions: Map<Identifier, Position>,
    private val baseWidth: Int, private val baseHeight: Int, val cellShift: Int, private val sprites: List<PbrSpriteFootprint>,
) {
    data class Position(val x: Int, val y: Int, val padding: Int)

    fun lookup(): NativeImage = NativeImage(baseWidth shr cellShift, baseHeight shr cellShift, true).also { img ->
        try {
            for (sp in sprites) {
                val dst = positions.getValue(sp.id)
                val dx = dst.x - sp.x + LOOKUP_OFFSET_BIAS
                val dy = dst.y - sp.y + LOOKUP_OFFSET_BIAS
                val px = ((dy and 255) shl 24) or ((dx ushr 8) shl 16) or ((dx and 255) shl 8) or (dy ushr 8)
                val left = sp.x + sp.padding
                val top = sp.y + sp.padding
                for (y in (top shr cellShift)..(top + sp.height - 1 shr cellShift)) {
                    for (x in (left shr cellShift)..(left + sp.width - 1 shr cellShift)) img.setPixel(x, y, px)
                }
            }
        } catch (t: Throwable) {
            img.close(); throw t
        }
    }

    companion object {
        fun create(baseWidth: Int, baseHeight: Int, mip: Int, sprites: List<PbrSpriteFootprint>): PbrAtlasPacking {
            require(Integer.bitCount(baseWidth) == 1 && Integer.bitCount(baseHeight) == 1) { "${baseWidth}x$baseHeight atlas" }
            if (sprites.isEmpty()) {
                return PbrAtlasPacking(1 shl mip, 1 shl mip, emptyMap(), baseWidth, baseHeight, Mth.log2(minOf(baseWidth, baseHeight)), sprites)
            }
            val padding = sprites[0].padding
            val limit = maxOf(baseWidth, baseHeight)
            val stitcher = Stitcher<PbrSpriteFootprint>(limit, limit, mip, Mth.log2(padding shr mip) + 1)
            sprites.forEach(stitcher::registerSprite)
            stitcher.stitch()
            val positions = HashMap<Identifier, Position>(sprites.size)
            stitcher.gatherSprites { sp, x, y, b -> positions[sp.id] = Position(x, y, b) }
            return PbrAtlasPacking(
                Mth.smallestEncompassingPowerOfTwo(maxOf(stitcher.width, 1 shl mip)),
                Mth.smallestEncompassingPowerOfTwo(maxOf(stitcher.height, 1 shl mip)),
                positions, baseWidth, baseHeight, cellShift(baseWidth, baseHeight, padding), sprites,
            )
        }

        /** Sprites sit two borders apart, so a cell that wide never reaches the texels of two of them. */
        private fun cellShift(baseWidth: Int, baseHeight: Int, padding: Int): Int {
            var shift = Mth.log2(minOf(2 * padding, baseWidth, baseHeight))
            while (4L * (baseWidth shr shift) * (baseHeight shr shift) > PBR_UPLOAD_BYTES_PER_SUBMIT) shift++
            return shift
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
    val cols = srcWidth / frameWidth
    val fx = (index % cols) * frameWidth
    val fy = (index / cols) * frameHeight
    val pw = frameWidth + padding * 2
    val ph = frameHeight + padding * 2
    var c = dstOffset
    for (y in 0..<ph) {
        val row = (fy + (y - padding).coerceIn(0, frameHeight - 1)) * srcWidth
        for (x in 0..<pw) {
            val px = source[row + fx + (x - padding).coerceIn(0, frameWidth - 1)]
            out[c++] = (px ushr 16).toByte(); out[c++] = (px ushr 8).toByte(); out[c++] = px.toByte(); out[c++] =
                (px ushr 24).toByte()
        }
    }
}

internal fun copyPbrAtlasBufferFrames(cmd: VkCommandBuffer, srcBuffer: Long, copies: List<PbrAtlasBufferCopy>) {
    val batchCap = minOf(MAX_REGIONS_PER_BATCH, copies.sumOf { it.mipLevels })
    if (batchCap == 0) return
    MemoryStack.stackPush().use { stack ->
        cmd.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_MEMORY_WRITE_BIT,
            VK10.VK_ACCESS_TRANSFER_READ_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
        )
        val regions = VkBufferImageCopy.calloc(batchCap, stack)
        fun emitGroup(dst: Long, group: List<PbrAtlasBufferCopy>) {
            var count = 0
            fun flush() {
                if (count > 0) {
                    regions.limit(count); VK10.vkCmdCopyBufferToImage(
                        cmd,
                        srcBuffer,
                        dst,
                        VK10.VK_IMAGE_LAYOUT_GENERAL,
                        regions,
                    ); regions.limit(batchCap); count = 0
                }
            }
            for (copy in group) {
                var off = copy.bufferOffset
                for (level in 0..<copy.mipLevels) {
                    if (count == batchCap) flush()
                    val mw = maxOf(1, copy.width shr level)
                    val mh = maxOf(1, copy.height shr level)
                    regions[count++].bufferOffset(off).bufferRowLength(0).bufferImageHeight(0)
                        .also {
                            it.imageSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(level)
                                .baseArrayLayer(copy.layer).layerCount(1)
                        }
                        .also { it.imageOffset().set(copy.x shr level, copy.y shr level, 0); it.imageExtent().set(mw, mh, 1) }
                    off += mw.toLong() * mh.toLong() * copy.bytesPerPixel.toLong()
                }
            }
            flush()
        }
        val firstDst = copies[0].destination
        var singleDst = true
        for (i in 1..<copies.size) if (copies[i].destination != firstDst) {
            singleDst = false; break
        }
        if (singleDst) emitGroup(firstDst, copies)
        else for ((dst, group) in copies.groupBy { it.destination }) emitGroup(dst, group)
        cmd.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
            POST_TRANSFER_ACCESS,
        )
    }
}

internal class PbrAtlas : AutoCloseable {
    private var texture: GpuTexture? = null
    var textureView: GpuTextureView? = null; private set
    private var lookupTexture: GpuTexture? = null
    var lookupView: GpuTextureView? = null; private set
    var atlasInfo: MaterialAtlasUniform? = null; private set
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
    ) {
        close()
        val device = RenderSystem.getDevice()
        val mipLevels = maxMip + 1
        val context = checkNotNull(VulkanContext.getCurrent()) { "VulkanContext is not available" }
        val backend = checkNotNull(context.vulkanDevice) { "VulkanContext has no captured VulkanDevice" }
        var ok = false
        try {
            val dst = backend.createTexture(
                "lumina:textures/atlas/materials",
                GpuTexture.USAGE_COPY_DST or GpuTexture.USAGE_COPY_SRC or GpuTexture.USAGE_TEXTURE_BINDING,
                GpuFormat.RGBA8_UNORM, packing.width, packing.height, 2, mipLevels,
            ).also { texture = it }
            packing.lookup().use { img ->
                lookupTexture = device.createTexture(
                    "lumina:textures/atlas/materials_lookup",
                    GpuTexture.USAGE_COPY_DST or GpuTexture.USAGE_TEXTURE_BINDING,
                    GpuFormat.RGBA8_UNORM,
                    img.width,
                    img.height,
                    1,
                    1,
                )
                    .also { device.createCommandEncoder().writeToTexture(it, img, 0, 0, 0, 0) }
            }
            val dstImage = (dst as VulkanGpuTexture).vkImage()
            if (sprites.isEmpty()) {
                val cmd = context.allocateRecordingCommandBuffer()
                cmd.transitionToGeneral(
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                    dstImage,
                    levelCount = mipLevels,
                    layerCount = 2,
                )
                cmd.memoryBarrier(
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                    POST_TRANSFER_ACCESS,
                )
                context.enqueueOnEngineEncoder(cmd)
            } else uploadSprites(context, dstImage, mipLevels, sprites)
            lookupView = device.createTextureView(lookupTexture!!)
            textureView = device.createTextureView(dst)
            atlasInfo = MaterialAtlasUniform(
                baseWidth,
                baseHeight,
                packing.cellShift,
                1f / packing.width,
                1f / packing.height,
                maxMip.toFloat(),
            )
            ok = true
        } finally {
            if (!ok) close()
        }
    }

    private fun uploadSprites(context: VulkanContext, dstImage: Long, mipLevels: Int, sprites: List<PreparedPbrSprite>) {
        class Write(
            val x: Int,
            val y: Int,
            val pw: Int,
            val ph: Int,
            val pad: Int,
            val layer: Int,
            val chain: RawMipChain,
            val frameIdx: Int,
            val bytes: Long,
            var off: Long = 0L,
            val init: Boolean = true,
        )

        val animated = ArrayList<Write>()
        val static = ArrayList<Write>()
        var animCursor = 0L
        for (sp in sprites) for ((layer, ch) in arrayOf(0 to sp.normalAo, 1 to sp.material)) {
            val pw = ch.frameWidth + sp.padding * 2
            val ph = ch.frameHeight + sp.padding * 2
            val bytes = (0..<mipLevels).sumOf { maxOf(1, pw shr it).toLong() * maxOf(1, ph shr it).toLong() * 4L }
            val anim = if (!ch.constant && sp.animation != null && ch.frameCount > 1) PbrAnimation.create(
                sp.animation,
                ch.frameCount,
            ) else null
            if (anim != null) {
                val offsets = HashMap<Int, Long>()
                for (idx in anim.frames.map { it.index }.distinct()) {
                    val off = VulkanMemory.alignUp(animCursor, PBR_BUFFER_ALIGN); offsets[idx] = off
                    animated += Write(
                        sp.x,
                        sp.y,
                        pw,
                        ph,
                        sp.padding,
                        layer,
                        ch,
                        idx,
                        bytes,
                        off,
                        idx == anim.currentIndex,
                    ); animCursor = off + bytes
                }
                animations += AnimatedRegion(sp.x, sp.y, pw, ph, mipLevels, layer, anim, offsets)
            } else static += Write(sp.x, sp.y, pw, ph, sp.padding, layer, ch, 0, bytes)
        }
        var scratch = ByteArray(0)
        var transitioned = false
        fun uploadChunks(writes: List<Write>, strip: DeviceBuffer?) {
            var i = 0
            while (i < writes.size) {
                val start = i
                var chunkBytes = 0L
                val base = if (strip != null) writes[i].off else 0L
                var maxFrame = 0
                while (i < writes.size) {
                    val w = writes[i]
                    val off = if (strip != null) w.off - base else VulkanMemory.alignUp(chunkBytes, PBR_BUFFER_ALIGN)
                    if (i > start && off + w.bytes > PBR_UPLOAD_BYTES_PER_SUBMIT) break
                    if (strip == null) w.off = off; chunkBytes = off + w.bytes; maxFrame = maxOf(maxFrame, w.bytes.toInt()); i++
                }
                if (scratch.size < maxFrame) scratch = ByteArray(maxFrame)
                val staging = DeviceBuffer.createStaging(context.vkDevice, chunkBytes)
                try {
                    val mapped = staging.mapped().order(ByteOrder.LITTLE_ENDIAN)
                    val copies = ArrayList<PbrAtlasBufferCopy>(i - start)
                    for (k in start..<i) {
                        val w = writes[k]
                        val off = if (strip != null) w.off - base else w.off
                        var c = 0
                        for (lv in 0..<mipLevels) {
                            val fw = maxOf(1, w.chain.frameWidth shr lv)
                            val fh = maxOf(1, w.chain.frameHeight shr lv)
                            val mp = w.pad shr lv
                            writePaddedPbrFrame(w.chain.levels[lv], w.chain.levelWidths[lv], fw, fh, w.frameIdx, mp, scratch, c)
                            c += (fw + mp * 2) * (fh + mp * 2) * 4
                        }
                        mapped.position(off.toInt()).put(scratch, 0, c)
                        if (w.init) copies += PbrAtlasBufferCopy(off, dstImage, w.x, w.y, w.pw, w.ph, mipLevels, w.layer, 4)
                    }
                    val cmd = context.allocateRecordingCommandBuffer()
                    if (!transitioned) {
                        transitioned = true; cmd.transitionToGeneral(
                            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                            VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                            dstImage,
                            levelCount = mipLevels,
                            layerCount = 2,
                        )
                    }
                    if (strip != null) cmd.copyBuffer(staging.handle(), strip.handle(), chunkBytes, 0L, base)
                    if (copies.isNotEmpty()) copyPbrAtlasBufferFrames(cmd, staging.handle(), copies)
                    else if (strip != null) cmd.memoryBarrier(
                        VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                        VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                        VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                        POST_TRANSFER_ACCESS,
                    )
                    val token = context.enqueueOnEngineEncoder(cmd).also { context.retire(it) { staging.close() } }
                    if (strip != null) animationToken = token
                } catch (t: Throwable) {
                    staging.close(); throw t
                }
            }
        }
        if (animCursor > 0L) {
            animationBuffer = DeviceBuffer.createDeviceLocal(
                context.vkDevice,
                animCursor,
                VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                false,
            )
            uploadChunks(animated, animationBuffer)
        }
        uploadChunks(static, null)
    }

    fun tick() {
        val context = VulkanContext.getCurrent() ?: return
        val dst = texture as? VulkanGpuTexture ?: return
        val buf = animationBuffer ?: return
        pendingCopies.clear()
        for (r in animations) if (r.animation.tick()) pendingCopies += PbrAtlasBufferCopy(
            r.frameOffsets.getValue(r.animation.currentIndex),
            dst.vkImage(),
            r.x,
            r.y,
            r.width,
            r.height,
            r.mipLevels,
            r.layer,
            4,
        )
        if (pendingCopies.isEmpty()) return
        val cmd = context.allocateRecordingCommandBuffer()
        copyPbrAtlasBufferFrames(cmd, buf.handle(), pendingCopies)
        animationToken = context.enqueueOnEngineEncoder(cmd)
        pendingCopies.clear()
    }

    override fun close() {
        animations.clear(); pendingCopies.clear()
        val context = VulkanContext.getCurrent()
        val token = animationToken; animationToken = null
        animationBuffer?.let { if (context != null && token != null) context.retire(token) { it.close() } else it.close() }
        animationBuffer = null; textureView?.close(); textureView = null; texture?.close(); texture = null
        lookupView?.close(); lookupView = null; lookupTexture?.close(); lookupTexture = null; atlasInfo = null
    }

    private class AnimatedRegion(
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val mipLevels: Int,
        val layer: Int,
        val animation: PbrAnimation,
        val frameOffsets: Map<Int, Long>,
    )
}
