package me.snowmii.lumina.engine.material

import com.mojang.blaze3d.platform.NativeImage
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.Lumina
import me.snowmii.lumina.mixin.SpriteContentsAccessor
import me.snowmii.lumina.mixin.TextureAtlasSpriteInvoker
import net.minecraft.client.renderer.texture.MissingTextureAtlasSprite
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
import kotlin.collections.iterator
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal enum class MaterialMip { LINEAR, NORMAL_AO }

/** Eight-bit optical packing shared by raster and hardware material decoders. */
internal const val CANONICAL_IOR_MIN = 1f
internal const val CANONICAL_IOR_MAX = 3f
internal fun encodeCanonicalIor(ior: Float): Float =
    ((ior.coerceIn(CANONICAL_IOR_MIN, CANONICAL_IOR_MAX) - CANONICAL_IOR_MIN) /
        (CANONICAL_IOR_MAX - CANONICAL_IOR_MIN))

internal fun packMaterialIor(ior: Float, emissionMapped: Boolean): Int =
    (encodeCanonicalIor(ior) * 127f).roundToInt() or if (emissionMapped) 128 else 0

internal fun materialMipPixel(pixels: IntArray, kind: MaterialMip): Int {
    fun average(shift: Int) = pixels.sumOf { it ushr shift and 255 }.div(pixels.size.toFloat()).roundToInt()
    fun argb(a: Int, r: Int, g: Int, b: Int) = a shl 24 or (r shl 16) or (g shl 8) or b
    fun byte(value: Float) = (value.coerceIn(0f, 1f) * 255f).roundToInt()
    if (kind == MaterialMip.LINEAR) {
        return argb(average(24), average(16), average(8), average(0))
    }
    var x = 0f
    var y = 0f
    var z = 0f
    for (pixel in pixels) {
        x += (pixel ushr 16 and 255) / 127.5f - 1f
        y += (pixel ushr 8 and 255) / 127.5f - 1f
        z += (pixel and 255) / 127.5f - 1f
    }
    val length = sqrt(x * x + y * y + z * z)
    if (length > 1e-8f) {
        x /= length
        y /= length
        z /= length
    } else {
        z = 1f
    }
    return argb(average(24), byte(x * 0.5f + 0.5f), byte(y * 0.5f + 0.5f), byte(z * 0.5f + 0.5f))
}

/** Owns engine-format atlases. LabPBR channel layouts stop at reload-time translation here. */
object PbrMaterialAtlases {
    private val logger = LoggerFactory.getLogger("lumina-pbr")
    private val normalAo = TextureAtlas(Lumina.id("textures/atlas/material_normal_ao.png"))
    private val specularRoughness = TextureAtlas(Lumina.id("textures/atlas/material_specular_roughness.png"))
    private val properties = TextureAtlas(Lumina.id("textures/atlas/material_properties.png"))
    @Volatile private var emissionAtlas = EmissionAtlas.EMPTY

    val normalAoView: GpuTextureView? get() = normalAo.textureView
    val specularRoughnessView: GpuTextureView? get() = specularRoughness.textureView
    val propertiesView: GpuTextureView? get() = properties.textureView

    @JvmStatic
    fun reload(resources: ResourceManager, blocks: SpriteLoader.Preparations) {
        val normalRegions = HashMap<Identifier, TextureAtlasSprite>(blocks.regions().size)
        val specularRegions = HashMap<Identifier, TextureAtlasSprite>(blocks.regions().size)
        val propertyRegions = HashMap<Identifier, TextureAtlasSprite>(blocks.regions().size)
        val emissionPixels = ByteArray(blocks.width() * blocks.height())
        val loader = SpriteResourceLoader.create(emptySet())

        for ((id, baseSprite) in blocks.regions()) {
            val translated = runCatching { translateSprite(resources, loader, id, baseSprite) }
                .onFailure { logger.warn("Unable to translate PBR sprite {}; using unmaterialled defaults", id, it) }
                .getOrElse { defaultSprite(id, baseSprite.contents().width(), baseSprite.contents().height()) }
            val padding = (baseSprite.u0 * blocks.width() - baseSprite.x).roundToInt()
            normalRegions[id] = sprite(normalAo.location(), translated.normalAo, blocks, baseSprite, padding)
            specularRegions[id] = sprite(specularRoughness.location(), translated.specularRoughness, blocks, baseSprite, padding)
            propertyRegions[id] = sprite(properties.location(), translated.properties, blocks, baseSprite, padding)
            copyEmission(translated, baseSprite, blocks.width(), blocks.height(), emissionPixels)
        }

        upload(normalAo, blocks, normalRegions, MaterialMip.NORMAL_AO)
        upload(specularRoughness, blocks, specularRegions, MaterialMip.LINEAR)
        upload(properties, blocks, propertyRegions, MaterialMip.LINEAR)
        emissionAtlas = EmissionAtlas(blocks.width(), blocks.height(), emissionPixels)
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
        emissionAtlas = EmissionAtlas.EMPTY
    }

    /** Sprite-level maximum used only to admit triangles; shaders resolve actual emission per texel. */
    fun emissionCandidateStrength(uvs: FloatArray): Float {
        val atlas = emissionAtlas
        var result = 0
        for (vertex in 0..<uvs.size / 2) {
            result = maxOf(result, atlas.sample(uvs[vertex * 2], uvs[vertex * 2 + 1]))
        }
        if (uvs.size >= 6) {
            result = maxOf(
                result,
                atlas.sample(
                    (uvs[0] + uvs[2] + uvs[4]) / 3f,
                    (uvs[1] + uvs[3] + uvs[5]) / 3f,
                ),
            )
        }
        return result / 255f
    }

    private fun translateSprite(
        resources: ResourceManager,
        loader: SpriteResourceLoader,
        id: Identifier,
        baseSprite: TextureAtlasSprite,
    ): TranslatedSprite {
        val outputs = Array(3) { loadBaseContents(resources, loader, id, baseSprite) }
        val images = outputs.map { (it as SpriteContentsAccessor).`lumina$getOriginalImage`() }
        var maxEmission = 0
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
                maxEmission = maxOf(maxEmission, byte(sample.emissionStrength))
            }
            if (maxEmission > 0) markEmissionMapped(images[2])
        } finally {
            normalSource?.close()
            specularSource?.close()
        }
        return TranslatedSprite(outputs[0], outputs[1], outputs[2], maxEmission)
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
            for (y in 0..<height) for (x in 0..<width) {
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
            for (y in 0..<height) for (x in 0..<width) output.setPixel(x, y, pixel)
        }
        return TranslatedSprite(
            SpriteContents(id, FrameSize(width, height), image(argb(255, 128, 128, 255))),
            SpriteContents(id, FrameSize(width, height), image(argb(255, 0, 0, 255))),
            SpriteContents(
                id,
                FrameSize(width, height),
                image(argb(packMaterialIor(1.5f, false), 255, 0, 255)),
            ),
            0,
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
        mip: MaterialMip,
    ) {
        regions.values.forEach { generateMaterialMips(it.contents(), blocks.mipLevel(), mip) }
        atlas.upload(
            SpriteLoader.Preparations(
                blocks.width(),
                blocks.height(),
                blocks.mipLevel(),
                regions.getValue(MissingTextureAtlasSprite.getLocation()),
                regions,
                CompletableFuture.completedFuture(null),
            )
        )
    }

    private fun generateMaterialMips(contents: SpriteContents, maxLevel: Int, kind: MaterialMip) {
        val levels = arrayOfNulls<NativeImage>(maxLevel + 1)
        levels[0] = (contents as SpriteContentsAccessor).`lumina$getOriginalImage`()
        for (level in 1..maxLevel) {
            val source = requireNotNull(levels[level - 1])
            val output = NativeImage(source.width shr 1, source.height shr 1, true)
            for (y in 0..<output.height) for (x in 0..<output.width) {
                val pixels = IntArray(4) { sample ->
                    source.getPixel(x * 2 + sample.and(1), y * 2 + sample.shr(1))
                }
                output.setPixel(x, y, materialMipPixel(pixels, kind))
            }
            levels[level] = output
        }
        contents.`lumina$setMipLevels`(levels.requireNoNulls())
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
        packMaterialIor(sample.ior, false),
        byte(sample.diffuseWeight),
        byte(sample.emissionStrength),
        byte(sample.transmissionWeight),
    )

    /** Mark whole sprite as a candidate; this atlas must never drive final radiance. */
    private fun copyEmission(
        translated: TranslatedSprite,
        base: TextureAtlasSprite,
        atlasWidth: Int,
        atlasHeight: Int,
        destination: ByteArray,
    ) {
        if (translated.maxEmission == 0) return
        val frameWidth = base.contents().width()
        val frameHeight = base.contents().height()
        val x0 = (base.u0 * atlasWidth).roundToInt()
        val y0 = (base.v0 * atlasHeight).roundToInt()
        for (y in 0..<frameHeight) for (x in 0..<frameWidth) {
            val destinationX = x0 + x
            val destinationY = y0 + y
            if (destinationX in 0..<atlasWidth && destinationY in 0..<atlasHeight) {
                destination[destinationX + destinationY * atlasWidth] = translated.maxEmission.toByte()
            }
        }
    }

    private fun markEmissionMapped(image: NativeImage) {
        for (y in 0..<image.height) for (x in 0..<image.width) {
            image.setPixel(x, y, image.getPixel(x, y) or (128 shl 24))
        }
    }

    private fun byte(value: Float) = (value.coerceIn(0f, 1f) * 255f).roundToInt()
    private fun argb(a: Int, r: Int, g: Int, b: Int) = a shl 24 or (r shl 16) or (g shl 8) or b

    private data class TranslatedSprite(
        val normalAo: SpriteContents,
        val specularRoughness: SpriteContents,
        val properties: SpriteContents,
        val maxEmission: Int,
    )

    private data class EmissionAtlas(val width: Int, val height: Int, val pixels: ByteArray) {
        fun sample(u: Float, v: Float): Int {
            if (width == 0 || height == 0) return 0
            val x = (u * width).toInt().coerceIn(0, width - 1)
            val y = (v * height).toInt().coerceIn(0, height - 1)
            return pixels[x + y * width].toInt() and 0xFF
        }

        companion object { val EMPTY = EmissionAtlas(0, 0, ByteArray(0)) }
    }
}
