package me.snowmii.lumina.material

import com.mojang.blaze3d.platform.NativeImage
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.Lumina
import me.snowmii.lumina.mixin.SpriteContentsAccessor
import me.snowmii.lumina.mixin.TextureAtlasSpriteInvoker
import net.minecraft.client.renderer.texture.SpriteContents
import net.minecraft.client.renderer.texture.SpriteLoader
import net.minecraft.client.renderer.texture.TextureAtlas
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import net.minecraft.client.renderer.texture.atlas.SpriteResourceLoader
import net.minecraft.client.renderer.texture.atlas.SpriteSource
import net.minecraft.client.resources.metadata.animation.FrameSize
import net.minecraft.resources.Identifier
import net.minecraft.server.packs.resources.ResourceManager
import org.slf4j.LoggerFactory
import java.util.concurrent.CompletableFuture
import kotlin.math.pow
import kotlin.math.roundToInt

/** Owns engine-format atlases. LabPBR channel layouts stop at reload-time translation here. */
object PbrMaterialAtlases {
    private val logger = LoggerFactory.getLogger("lumina-pbr")
    private val normalAo = TextureAtlas(Lumina.id("textures/atlas/material_normal_ao.png"))
    private val specularRoughness = TextureAtlas(Lumina.id("textures/atlas/material_specular_roughness.png"))
    private val properties = TextureAtlas(Lumina.id("textures/atlas/material_properties.png"))

    val normalAoView: GpuTextureView? get() = normalAo.textureView
    val specularRoughnessView: GpuTextureView? get() = specularRoughness.textureView
    val propertiesView: GpuTextureView? get() = properties.textureView

    @JvmStatic
    fun reload(resources: ResourceManager, blocks: SpriteLoader.Preparations) {
        val normalRegions = HashMap<Identifier, TextureAtlasSprite>(blocks.regions().size)
        val specularRegions = HashMap<Identifier, TextureAtlasSprite>(blocks.regions().size)
        val propertyRegions = HashMap<Identifier, TextureAtlasSprite>(blocks.regions().size)
        val loader = SpriteResourceLoader.create(emptySet())

        for ((id, baseSprite) in blocks.regions()) {
            val translated = runCatching { translateSprite(resources, loader, id, baseSprite) }
                .onFailure { logger.warn("Unable to translate PBR sprite {}; using unmaterialled defaults", id, it) }
                .getOrElse { defaultSprite(id, baseSprite.contents().width(), baseSprite.contents().height()) }
            val padding = (baseSprite.u0 * blocks.width() - baseSprite.x).roundToInt()
            normalRegions[id] = sprite(normalAo.location(), translated.normalAo, blocks, baseSprite, padding)
            specularRegions[id] = sprite(specularRoughness.location(), translated.specularRoughness, blocks, baseSprite, padding)
            propertyRegions[id] = sprite(properties.location(), translated.properties, blocks, baseSprite, padding)
        }

        upload(normalAo, blocks, normalRegions)
        upload(specularRoughness, blocks, specularRegions)
        upload(properties, blocks, propertyRegions)
        logger.info("Translated {} block sprites from LabPBR 1.3 into Lumina material atlases", blocks.regions().size)
    }

    @JvmStatic
    fun tick() {
        normalAo.cycleAnimationFrames()
        specularRoughness.cycleAnimationFrames()
        properties.cycleAnimationFrames()
    }

    @JvmStatic
    fun close() {
        normalAo.close()
        specularRoughness.close()
        properties.close()
    }

    private fun translateSprite(
        resources: ResourceManager,
        loader: SpriteResourceLoader,
        id: Identifier,
        baseSprite: TextureAtlasSprite,
    ): TranslatedSprite {
        val outputs = Array(3) { loadBaseContents(resources, loader, id, baseSprite) }
        val images = outputs.map { (it as SpriteContentsAccessor).`lumina$getOriginalImage`() }
        val width = images[0].width
        val height = images[0].height
        val basePixels = IntArray(width * height) { index -> images[0].getPixel(index % width, index / width) }
        val frameWidth = baseSprite.contents().width()
        val frameHeight = baseSprite.contents().height()
        val normalSource = loadCompanion(resources, id, "_n", width, height, frameWidth, frameHeight)
        val specularSource = loadCompanion(resources, id, "_s", width, height, frameWidth, frameHeight)

        try {
            for (index in basePixels.indices) {
                val x = index % width
                val y = index / width
                val sample = LabPbr13Adapter.translate(
                    LabPbr13Sample(
                        baseColor = linearRgb(basePixels[index]),
                        normalTexel = normalSource?.rgba8(x, y),
                        specularTexel = specularSource?.rgba8(x, y),
                    )
                )
                images[0].setPixel(x, y, normalAoPixel(sample))
                images[1].setPixel(x, y, specularRoughnessPixel(sample))
                images[2].setPixel(x, y, propertiesPixel(sample))
            }
        } finally {
            normalSource?.close()
            specularSource?.close()
        }
        return TranslatedSprite(outputs[0], outputs[1], outputs[2])
    }

    private fun loadBaseContents(
        resources: ResourceManager,
        loader: SpriteResourceLoader,
        id: Identifier,
        baseSprite: TextureAtlasSprite,
    ): SpriteContents {
        val resource = resources.getResource(SpriteSource.TEXTURE_ID_CONVERTER.idToFile(id)).orElse(null)
        if (resource != null) {
            loader.loadSprite(id, resource)?.let { return it }
        }
        return SpriteContents(
            id,
            FrameSize(baseSprite.contents().width(), baseSprite.contents().height()),
            NativeImage(baseSprite.contents().width(), baseSprite.contents().height(), true),
        )
    }

    private fun loadCompanion(
        resources: ResourceManager,
        id: Identifier,
        suffix: String,
        width: Int,
        height: Int,
        frameWidth: Int,
        frameHeight: Int,
    ): NativeImage? {
        val file = SpriteSource.TEXTURE_ID_CONVERTER.idToFile(id.withSuffix(suffix))
        val resource = resources.getResource(file).orElse(null) ?: return null
        val image = resource.open().use(NativeImage::read)
        if (image.width == width && image.height == height) return image
        if (
            frameWidth % image.width == 0 && frameHeight % image.height == 0 &&
            width % frameWidth == 0 && height % frameHeight == 0
        ) {
            val repeated = NativeImage(width, height, true)
            for (y in 0 until height) for (x in 0 until width) {
                val frameX = x % frameWidth
                val frameY = y % frameHeight
                repeated.setPixel(
                    x,
                    y,
                    image.getPixel(frameX * image.width / frameWidth, frameY * image.height / frameHeight),
                )
            }
            image.close()
            return repeated
        }
        logger.warn("Ignoring LabPBR texture {}: expected {}x{}, got {}x{}", file, width, height, image.width, image.height)
        image.close()
        return null
    }

    private fun defaultSprite(id: Identifier, width: Int, height: Int): TranslatedSprite {
        fun image(pixel: Int) = NativeImage(width, height, true).also { output ->
            for (y in 0 until height) for (x in 0 until width) output.setPixel(x, y, pixel)
        }
        return TranslatedSprite(
            SpriteContents(id, FrameSize(width, height), image(argb(255, 128, 128, 255))),
            SpriteContents(id, FrameSize(width, height), image(argb(255, 0, 0, 255))),
            SpriteContents(id, FrameSize(width, height), image(argb(255, 255, 0, 0))),
        )
    }

    private fun sprite(
        atlas: Identifier,
        contents: SpriteContents,
        blocks: SpriteLoader.Preparations,
        base: TextureAtlasSprite,
        padding: Int,
    ): TextureAtlasSprite = TextureAtlasSpriteInvoker.`lumina$create`(
        atlas, contents, blocks.width(), blocks.height(), base.x, base.y, padding
    )

    private fun upload(
        atlas: TextureAtlas,
        blocks: SpriteLoader.Preparations,
        regions: Map<Identifier, TextureAtlasSprite>,
    ) {
        regions.values.forEach { it.contents().increaseMipLevel(blocks.mipLevel()) }
        atlas.upload(
            SpriteLoader.Preparations(
                blocks.width(),
                blocks.height(),
                blocks.mipLevel(),
                regions.getValue(net.minecraft.client.renderer.texture.MissingTextureAtlasSprite.getLocation()),
                regions,
                CompletableFuture.completedFuture(null),
            )
        )
    }

    private fun NativeImage.rgba8(x: Int, y: Int): Rgba8 {
        val pixel = getPixel(x, y)
        return Rgba8(pixel shr 16 and 255, pixel shr 8 and 255, pixel and 255, pixel ushr 24)
    }

    private fun linearRgb(pixel: Int) = Rgb(
        srgb(pixel shr 16 and 255),
        srgb(pixel shr 8 and 255),
        srgb(pixel and 255),
    )

    private fun srgb(channel: Int): Float {
        val value = channel / 255f
        return if (value <= 0.04045f) value / 12.92f else ((value + 0.055f) / 1.055f).pow(2.4f)
    }

    private fun normalAoPixel(sample: CanonicalMaterialSample) = argb(
        byte(sample.ambientOcclusion),
        byte(sample.tangentNormal.r * 0.5f + 0.5f),
        byte(sample.tangentNormal.g * 0.5f + 0.5f),
        byte(sample.tangentNormal.b * 0.5f + 0.5f),
    )

    private fun specularRoughnessPixel(sample: CanonicalMaterialSample) = argb(
        byte(sample.linearRoughness),
        byte(sample.specularF0.r),
        byte(sample.specularF0.g),
        byte(sample.specularF0.b),
    )

    private fun propertiesPixel(sample: CanonicalMaterialSample) = argb(
        255,
        byte(sample.diffuseWeight),
        byte(sample.emissionStrength),
        0,
    )

    private fun byte(value: Float) = (value.coerceIn(0f, 1f) * 255f).roundToInt()
    private fun argb(a: Int, r: Int, g: Int, b: Int) = a shl 24 or (r shl 16) or (g shl 8) or b

    private data class TranslatedSprite(
        val normalAo: SpriteContents,
        val specularRoughness: SpriteContents,
        val properties: SpriteContents,
    )
}
