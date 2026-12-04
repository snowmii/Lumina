package me.snowmii.lumina.engine.material

import com.mojang.blaze3d.platform.NativeImage
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.Lumina
import me.snowmii.lumina.mixin.accessor.DynamicTextureAtlasAccessor
import me.snowmii.lumina.mixin.accessor.SpriteContentsAccessor
import me.snowmii.lumina.mixin.accessor.TextureAtlasSpriteInvoker
import me.snowmii.lumina.vk.device.VulkanContext
import net.minecraft.client.renderer.texture.AbstractTexture
import net.minecraft.client.renderer.texture.SpriteContents
import net.minecraft.client.renderer.texture.SpriteLoader
import net.minecraft.client.renderer.texture.TextureAtlas
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import net.minecraft.client.renderer.texture.atlas.SpriteSource
import net.minecraft.client.resources.metadata.animation.AnimationMetadataSection
import net.minecraft.client.resources.metadata.animation.FrameSize
import net.minecraft.resources.Identifier
import net.minecraft.server.packs.resources.Resource
import net.minecraft.server.packs.resources.ResourceManager
import org.slf4j.LoggerFactory
import java.util.*
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal enum class MaterialMip { LINEAR, NORMAL_AO }

private fun srgb(channel: Int): Float {
    val value = channel / 255f
    return if (value <= 0.04045f) value / 12.92f else ((value + 0.055f) / 1.055f).pow(2.4f)
}

internal const val EMISSION_AUTHORED_MAX = 254
internal const val EMISSION_UNMAPPED = 255
private const val ATLAS_EMISSION_MASKED = 128
private const val ATLAS_EMISSION_AUTHORED = 64
private const val ATLAS_EMISSION_VALUE_MASK = 63

internal fun unmappedEmissionPixel(material: Int): Int =
    (material and 0xFFFF00FF.toInt()) or (EMISSION_UNMAPPED shl 8)

internal data class EmissionCounterpart(val path: String, val unlit: Boolean)

internal fun emissionCounterparts(path: String): List<EmissionCounterpart> = buildList(3) {
    when {
        path.endsWith("_lit") -> add(EmissionCounterpart(path.removeSuffix("_lit"), unlit = true))
        path.endsWith("_on") -> {
            val stem = path.removeSuffix("_on")
            add(EmissionCounterpart(stem, unlit = true))
            add(EmissionCounterpart("${stem}_off", unlit = true))
        }
        path.endsWith("_active") -> add(EmissionCounterpart(path.removeSuffix("_active") + "_inactive", unlit = true))
        path.endsWith("_awake") -> {
            val stem = path.removeSuffix("_awake")
            add(EmissionCounterpart("${stem}_dormant", unlit = true))
            add(EmissionCounterpart(stem, unlit = true))
        }
        else -> add(EmissionCounterpart("${path}_off", unlit = true))
    }
    val slash = path.lastIndexOf('/')
    val dir = if (slash >= 0) path.substring(0, slash + 1) else ""
    val name = if (slash >= 0) path.substring(slash + 1) else path
    val soulVariant = if (name.startsWith("soul_")) dir + name.removePrefix("soul_") else "${dir}soul_$name"
    add(EmissionCounterpart(soulVariant, unlit = false))
}

internal fun inferDiffEmissionMask(
    litArgb: IntArray,
    counterpartArgb: IntArray,
    pixelCount: Int = litArgb.size,
    unlit: Boolean = true,
): FloatArray? {
    val mask = FloatArray(pixelCount)
    var visible = 0
    var emissive = 0
    var counterpartTransparentOnLit = 0
    var emissiveLum = 0.0
    var unchangedLum = 0.0
    var maxEmissiveLum = 0.0
    for (index in 0..<pixelCount) {
        val lit = litArgb[index]
        if (lit ushr 24 == 0) continue
        visible++
        val other = counterpartArgb[index]
        val otherTransparent = other ushr 24 == 0
        if (otherTransparent) counterpartTransparentOnLit++
        val lr = lit shr 16 and 255
        val lg = lit shr 8 and 255
        val lb = lit and 255
        val or = other shr 16 and 255
        val og = other shr 8 and 255
        val ob = other and 255
        val delta = if (unlit) {
            maxOf(0, lr - or) + maxOf(0, lg - og) + maxOf(0, lb - ob)
        } else {
            abs(lr - or) + abs(lg - og) + abs(lb - ob)
        }
        val lum = 0.2126 * lr + 0.7152 * lg + 0.0722 * lb
        if (otherTransparent || delta > 24) {
            mask[index] = 1f
            emissive++
            emissiveLum += lum
            if (lum > maxEmissiveLum) maxEmissiveLum = lum
        } else {
            unchangedLum += lum
        }
    }
    if (visible == 0 || emissive == 0 || emissive == visible) return null
    if (visible == pixelCount && counterpartTransparentOnLit > 0) return null
    if (!unlit) {
        for (index in 0..<pixelCount) {
            if (mask[index] != 0f) continue
            val lit = litArgb[index]
            if (lit ushr 24 == 0) continue
            val lum = 0.2126 * (lit shr 16 and 255) + 0.7152 * (lit shr 8 and 255) + 0.0722 * (lit and 255)
            if (lum >= maxEmissiveLum - 1.0) {
                mask[index] = 1f
                emissive++
                emissiveLum += lum
                unchangedLum -= lum
            }
        }
        if (emissive == visible) return null
        if (emissiveLum / emissive <= unchangedLum / (visible - emissive)) return null
    }
    return mask
}

internal fun materialMipPixel(pixels: IntArray, kind: MaterialMip): Int {
    fun average(shift: Int) = pixels.sumOf { it ushr shift and 255 }.div(pixels.size.toFloat()).roundToInt()
    fun argb(a: Int, r: Int, g: Int, b: Int) = a shl 24 or (r shl 16) or (g shl 8) or b
    fun byte(value: Float) = (value.coerceIn(0f, 1f) * 255f).roundToInt()
    if (kind == MaterialMip.LINEAR) {
        val roughnessSquared = pixels.sumOf {
            val roughness = it ushr 16 and 255
            (roughness * roughness).toLong()
        }
        val emission = if (pixels.all { (it ushr 8 and 255) == EMISSION_UNMAPPED }) {
            EMISSION_UNMAPPED
        } else {
            pixels.sumOf { minOf(it ushr 8 and 255, EMISSION_AUTHORED_MAX) }
                .div(pixels.size.toFloat()).roundToInt().coerceIn(0, EMISSION_AUTHORED_MAX)
        }
        return argb(
            mergePackedProperties(IntArray(pixels.size) { pixels[it] ushr 24 }),
            meanRoughnessByte(roughnessSquared, pixels.size),
            emission,
            mergeMetalCodes(IntArray(pixels.size) { pixels[it] and 255 }),
        )
    }
    var x = 0f
    var y = 0f
    var z = 0f
    for (pixel in pixels) {
        val nx = (pixel ushr 16 and 255) / 127.5f - 1f
        val ny = (pixel ushr 8 and 255) / 127.5f - 1f
        x += nx
        y += ny
        z += sqrt((1f - nx * nx - ny * ny).coerceAtLeast(0f))
    }
    val length = sqrt(x * x + y * y + z * z)
    if (length > 1e-8f) {
        x /= length
        y /= length
    } else {
        x = 0f
        y = 0f
    }
    return argb(average(24), byte(x * 0.5f + 0.5f), byte(y * 0.5f + 0.5f), average(0))
}

private fun meanRoughnessByte(sumSquared: Long, count: Int): Int =
    if (sumSquared == 0L) 0 else sqrt(sumSquared.toDouble() / count).roundToInt().coerceAtLeast(1)

/**
 * Metal codes are lookup keys (230-237 metals, 238+ base colour), not quantities: averaging them makes gold beside
 * stone a bright dielectric and metals beside 255 wrong metals. Codes below 230 are real F0s and average; otherwise
 * the most frequent code wins, and the first one on a tie.
 */
internal fun mergeMetalCodes(codes: IntArray): Int {
    if (codes.all { it < 230 }) return (codes.sum().toFloat() / codes.size).roundToInt()
    var best = codes[0]
    var bestCount = 0
    for (candidate in codes) {
        val count = codes.count { it == candidate }
        if (count > bestCount) {
            best = candidate
            bestCount = count
        }
    }
    return best
}

internal fun mergePackedProperties(packed: IntArray): Int {
    val counts = IntArray(4)
    for (byte in packed) counts[byte ushr 6 and 3]++
    var kind = 0
    for (candidate in counts.indices) if (counts[candidate] > counts[kind]) kind = candidate
    val winners = packed.filter { it ushr 6 and 3 == kind }
    return (kind shl 6) or (winners.sumOf { it and 63 }.toFloat() / winners.size).roundToInt()
}

internal fun downsampleSpecularPixel(pixels: IntArray): Int {
    val metal = mergeMetalCodes(IntArray(pixels.size) { pixels[it] ushr 8 and 255 })
    var roughnessSquared = 0L
    var emissionSum = 0f
    var porosityCount = 0
    var porositySum = 0L
    var subsurfaceSum = 0L
    for (pixel in pixels) {
        val roughness = 255 - (pixel ushr 16 and 255)
        roughnessSquared += roughness * roughness
        val alpha = pixel ushr 24 and 255
        if (alpha in 1..254) emissionSum += alpha / 254f
        val blue = pixel and 255
        if (blue <= 64) {
            porosityCount++
            porositySum += blue
        } else {
            subsurfaceSum += blue
        }
    }
    val subsurfaceCount = pixels.size - porosityCount
    val blue = if (porosityCount >= subsurfaceCount) {
        (porositySum.toDouble() / porosityCount).roundToInt()
    } else {
        (subsurfaceSum.toDouble() / subsurfaceCount).roundToInt()
    }
    val smoothness = 255 - meanRoughnessByte(roughnessSquared, pixels.size)
    val avgEmission = emissionSum / pixels.size
    val emissionAlpha = if (avgEmission <= 0f) 255 else (avgEmission * 254f).roundToInt().coerceIn(1, 254)
    return emissionAlpha shl 24 or (smoothness shl 16) or (metal shl 8) or blue
}

internal fun neutralizeTransparentTexels(
    normalAo: IntArray, material: IntArray, baseArgb: IntArray, pixelCount: Int = baseArgb.size,
) {
    var visible = 0
    var ao = 0
    var height = 0
    var roughnessSquared = 0L
    val packedProperties = ArrayList<Int>()
    val metals = IntArray(256)
    for (index in 0..<pixelCount) {
        if (baseArgb[index] ushr 24 == 0) continue
        visible++
        ao += normalAo[index] ushr 24 and 255
        height += normalAo[index] and 255
        val roughness = material[index] ushr 16 and 255
        roughnessSquared += roughness * roughness
        packedProperties += material[index] ushr 24
        metals[material[index] and 255]++
    }
    if (visible == 0 || visible == pixelCount) return
    fun mean(sum: Int) = (sum.toFloat() / visible).roundToInt()
    fun mostFrequent(counts: IntArray): Int {
        var best = 0
        for (value in counts.indices) if (counts[value] > counts[best]) best = value
        return best
    }
    val normalPixel = (mean(ao) shl 24) or (128 shl 16) or (128 shl 8) or mean(height)
    val packed = mergePackedProperties(packedProperties.toIntArray())
    val materialPixel = (packed shl 24) or (meanRoughnessByte(roughnessSquared, visible) shl 16) or mostFrequent(metals)
    for (index in 0..<pixelCount) {
        if (baseArgb[index] ushr 24 != 0) continue
        normalAo[index] = normalPixel
        material[index] = materialPixel
    }
}

internal fun centerWaterNormalFrames(image: NativeImage, frameWidth: Int, frameHeight: Int) {
    val columns = image.width / frameWidth
    for (frame in 0..<columns * (image.height / frameHeight)) {
        val fx = frame % columns * frameWidth
        val fy = frame / columns * frameHeight
        var meanX = 0.0
        var meanY = 0.0
        for (y in fy..<fy + frameHeight) for (x in fx..<fx + frameWidth) {
            val pixel = image.getPixel(x, y)
            meanX += pixel ushr 16 and 255
            meanY += pixel ushr 8 and 255
        }
        meanX /= frameWidth * frameHeight
        meanY /= frameWidth * frameHeight
        var radiusSquared = 0.0
        for (y in fy..<fy + frameHeight) for (x in fx..<fx + frameWidth) {
            val pixel = image.getPixel(x, y)
            val nx = (pixel ushr 16 and 255) - meanX
            val ny = (pixel ushr 8 and 255) - meanY
            radiusSquared = maxOf(radiusSquared, nx * nx + ny * ny)
        }
        if (radiusSquared < 1.0) {
            for (y in fy..<fy + frameHeight) for (x in fx..<fx + frameWidth) {
                val pixel = image.getPixel(x, y)
                image.setPixel(x, y, (pixel and 0xFF0000FF.toInt()) or (128 shl 16) or (128 shl 8))
            }
            continue
        }
        val scale = if (radiusSquared > 126.0 * 126.0) 126.0 / sqrt(radiusSquared) else 1.0
        var errorX = 0.0
        var errorY = 0.0
        for (y in fy..<fy + frameHeight) for (x in fx..<fx + frameWidth) {
            val pixel = image.getPixel(x, y)
            val nx = 127.5 + ((pixel ushr 16 and 255) - meanX) * scale + errorX
            val ny = 127.5 + ((pixel ushr 8 and 255) - meanY) * scale + errorY
            val r = nx.roundToInt()
            val g = ny.roundToInt()
            errorX = nx - r
            errorY = ny - g
            image.setPixel(x, y, (pixel and 0xFF0000FF.toInt()) or (r shl 16) or (g shl 8))
        }
    }
}

object PbrMaterialAtlases {
    private val logger = LoggerFactory.getLogger("lumina-pbr")
    private val materials = PbrAtlas(Lumina.id("textures/atlas/materials"))
    private val clearGlassId = Identifier.withDefaultNamespace("block/glass")
    @Volatile private var emissionAtlas = EmissionAtlas.EMPTY
    @Volatile var clearGlassTranslucent: Boolean? = null
        private set
    @JvmStatic var alphaMask: AtlasAlphaMask
        get() = AtlasAlphaMask.current
        private set(value) { AtlasAlphaMask.current = value }
    private data class AnimatedBounds(val x0: Int, val y0: Int, val x1: Int, val y1: Int)

    private val waterBounds = ArrayList<FloatArray>()
    private var animatedBounds = emptyList<AnimatedBounds>()
    internal var animationTick = 0L
        private set
    internal var reloadRevision = 0L
        private set

    internal fun animatesPixels(x: Int, y: Int, width: Int, height: Int): Boolean =
        animatedBounds.any { b -> b.x0 < x + width && x < b.x1 && b.y0 < y + height && y < b.y1 }

    fun isWater(u: Float, v: Float): Boolean {
        for (i in 0..<waterBounds.size) {
            val b = waterBounds[i]
            if (u >= b[0] && u <= b[2] && v >= b[1] && v <= b[3]) return true
        }
        return false
    }

    val textureView: GpuTextureView? get() = materials.textureView
    internal val lookupView: GpuTextureView? get() = materials.lookupView

    @JvmStatic
    fun reload(resources: ResourceManager, blocks: SpriteLoader.Preparations) {
        if (VulkanContext.getCurrent() == null) {
            close()
            return
        }
        val emissionPixels = SparseAtlasTexels(blocks.width(), blocks.height(), 0)
        val authored = blocks.regions().mapNotNull { (id, baseSprite) ->
            if (usesDefaultMaterial(resources, id, baseSprite)) null else PbrSpriteFootprint(
                id, baseSprite.x, baseSprite.y, baseSprite.contents().width(), baseSprite.contents().height(),
                (baseSprite.u0 * blocks.width() - baseSprite.x).roundToInt(),
            )
        }
        val packing = PbrAtlasPacking.create(blocks.width(), blocks.height(), blocks.mipLevel(), authored)
        val scratch = TranslationScratch()
        var normalAnimated = 0
        var materialAnimated = 0
        val animated = LinkedHashSet<AnimatedBounds>()
        fun addAnimated(sprite: TextureAtlasSprite) {
            val x0 = (sprite.u0 * blocks.width()).roundToInt()
            val y0 = (sprite.v0 * blocks.height()).roundToInt()
            animated.add(AnimatedBounds(x0, y0, x0 + sprite.contents().width(), y0 + sprite.contents().height()))
        }
        waterBounds.clear()

        materials.upload(blocks, packing) {
            for ((id, baseSprite) in blocks.regions()) {
                if (baseSprite.isAnimated) addAnimated(baseSprite)
                if (isWaterSprite(id)) {
                    waterBounds.add(floatArrayOf(baseSprite.u0, baseSprite.v0, baseSprite.u1, baseSprite.v1))
                }
                val position = packing?.positions?.get(id)
                if (packing != null && position == null) {
                    val image = (baseSprite.contents() as SpriteContentsAccessor).`lumina$getOriginalImage`()
                    copyDefaultEmission(baseSprite, image, emissionPixels)
                    continue
                }
                val translated = runCatching { translateSprite(resources, id, baseSprite.contents(), scratch) }
                    .onFailure { logger.warn("Unable to translate PBR sprite {}; using unmaterialled defaults", id, it) }
                    .getOrElse { defaultSprite(id, baseSprite.contents().width(), baseSprite.contents().height()) }
                translated.normalAo.use { normal ->
                    translated.material.use { material ->
                        copyEmission(translated, baseSprite, emissionPixels)
                        val padding = (baseSprite.u0 * blocks.width() - baseSprite.x).roundToInt()
                        val width = packing?.width ?: blocks.width()
                        val height = packing?.height ?: blocks.height()
                        val x = position?.x ?: baseSprite.x
                        val y = position?.y ?: baseSprite.y
                        val border = position?.padding ?: padding
                        val normalSprite = TextureAtlasSpriteInvoker.`lumina$create`(materials.location(), normal, width, height, x, y, border)
                        val materialSprite = TextureAtlasSpriteInvoker.`lumina$create`(materials.location(), material, width, height, x, y, border)
                        generateMaterialMips(normal, blocks.mipLevel(), MaterialMip.NORMAL_AO)
                        sprite(normalSprite, translated.animation, 0)
                        generateMaterialMips(material, blocks.mipLevel(), MaterialMip.LINEAR)
                        sprite(materialSprite, translated.animation, 1)
                        if (normalSprite.isAnimated) normalAnimated++
                        if (materialSprite.isAnimated) {
                            materialAnimated++
                            addAnimated(baseSprite)
                        }
                    }
                }
            }
        }
        animatedBounds = animated.toList()
        reloadRevision++
        emissionAtlas = EmissionAtlas(emissionPixels)
        clearGlassTranslucent = hasTranslucentAlpha(blocks.regions()[clearGlassId])
        alphaMask = AtlasAlphaMask.build(blocks)
        if (packing != null) {
            logger.info("Packed {} authored PBR sprites into {}x{} (vanilla blocks {}x{})",
                authored.size, packing.width, packing.height, blocks.width(), blocks.height())
        }
        val uploadedSprites = packing?.positions?.size ?: blocks.regions().size
        logger.info(
            "Translated {} block sprites into Lumina material atlases: normalAo ({} static, {} animated), material ({} static, {} animated)",
            uploadedSprites,
            uploadedSprites - normalAnimated, normalAnimated,
            uploadedSprites - materialAnimated, materialAnimated,
        )
    }

    @JvmStatic
    fun tick() {
        animationTick++
        if (java.lang.Boolean.getBoolean("lumina.profile.skipAtlasAnimation")) return
        materials.tick()
    }

    @JvmStatic
    fun close() {
        materials.close()
        emissionAtlas = EmissionAtlas.EMPTY
        animatedBounds = emptyList()
        reloadRevision++
        clearGlassTranslucent = null
        alphaMask = AtlasAlphaMask.EMPTY
        waterBounds.clear()
    }

    private fun hasTranslucentAlpha(sprite: TextureAtlasSprite?): Boolean {
        val image = (sprite?.contents() as? SpriteContentsAccessor)?.`lumina$getOriginalImage`() ?: return false
        for (y in 0..<sprite.contents().height()) for (x in 0..<sprite.contents().width()) {
            if ((image.getPixel(x, y) ushr 24) in 1..254) return true
        }
        return false
    }

    /** Returns the quad's emissive coverage in `0..1`, or a negative value when it does not emit. */
    fun quadEmissiveCoverage(uvs: FloatArray, meshEmission: Int): Float {
        val atlas = emissionAtlas
        if (atlas.width == 0) return if (meshEmission > 0) 0f else -1f
        fun texels(a: Int, b: Int) = maxOf(abs(uvs[b * 2] - uvs[a * 2]) * atlas.width,
            abs(uvs[b * 2 + 1] - uvs[a * 2 + 1]) * atlas.height)
        val ns = ceil(texels(0, 1)).toInt().coerceIn(1, 16)
        val nt = ceil(texels(0, 3)).toInt().coerceIn(1, 16)
        var sum = 0
        var masked = false
        var authored = false
        for (j in 0..<nt) for (i in 0..<ns) {
            val s = (i + 0.5f) / ns
            val t = (j + 0.5f) / nt
            val u = (uvs[0] + (uvs[2] - uvs[0]) * s) * (1f - t) + (uvs[6] + (uvs[4] - uvs[6]) * s) * t
            val v = (uvs[1] + (uvs[3] - uvs[1]) * s) * (1f - t) + (uvs[7] + (uvs[5] - uvs[7]) * s) * t
            val sample = atlas.sample(u, v)
            val value = sample and ATLAS_EMISSION_VALUE_MASK
            sum += value
            if ((sample and ATLAS_EMISSION_MASKED) != 0) masked = true
            if ((sample and ATLAS_EMISSION_AUTHORED) != 0 && value > 0) authored = true
        }
        val emits = if (meshEmission > 0) !masked || sum > 0 else authored
        return if (emits) sum / (ATLAS_EMISSION_VALUE_MASK.toFloat() * ns * nt) else -1f
    }

    private fun areAllFramesIdentical(
        image: NativeImage,
        frameWidth: Int,
        frameHeight: Int,
        frameCount: Int,
    ): Boolean {
        if (frameCount <= 1) return true
        for (frame in 1 until frameCount) {
            val yOffset = frame * frameHeight
            for (y in 0 until frameHeight) {
                for (x in 0 until frameWidth) {
                    if (image.getPixel(x, yOffset + y) != image.getPixel(x, y)) {
                        return false
                    }
                }
            }
        }
        return true
    }

    private fun translateSprite(
        resources: ResourceManager,
        id: Identifier,
        base: SpriteContents,
        scratch: TranslationScratch,
    ): TranslatedSprite {
        val translated = translateImages(resources, id, base, scratch)
        val frameWidth = base.width()
        val frameHeight = base.height()
        val frameCount = if (frameHeight > 0) translated.normalAo.height / frameHeight else 1
        val outputs = Array(2) { i ->
            val img = if (i == 0) translated.normalAo else translated.material
            val isStatic = areAllFramesIdentical(img, frameWidth, frameHeight, frameCount)
            if (isStatic && frameCount > 1) {
                val staticImage = NativeImage(frameWidth, frameHeight, true)
                for (y in 0 until frameHeight) {
                    for (x in 0 until frameWidth) {
                        staticImage.setPixel(x, y, img.getPixel(x, y))
                    }
                }
                img.close()
                SpriteContents(id, FrameSize(frameWidth, frameHeight), staticImage)
            } else if (frameCount > 1 && translated.animation != null) {
                SpriteContents(
                    id,
                    FrameSize(frameWidth, frameHeight),
                    img,
                    Optional.of(translated.animation),
                    emptyList(),
                    Optional.empty(),
                )
            } else {
                SpriteContents(id, FrameSize(frameWidth, frameHeight), img)
            }
        }
        return TranslatedSprite(outputs[0], outputs[1], translated.emission, translated.animation)
    }

    private class TranslatedImages(
        val normalAo: NativeImage,
        val material: NativeImage,
        val emission: ByteArray,
        val animation: AnimationMetadataSection?,
    ) : AutoCloseable {
        override fun close() {
            normalAo.close()
            material.close()
        }
    }

    private fun translateImages(
        resources: ResourceManager,
        id: Identifier,
        base: SpriteContents,
        scratch: TranslationScratch,
        allowInferredDiff: Boolean = true,
    ): TranslatedImages {
        val frameWidth = base.width()
        val frameHeight = base.height()
        val original = (base as? SpriteContentsAccessor)?.`lumina$getOriginalImage`()

        val width: Int
        val height: Int
        val normalImage: NativeImage
        if (original != null) {
            width = original.width
            height = original.height
            normalImage = NativeImage(width, height, true)
        } else {
            val resource = resources.getResource(SpriteSource.TEXTURE_ID_CONVERTER.idToFile(id)).orElse(null)
            val img = resource?.let { res ->
                runCatching { res.open().use(NativeImage::read) }.getOrNull()
            } ?: NativeImage(frameWidth, frameHeight, true)
            width = img.width
            height = img.height
            normalImage = img
        }
        val pixelCount = width * height
        scratch.ensureCapacity(pixelCount)
        val basePixels = scratch.base
        val baseImage = original ?: normalImage
        for (index in 0..<pixelCount) basePixels[index] = baseImage.getPixel(index % width, index / width)

        val materialImage = NativeImage(width, height, true)
        val images = arrayOf(normalImage, materialImage)

        val animMetadata = runCatching {
            val fileId = SpriteSource.TEXTURE_ID_CONVERTER.idToFile(id)
            resources.getResource(fileId).orElse(null)?.metadata()?.getSection(AnimationMetadataSection.TYPE)?.orElse(null)
        }.getOrNull()

        val nonInterpolatedAnim = if (animMetadata != null && animMetadata.interpolatedFrames()) {
            AnimationMetadataSection(
                animMetadata.frames(),
                animMetadata.frameWidth(),
                animMetadata.frameHeight(),
                animMetadata.defaultFrameTime(),
                false,
            )
        } else {
            animMetadata
        }

        var maxEmission = 0
        val pbrWeights = scratch.emissionWeights
        val normalPixels = scratch.normal
        val materialPixels = scratch.material
        val normalSource = loadCompanion(resources, id, "_n", width, height, frameWidth, frameHeight)
        val specularSource = loadCompanion(resources, id, "_s", width, height, frameWidth, frameHeight)
        val isWater = isWaterSprite(id)

        val defaultSss = if (specularSource == null) defaultSubsurface(id) else 0f

        try {
            for (index in 0..<pixelCount) {
                val x = index % width
                val y = index / width
                val rawSample = LabPbr13Adapter.translate(
                    LabPbr13Sample(
                        baseColor = linearRgb(basePixels[index]),
                        normalTexel = normalSource?.rgba8(x, y),
                        specularTexel = specularSource?.rgba8(x, y),
                    )
                )
                val sample = when {
                    isWater -> rawSample.copy(ior = 1.333f, transmissionWeight = 1f, diffuseWeight = 0f, subsurface = 0f)
                    defaultSss > 0f -> rawSample.copy(subsurface = defaultSss)
                    else -> rawSample
                }
                val specTex = specularSource?.rgba8(x, y)
                val metalCode = when {
                    specTex != null -> specTex.g
                    sample.diffuseWeight < 0.5f -> 238
                    else -> (sample.specularF0.r * 255f).roundToInt().coerceIn(0, 229)
                }
                normalPixels[index] = normalAoPixel(sample)
                materialPixels[index] = materialPixel(sample, metalCode, isWater)
                maxEmission = maxOf(maxEmission, byte(sample.emissionStrength))
                pbrWeights[index] = sample.emissionStrength
            }
            neutralizeTransparentTexels(normalPixels, materialPixels, basePixels, pixelCount)
            for (index in 0..<pixelCount) {
                images[0].setPixel(index % width, index / width, normalPixels[index])
                images[1].setPixel(index % width, index / width, materialPixels[index])
            }
            val authoredPbr = maxEmission > 0
            var masked = authoredPbr
            if (!authoredPbr) {
                val inferred = if (allowInferredDiff) {
                    inferUnlitDiffEmission(resources, id, basePixels, width, height, frameWidth, frameHeight)
                } else {
                    null
                }
                if (inferred != null) {
                    masked = true
                    for (index in 0..<pixelCount) {
                        val weight = inferred[index]
                        pbrWeights[index] = weight
                        val x = index % width
                        val y = index / width
                        val pixel = images[1].getPixel(x, y) and 0xFFFF00FF.toInt()
                        images[1].setPixel(x, y, pixel or (emissionByte(weight) shl 8))
                    }
                } else {
                    for (index in 0..<pixelCount) {
                        val x = index % width
                        val y = index / width
                        images[1].setPixel(x, y, unmappedEmissionPixel(images[1].getPixel(x, y)))
                    }
                }
            }
            val flags = (if (masked) ATLAS_EMISSION_MASKED else 0) or (if (authoredPbr) ATLAS_EMISSION_AUTHORED else 0)
            val emission = ByteArray(frameWidth * frameHeight) { index ->
                val source = index % frameWidth + index / frameWidth * width
                val weight = if (masked) pbrWeights[source] else 1f
                ((weight * (basePixels[source] ushr 24) / 255f * ATLAS_EMISSION_VALUE_MASK).roundToInt() or flags).toByte()
            }
            return TranslatedImages(normalImage, materialImage, emission, nonInterpolatedAnim)
        } finally {
            normalSource?.close()
            specularSource?.close()
        }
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
        val baseFile = SpriteSource.TEXTURE_ID_CONVERTER.idToFile(id)
        val file = SpriteSource.TEXTURE_ID_CONVERTER.idToFile(id.withSuffix(suffix))
        return try {
            val resource = companionResource(resources, baseFile, file) ?: return null
            val image = resource.open().use(NativeImage::read)
            val (imageWidth, imageHeight) = image.width to image.height
            val kind = if (suffix == "_s") CompanionKind.SPECULAR else CompanionKind.NORMAL_AO
            fitCompanion(image, width, height, frameWidth, frameHeight, kind).also {
                if (it == null) logger.warn("Ignoring LabPBR texture {}: {}x{} does not fit {}x{}", file, imageWidth, imageHeight, width, height)
            }
        } catch (failure: Exception) {
            logger.warn("Ignoring unreadable LabPBR texture {}: {}", file, failure.toString())
            null
        }
    }

    private fun companionResource(resources: ResourceManager, baseFile: Identifier, file: Identifier): Resource? {
        val companions = resources.getResourceStack(file)
        if (companions.isEmpty()) return null
        val basePack = resources.getResource(baseFile).orElse(null)?.sourcePackId()
        companions.firstOrNull { it.sourcePackId() == basePack }?.let { return it }
        val top = resources.getResource(file).orElse(null) ?: return null
        return top.takeUnless { companion -> resources.getResourceStack(baseFile).any { it.sourcePackId() == companion.sourcePackId() } }
    }

    internal enum class CompanionKind { NORMAL_AO, SPECULAR, COLOR }

    internal fun fitCompanion(
        image: NativeImage,
        width: Int,
        height: Int,
        frameWidth: Int,
        frameHeight: Int,
        kind: CompanionKind,
    ): NativeImage? {
        if (image.width == width && image.height == height) return image
        try {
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
                return repeated
            }
            val sheetScale = image.width / width
            if (image.width % width == 0 && sheetScale > 1 && image.height == sheetScale * height) {
                return downsampleBlocks(image, sheetScale, width, height, kind)
            }
            val frameScale = image.width / frameWidth
            if (
                image.width % frameWidth == 0 && frameScale > 1 && image.height == frameScale * frameHeight &&
                width % frameWidth == 0 && height % frameHeight == 0
            ) {
                val frame = downsampleBlocks(image, frameScale, frameWidth, frameHeight, kind)
                try {
                    val tiled = NativeImage(width, height, true)
                    for (y in 0..<height) for (x in 0..<width) {
                        tiled.setPixel(x, y, frame.getPixel(x % frameWidth, y % frameHeight))
                    }
                    return tiled
                } finally {
                    frame.close()
                }
            }
            return null
        } finally {
            image.close()
        }
    }

    private fun downsampleBlocks(source: NativeImage, scale: Int, width: Int, height: Int, kind: CompanionKind): NativeImage {
        val output = NativeImage(width, height, true)
        for (y in 0..<height) for (x in 0..<width) {
            val pixels = IntArray(scale * scale) { source.getPixel(x * scale + it % scale, y * scale + it / scale) }
            output.setPixel(
                x,
                y,
                when (kind) {
                    CompanionKind.SPECULAR -> downsampleSpecularPixel(pixels)
                    CompanionKind.NORMAL_AO -> materialMipPixel(pixels, MaterialMip.NORMAL_AO)
                    CompanionKind.COLOR -> downsampleColorPixel(pixels)
                },
            )
        }
        return output
    }

    private fun downsampleColorPixel(pixels: IntArray): Int {
        var a = 0
        var r = 0
        var g = 0
        var b = 0
        for (pixel in pixels) {
            a += pixel ushr 24 and 0xFF
            r += pixel ushr 16 and 0xFF
            g += pixel ushr 8 and 0xFF
            b += pixel and 0xFF
        }
        val count = pixels.size
        val half = count / 2
        return argb((a + half) / count, (r + half) / count, (g + half) / count, (b + half) / count)
    }

    private fun defaultSprite(id: Identifier, width: Int, height: Int): TranslatedSprite {
        fun image(pixel: Int) = NativeImage(width, height, true).also { output ->
            for (y in 0..<height) for (x in 0..<width) output.setPixel(x, y, pixel)
        }
        return TranslatedSprite(
            SpriteContents(id, FrameSize(width, height), image(DEFAULT_NORMAL_AO)),
            SpriteContents(id, FrameSize(width, height), image(defaultMaterialPixel)),
            ByteArray(0),
        )
    }

    private val DEFAULT_NORMAL_AO = argb(255, 128, 128, 255)
    private val defaultMaterialPixel: Int by lazy {
        val sample = CanonicalMaterialSample.UNMATERIALLED.copy(porosity = LabPbr13Adapter.DEFAULT_POROSITY)
        unmappedEmissionPixel(materialPixel(sample, byte(sample.specularF0.r), false))
    }

    class FeatureMaterialImages(
        val width: Int,
        val height: Int,
        val normalAo: IntArray,
        val material: IntArray,
    )

    private class FeatureSprite(val contents: SpriteContents, val x: Int, val y: Int)

    /**
     * LabPBR normal/AO and material images laid out like [texture], translated from the pack's
     * `_n`/`_s` companions of the texture itself or of each atlas sprite; null when the pack has none.
     */
    fun featureMaterialImages(
        resources: ResourceManager, location: Identifier, texture: AbstractTexture,
    ): FeatureMaterialImages? {
        val width = texture.textureView.getWidth(0)
        val height = texture.textureView.getHeight(0)
        val owned = texture !is TextureAtlas
        val sprites = if (texture is TextureAtlas) {
            (texture as DynamicTextureAtlasAccessor).`lumina$getSprites`()
                .filter { hasCompanion(resources, it.contents().name()) }
                .map { FeatureSprite(it.contents(), (it.u0 * width).roundToInt(), (it.v0 * height).roundToInt()) }
        } else {
            val converter = SpriteSource.TEXTURE_ID_CONVERTER
            if (!converter.matches(location)) return null
            val id = converter.fileToId(location)
            if (!hasCompanion(resources, id)) return null
            val image = runCatching { resources.getResource(location).orElse(null)?.open()?.use(NativeImage::read) }
                .getOrNull() ?: return null
            listOf(FeatureSprite(SpriteContents(id, FrameSize(image.width, image.height), image), 0, 0))
        }
        if (sprites.isEmpty()) return null
        val normalAo = IntArray(width * height) { DEFAULT_NORMAL_AO }
        val material = IntArray(width * height) { defaultMaterialPixel }
        val scratch = TranslationScratch()
        try {
            for (sprite in sprites) {
                val id = sprite.contents.name()
                val translated = runCatching {
                    translateImages(resources, id, sprite.contents, scratch, allowInferredDiff = false)
                }
                    .onFailure { logger.warn("Unable to translate PBR texture {}; using defaults", id, it) }
                    .getOrNull() ?: continue
                translated.use {
                    copyFirstFrame(it.normalAo, sprite, normalAo, width, height)
                    copyFirstFrame(it.material, sprite, material, width, height)
                }
            }
        } finally {
            if (owned) sprites.forEach { it.contents.close() }
        }
        return FeatureMaterialImages(width, height, normalAo, material)
    }

    private fun copyFirstFrame(image: NativeImage, sprite: FeatureSprite, target: IntArray, width: Int, height: Int) {
        for (y in 0..<sprite.contents.height()) for (x in 0..<sprite.contents.width()) {
            val tx = sprite.x + x
            val ty = sprite.y + y
            if (tx in 0..<width && ty in 0..<height) target[ty * width + tx] = image.getPixel(x, y)
        }
    }

    private fun isWaterSprite(id: Identifier): Boolean =
        id.namespace == "minecraft" && (id.path.contains("water_still") ||
            id.path.contains("water_flow") || id.path.contains("water_overlay"))

    private fun inferUnlitDiffEmission(
        resources: ResourceManager,
        id: Identifier,
        basePixels: IntArray,
        width: Int,
        height: Int,
        frameWidth: Int,
        frameHeight: Int,
    ): FloatArray? {
        val converter = SpriteSource.TEXTURE_ID_CONVERTER
        val baseFile = converter.idToFile(id)
        for (counterpart in emissionCounterparts(id.path)) {
            val counterpartId = Identifier.fromNamespaceAndPath(id.namespace, counterpart.path)
            val resource = companionResource(resources, baseFile, converter.idToFile(counterpartId)) ?: continue
            val raw = runCatching { resource.open().use(NativeImage::read) }.getOrNull() ?: continue
            val fitted = fitCompanion(raw, width, height, frameWidth, frameHeight, CompanionKind.COLOR) ?: continue
            val mask = try {
                val pixelCount = width * height
                val otherPixels = IntArray(pixelCount) { fitted.getPixel(it % width, it / width) }
                inferDiffEmissionMask(basePixels, otherPixels, pixelCount, unlit = counterpart.unlit)
            } finally {
                fitted.close()
            }
            if (mask != null) return mask
        }
        return null
    }

    private fun usesDefaultMaterial(resources: ResourceManager, id: Identifier, base: TextureAtlasSprite): Boolean {
        if ((base.contents() as? SpriteContentsAccessor)?.`lumina$getOriginalImage`() == null) return false
        if (defaultSubsurface(id) > 0f || isWaterSprite(id)) return false
        return !hasCompanion(resources, id) && !hasEmissionCounterpart(resources, id)
    }

    private fun hasEmissionCounterpart(resources: ResourceManager, id: Identifier): Boolean {
        val converter = SpriteSource.TEXTURE_ID_CONVERTER
        val baseFile = converter.idToFile(id)
        return try {
            emissionCounterparts(id.path).any { counterpart ->
                val counterpartId = Identifier.fromNamespaceAndPath(id.namespace, counterpart.path)
                companionResource(resources, baseFile, converter.idToFile(counterpartId)) != null
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun hasCompanion(resources: ResourceManager, id: Identifier): Boolean {
        val converter = SpriteSource.TEXTURE_ID_CONVERTER
        val file = converter.idToFile(id)
        return try {
            companionResource(resources, file, converter.idToFile(id.withSuffix("_n"))) != null ||
                companionResource(resources, file, converter.idToFile(id.withSuffix("_s"))) != null
        } catch (_: Exception) {
            false
        }
    }

    private fun copyDefaultEmission(base: TextureAtlasSprite, image: NativeImage, destination: SparseAtlasTexels) {
        val x0 = (base.u0 * destination.width).roundToInt()
        val y0 = (base.v0 * destination.height).roundToInt()
        for (y in 0..<base.contents().height()) for (x in 0..<base.contents().width()) {
            destination[x0 + x, y0 + y] = ((image.getPixel(x, y) ushr 24) * ATLAS_EMISSION_VALUE_MASK / 255f).roundToInt()
        }
    }

    private fun generateMaterialMips(contents: SpriteContents, maxLevel: Int, kind: MaterialMip) {
        val levels = arrayOfNulls<NativeImage>(maxLevel + 1)
        levels[0] = (contents as SpriteContentsAccessor).`lumina$getOriginalImage`()
        val id = contents.name()
        val water = kind == MaterialMip.NORMAL_AO && isWaterSprite(id)
        if (water) centerWaterNormalFrames(requireNotNull(levels[0]), contents.width(), contents.height())
        val pixels = IntArray(4)
        try {
            for (level in 1..maxLevel) {
                val source = requireNotNull(levels[level - 1])
                val output = NativeImage(source.width shr 1, source.height shr 1, true)
                levels[level] = output
                for (y in 0..<output.height) for (x in 0..<output.width) {
                    for (sample in pixels.indices) {
                        pixels[sample] = source.getPixel(x * 2 + sample.and(1), y * 2 + sample.shr(1))
                    }
                    output.setPixel(x, y, materialMipPixel(pixels, kind))
                }
                if (water) centerWaterNormalFrames(output, contents.width() shr level, contents.height() shr level)
            }
            contents.`lumina$setMipLevels`(levels.requireNoNulls())
        } catch (failure: Throwable) {
            for (level in 1..maxLevel) levels[level]?.close()
            throw failure
        }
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

    private fun normalAoPixel(sample: CanonicalMaterialSample) = argb(
        byte(sample.ambientOcclusion),
        byte(sample.tangentNormal.r * 0.5f + 0.5f),
        byte(sample.tangentNormal.g * 0.5f + 0.5f),
        byte(sample.height),
    )

    internal fun materialPixel(
        sample: CanonicalMaterialSample,
        metalCode: Int,
        isWater: Boolean,
    ): Int {
        val porosityKind = !isWater && sample.subsurface <= 0f
        val value = when {
            isWater -> 1f
            porosityKind -> sample.porosity
            else -> sample.subsurface
        }
        val packedExtra = (value.coerceIn(0f, 1f) * 63f).roundToInt() or
            (if (isWater) 64 else 0) or (if (porosityKind) 128 else 0)
        return argb(
            packedExtra,
            byte(sqrt(sample.linearRoughness.coerceIn(0f, 1f))),
            emissionByte(sample.emissionStrength),
            metalCode.coerceIn(0, 255),
        )
    }

    private fun emissionByte(value: Float) = (value.coerceIn(0f, 1f) * EMISSION_AUTHORED_MAX).roundToInt()

    private val fleshyThinKeywords = arrayOf(
        "mushroom", "fungus", "nether_wart", "coral", "cobweb", "chorus", "sea_pickle", "frogspawn",
        "melon_stem", "pumpkin_stem",
    )

    private val fullBlockSubsurface = mapOf("snow" to 0.6f, "wool" to 0.3f)

    internal fun defaultSubsurface(id: Identifier): Float {
        if (id.namespace != "minecraft") return 0f
        val path = id.path
        if (path.contains("grass_block")) return 0f
        if (isFoliageSprite(path) || (!path.contains("dead_") && fleshyThinKeywords.any { path.contains(it) })) return 0.40f
        return fullBlockSubsurface.entries.firstOrNull { path.contains(it.key) }?.value ?: 0f
    }

    private fun isFoliageSprite(path: String): Boolean {
        val keywords = arrayOf(
            "leaves", "short_grass", "tall_grass", "fern", "large_fern", "seagrass", "kelp",
            "sapling", "vine", "lily_pad", "moss_carpet", "pink_petals", "spore_blossom",
            "bamboo", "sugar_cane", "roots", "sprouts", "wheat", "carrots", "potatoes",
            "beetroots", "sweet_berry_bush", "cave_vines", "glow_lichen", "hanging_roots",
            "big_dripleaf", "small_dripleaf", "azalea", "propagule", "pitcher_crop",
            "torchflower", "dandelion", "poppy", "blue_orchid", "allium", "azure_bluet",
            "tulip", "oxeye_daisy", "cornflower", "lily_of_the_valley", "wither_rose",
            "sunflower", "lilac", "rose_bush", "peony", "pitcher_plant", "dead_bush"
        )
        return keywords.any { path.contains(it) }
    }

    private fun copyEmission(
        translated: TranslatedSprite,
        base: TextureAtlasSprite,
        destination: SparseAtlasTexels,
    ) {
        if (translated.emission.isEmpty()) return
        val frameWidth = base.contents().width()
        val frameHeight = base.contents().height()
        val x0 = (base.u0 * destination.width).roundToInt()
        val y0 = (base.v0 * destination.height).roundToInt()
        for (y in 0..<frameHeight) for (x in 0..<frameWidth) {
            destination[x0 + x, y0 + y] = translated.emission[x + y * frameWidth].toInt() and 0xFF
        }
    }

    private fun byte(value: Float) = (value.coerceIn(0f, 1f) * 255f).roundToInt()
    private fun argb(a: Int, r: Int, g: Int, b: Int) = a shl 24 or (r shl 16) or (g shl 8) or b

    private data class TranslatedSprite(
        val normalAo: SpriteContents,
        val material: SpriteContents,
        val emission: ByteArray,
        val animation: AnimationMetadataSection? = null,
    )

    private class TranslationScratch {
        var base = IntArray(0)
            private set
        var normal = IntArray(0)
            private set
        var material = IntArray(0)
            private set
        var emissionWeights = FloatArray(0)
            private set

        fun ensureCapacity(pixelCount: Int) {
            if (base.size >= pixelCount) return
            normal = IntArray(pixelCount)
            material = IntArray(pixelCount)
            emissionWeights = FloatArray(pixelCount)
            base = IntArray(pixelCount)
        }
    }

    private class EmissionAtlas(private val pixels: SparseAtlasTexels) {
        val width: Int get() = pixels.width
        val height: Int get() = pixels.height

        fun sample(u: Float, v: Float): Int {
            if (width == 0 || height == 0) return 0
            return pixels[(u * width).toInt().coerceIn(0, width - 1), (v * height).toInt().coerceIn(0, height - 1)]
        }

        companion object { val EMPTY = EmissionAtlas(SparseAtlasTexels(0, 0, 0)) }
    }
}
