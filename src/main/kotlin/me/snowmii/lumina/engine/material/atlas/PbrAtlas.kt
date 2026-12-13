package me.snowmii.lumina.engine.material.atlas

import com.mojang.blaze3d.platform.NativeImage
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.commands.CommandEncoder
import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.api.textures.GpuTextureView
import com.mojang.renderpearl.backend.vulkan.VulkanDevice
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture
import me.snowmii.lumina.Lumina
import me.snowmii.lumina.debug.MemoryLog
import me.snowmii.lumina.mixin.accessor.FrontendGpuDeviceAccessor
import me.snowmii.lumina.mixin.accessor.SpriteContentsAccessor
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.copyMipChain
import me.snowmii.lumina.vk.commands.memoryBarrier
import net.minecraft.client.renderer.texture.SpriteLoader
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import net.minecraft.client.resources.metadata.animation.AnimationMetadataSection
import net.minecraft.resources.Identifier
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkImageCopy
import kotlin.math.roundToInt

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

internal fun paddedPbrFrame(
    source: NativeImage, width: Int, height: Int, index: Int, padding: Int,
    firstRow: Int = 0, rowCount: Int = height + padding * 2,
): NativeImage {
    val frameX = index % (source.width / width) * width
    val frameY = index / (source.width / width) * height
    return NativeImage(width + padding * 2, rowCount, true).also { output ->
        for (y in 0..<output.height) for (x in 0..<output.width) {
            output.setPixel(
                x, y,
                source.getPixel(
                    frameX + (x - padding).coerceIn(0, width - 1),
                    frameY + (firstRow + y - padding).coerceIn(0, height - 1),
                ),
            )
        }
    }
}

internal data class MaterialAtlasUniform(
    val gridWidth: Int,
    val gridHeight: Int,
    val gridShift: Int,
    val lookupWidth: Int,
    val invAtlasWidth: Float,
    val invAtlasHeight: Float,
    val maxLod: Float,
)

internal class PbrAtlas(private val id: Identifier) : AutoCloseable {
    private var texture: GpuTexture? = null
    var textureView: GpuTextureView? = null
        private set
    private var lookupTexture: GpuTexture? = null
    var lookupView: GpuTextureView? = null
        private set
    var atlasInfo: MaterialAtlasUniform? = null
        private set
    private val animations = ArrayList<AnimatedSprite>()

    fun location(): Identifier = id

    fun upload(
        preparations: SpriteLoader.Preparations,
        packing: PbrAtlasPacking?,
        build: Upload.() -> Unit,
    ) {
        close()
        val device = RenderSystem.getDevice()
        val mipLevels = preparations.mipLevel() + 1
        val width = packing?.width ?: preparations.width()
        val height = packing?.height ?: preparations.height()
        var uploaded = false
        try {
            // Only the frontend rejects arrays; the Vulkan backend already allocates all layers.
            val backend = (device as FrontendGpuDeviceAccessor).`lumina$getBackend`() as VulkanDevice
            val destination = backend.createTexture(
                id.toString(),
                GpuTexture.USAGE_COPY_DST or GpuTexture.USAGE_COPY_SRC or GpuTexture.USAGE_TEXTURE_BINDING,
                GpuFormat.RGBA8_UNORM, width, height, 2, mipLevels,
            )
            texture = destination
            val upload = Upload(device.createCommandEncoder(), width)
            val lookup = (packing?.lookup() ?: NativeImage(1, 1, true)).use { pixels ->
                val lookupDestination = device.createTexture(
                    "$id lookup", GpuTexture.USAGE_COPY_DST or GpuTexture.USAGE_TEXTURE_BINDING,
                    GpuFormat.RGBA8_UNORM, pixels.width, pixels.height, 1, 1,
                )
                lookupTexture = lookupDestination
                upload.lookup(lookupDestination, pixels)
                lookupDestination
            }
            upload.build()
            MemoryLog.mark("atlas.material.upload_recorded")
            Lumina.luminaRenderer.waitForRenderPearl()
            MemoryLog.mark("atlas.material.wait_returned")
            lookupView = device.createTextureView(lookup)
            textureView = device.createTextureView(destination)
            atlasInfo = if (packing != null) {
                MaterialAtlasUniform(
                    gridWidth = packing.baseWidth,
                    gridHeight = packing.baseHeight,
                    gridShift = packing.mip,
                    lookupWidth = packing.lookupWidth,
                    invAtlasWidth = 1f / width,
                    invAtlasHeight = 1f / height,
                    maxLod = (mipLevels - 1).coerceAtLeast(0).toFloat(),
                )
            } else {
                MaterialAtlasUniform(
                    gridWidth = width,
                    gridHeight = height,
                    gridShift = 32,
                    lookupWidth = 1,
                    invAtlasWidth = 1f / width,
                    invAtlasHeight = 1f / height,
                    maxLod = (mipLevels - 1).coerceAtLeast(0).toFloat(),
                )
            }
            uploaded = true
        } finally {
            if (!uploaded) close()
        }
    }

    inner class Upload(
        private val encoder: CommandEncoder,
        private val atlasWidth: Int,
    ) {
        private var stagedBytes = 0L

        fun lookup(destination: GpuTexture, pixels: NativeImage) {
            val bytes = pixels.width * pixels.height * 4L
            stage(bytes)
            encoder.writeToTexture(destination, pixels, 0, 0, 0, 0)
        }

        private fun stage(bytes: Long) {
            // RenderPearl aligns staging offsets to 16 bytes and allows two submits in flight.
            val aligned = (bytes + 15L) and 15L.inv()
            if (stagedBytes + aligned > PBR_UPLOAD_BYTES_PER_SUBMIT) {
                encoder.submit()
                stagedBytes = 0L
            }
            stagedBytes += aligned
        }

        fun sprite(sprite: TextureAtlasSprite, metadata: AnimationMetadataSection?, layer: Int) {
            val destination = checkNotNull(texture)
            val contents = sprite.contents()
            val levels = (contents as SpriteContentsAccessor).`lumina$getMipLevels`()
            val padding = (sprite.u0 * atlasWidth - sprite.x).roundToInt()
            if (!sprite.isAnimated || metadata == null) {
                uploadFrame(sprite, 0, padding, null, layer)
                return
            }
            val animation = PbrAnimation.create(
                metadata,
                levels[0].width / contents.width() * (levels[0].height / contents.height()),
            )
            if (animation == null) {
                uploadFrame(sprite, 0, padding, null, layer)
                return
            }
            uploadFrame(sprite, animation.currentIndex, padding, null, layer)
            val frames = HashMap<Int, GpuTexture>()
            animations += AnimatedSprite(sprite.x, sprite.y, layer, animation, frames)
            for (index in animation.frames.map { it.index }.distinct()) {
                val frameTexture = RenderSystem.getDevice().createTexture(
                    "${contents.name()} PBR frame $index", GpuTexture.USAGE_COPY_DST or GpuTexture.USAGE_COPY_SRC,
                    GpuFormat.RGBA8_UNORM, contents.width() + padding * 2, contents.height() + padding * 2,
                    1, destination.mipLevels,
                )
                frames[index] = frameTexture
                uploadFrame(sprite, index, padding, frameTexture, 0)
            }
        }

        private fun uploadFrame(
            sprite: TextureAtlasSprite,
            index: Int,
            padding: Int,
            frameTexture: GpuTexture?,
            layer: Int,
        ) {
            val contents = sprite.contents()
            val levels = (contents as SpriteContentsAccessor).`lumina$getMipLevels`()
            val destination = checkNotNull(texture)
            for (level in levels.indices) {
                val width = contents.width() shr level
                val height = contents.height() shr level
                val mipPadding = padding shr level
                val rowBytes = (width + mipPadding * 2) * 4L
                val maxRows = (PBR_UPLOAD_BYTES_PER_SUBMIT / rowBytes).toInt()
                check(maxRows > 0) { "PBR atlas row exceeds upload budget" }
                val paddedHeight = height + mipPadding * 2
                for (firstRow in 0 until paddedHeight step maxRows) {
                    val rows = minOf(maxRows, paddedHeight - firstRow)
                    stage(rowBytes * rows)
                    paddedPbrFrame(levels[level], width, height, index, mipPadding, firstRow, rows).use { pixels ->
                        encoder.writeToTexture(
                            frameTexture ?: destination, pixels, level, layer,
                            if (frameTexture == null) sprite.x shr level else 0,
                            (if (frameTexture == null) sprite.y shr level else 0) + firstRow,
                        )
                    }
                }
            }
        }
    }

    override fun close() {
        animations.forEach { sprite -> sprite.frames.values.forEach { it.close() } }
        animations.clear()
        textureView?.close()
        textureView = null
        texture?.close() // RenderPearl defers Vulkan destruction until the submitted work completes.
        texture = null
        lookupView?.close()
        lookupView = null
        lookupTexture?.close()
        lookupTexture = null
        atlasInfo = null
    }

    private class AnimatedSprite(
        val x: Int, val y: Int, val layer: Int, val animation: PbrAnimation, val frames: Map<Int, GpuTexture>,
    )

    fun tick() {
        val destination = texture ?: return
        val copies = ArrayList<PbrAtlasCopy>()
        for (sprite in animations) {
            if (!sprite.animation.tick()) continue
            val source = sprite.frames.getValue(sprite.animation.currentIndex)
            check(source is VulkanGpuTexture && destination is VulkanGpuTexture)
            copies += PbrAtlasCopy(
                source.vkImage(), destination.vkImage(), sprite.x, sprite.y,
                source.getWidth(0), source.getHeight(0), source.mipLevels, sprite.layer,
            )
        }
        if (copies.isEmpty()) return
        val context = checkNotNull(VulkanContext.getCurrent()) {
            "Vulkan PBR animation requires the engine context"
        }
        val commandBuffer = context.allocateRecordingCommandBuffer()
        copyPbrAtlasFrames(commandBuffer, copies)
        context.enqueueOnEngineEncoder(commandBuffer)
    }
}

internal const val PBR_UPLOAD_BYTES_PER_SUBMIT = 32L * 1024L * 1024L

internal data class PbrAtlasCopy(
    val source: Long, val destination: Long, val x: Int, val y: Int,
    val width: Int, val height: Int, val mipLevels: Int,
    val layer: Int = 0,
)

/** RenderPearl keeps textures in GENERAL. Keep that layout and batch the two dependencies across all atlases. */
internal fun copyPbrAtlasFrames(commandBuffer: VkCommandBuffer, copies: List<PbrAtlasCopy>) {
    if (copies.isEmpty()) return
    MemoryStack.stackPush().use { stack ->
        commandBuffer.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_ACCESS_MEMORY_WRITE_BIT, VK10.VK_ACCESS_TRANSFER_READ_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
        )
        val regions = VkImageCopy.calloc(copies.maxOf { it.mipLevels }, stack)
        for (copy in copies) {
            commandBuffer.copyMipChain(
                copy.source, copy.destination, copy.x, copy.y, copy.width, copy.height,
                copy.mipLevels, copy.layer, regions,
            )
        }
        commandBuffer.memoryBarrier(
            VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
            VK10.VK_ACCESS_SHADER_READ_BIT or
                VK10.VK_ACCESS_TRANSFER_READ_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
        )
    }
}
