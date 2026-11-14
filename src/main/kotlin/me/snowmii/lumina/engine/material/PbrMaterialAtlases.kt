package me.snowmii.lumina.engine.material

import com.mojang.blaze3d.platform.NativeImage
import com.mojang.blaze3d.buffers.Std140Builder
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.Lumina
import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.mixin.SpriteContentsAccessor
import me.snowmii.lumina.mixin.TextureAtlasSpriteInvoker
import me.snowmii.lumina.vk.VulkanContextRegistry
import net.minecraft.client.renderer.texture.SpriteContents
import net.minecraft.client.renderer.texture.SpriteLoader
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import net.minecraft.client.renderer.texture.atlas.SpriteSource
import net.minecraft.client.resources.metadata.animation.AnimationMetadataSection
import net.minecraft.client.resources.metadata.animation.FrameSize
import net.minecraft.resources.Identifier
import net.minecraft.server.packs.resources.Resource
import net.minecraft.server.packs.resources.ResourceManager
import org.slf4j.LoggerFactory
import org.lwjgl.system.MemoryStack
import java.util.Optional
import kotlin.collections.iterator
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

internal fun unmappedEmissionPixel(material: Int): Int = (material and 0xFFFF00FF.toInt()) or (255 shl 8)

internal fun materialMipPixel(pixels: IntArray, kind: MaterialMip): Int {
    fun average(shift: Int) = pixels.sumOf { it ushr shift and 255 }.div(pixels.size.toFloat()).roundToInt()
    fun argb(a: Int, r: Int, g: Int, b: Int) = a shl 24 or (r shl 16) or (g shl 8) or b
    fun byte(value: Float) = (value.coerceIn(0f, 1f) * 255f).roundToInt()
    if (kind == MaterialMip.LINEAR) {
        return argb(average(24), average(16), average(8), mergeMetalCodes(IntArray(pixels.size) { pixels[it] and 255 }))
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

internal fun downsampleSpecularPixel(pixels: IntArray): Int {
    fun average(shift: Int) = (pixels.sumOf { it ushr shift and 255 }.toFloat() / pixels.size).roundToInt()
    val metal = mergeMetalCodes(IntArray(pixels.size) { pixels[it] ushr 8 and 255 })
    return average(24) shl 24 or (average(16) shl 16) or (metal shl 8) or average(0)
}

internal fun neutralizeTransparentTexels(
    normalAo: IntArray, material: IntArray, baseArgb: IntArray, pixelCount: Int = baseArgb.size,
) {
    var visible = 0
    var ao = 0
    var height = 0
    var roughness = 0
    var emission = 0
    var porosity = 0
    val flags = IntArray(4)
    val metals = IntArray(256)
    for (index in 0..<pixelCount) {
        if (baseArgb[index] ushr 24 == 0) continue
        visible++
        ao += normalAo[index] ushr 24 and 255
        height += normalAo[index] and 255
        roughness += material[index] ushr 16 and 255
        emission += material[index] ushr 8 and 255
        porosity += material[index] ushr 24 and 63
        flags[material[index] ushr 30 and 3]++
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
    val packed = (mostFrequent(flags) shl 6) or mean(porosity)
    val materialPixel = (packed shl 24) or (mean(roughness) shl 16) or (mean(emission) shl 8) or mostFrequent(metals)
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
    private const val SETTINGS_BYTES = 16
    private val logger = LoggerFactory.getLogger("lumina-pbr")
    private val materials = PbrAtlas(Lumina.id("textures/atlas/materials"))
    @Volatile private var emissionAtlas = EmissionAtlas.EMPTY
    @JvmStatic var alphaMask: AtlasAlphaMask
        get() = AtlasAlphaMask.current
        private set(value) { AtlasAlphaMask.current = value }
    private val waterBounds = ArrayList<FloatArray>()
    var settingsBuffer: GpuBuffer? = null
        private set
    private var uploadedTransparentIor = Float.NaN
    private var uploadedDynamicTracing = Float.NaN
    private var uploadedMipBias = Float.NaN
    private var materialLevels = 0f
    private var uploadedMaterialLevels = Float.NaN

    fun isWater(u: Float, v: Float): Boolean {
        for (i in 0..<waterBounds.size) {
            val b = waterBounds[i]
            if (u >= b[0] && u <= b[2] && v >= b[1] && v <= b[3]) return true
        }
        return false
    }

    fun updateSettings(
        transparentIor: Float,
        dynamicTracing: Boolean = LuminaConfig.dynamicGeometryTracing, mipBias: Float = 0f,
    ) {
        val buffer = settingsBuffer ?: RenderSystem.getDevice().createBuffer(
            { "Lumina material settings" }, GpuBuffer.USAGE_UNIFORM or GpuBuffer.USAGE_COPY_DST, SETTINGS_BYTES.toLong()
        ).also { settingsBuffer = it }
        val dynamicFlag = if (dynamicTracing) 1f else 0f
        if (uploadedTransparentIor == transparentIor && uploadedDynamicTracing == dynamicFlag &&
            uploadedMipBias == mipBias && uploadedMaterialLevels == materialLevels) return
        MemoryStack.stackPush().use { stack ->
            val data = Std140Builder.onStack(stack, SETTINGS_BYTES)
                .putVec4(materialLevels, transparentIor, dynamicFlag, mipBias).get()
            RenderSystem.getDevice().createCommandEncoder().writeToBuffer(buffer.slice(), data)
        }
        uploadedTransparentIor = transparentIor
        uploadedDynamicTracing = dynamicFlag
        uploadedMipBias = mipBias
        uploadedMaterialLevels = materialLevels
    }

    val textureView: GpuTextureView? get() = materials.textureView

    @JvmStatic
    fun reload(resources: ResourceManager, blocks: SpriteLoader.Preparations) {
        if (VulkanContextRegistry.getCurrent() == null) {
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
        waterBounds.clear()

        materials.upload(blocks, packing) {
            for ((id, baseSprite) in blocks.regions()) {
                if (id.namespace == "minecraft" && (id.path.contains("water_still") || id.path.contains("water_flow"))) {
                    waterBounds.add(floatArrayOf(baseSprite.u0, baseSprite.v0, baseSprite.u1, baseSprite.v1))
                }
                val position = packing?.positions?.get(id)
                if (packing != null && position == null) {
                    val image = (baseSprite.contents() as SpriteContentsAccessor).`lumina$getOriginalImage`()
                    copyDefaultEmission(baseSprite, image, emissionPixels)
                    continue
                }
                val translated = runCatching { translateSprite(resources, id, baseSprite, scratch) }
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
                        if (materialSprite.isAnimated) materialAnimated++
                    }
                }
            }
        }
        materialLevels = blocks.mipLevel().toFloat()
        emissionAtlas = EmissionAtlas(emissionPixels)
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
        if (java.lang.Boolean.getBoolean("lumina.profile.skipAtlasAnimation")) return
        materials.tick()
    }

    @JvmStatic
    fun close() {
        settingsBuffer?.close()
        settingsBuffer = null
        uploadedTransparentIor = Float.NaN
        materials.close()
        emissionAtlas = EmissionAtlas.EMPTY
        alphaMask = AtlasAlphaMask.EMPTY
        waterBounds.clear()
    }

    fun emissionMapped(uvs: FloatArray): Boolean =
        emissionAtlas.sample((uvs[0] + uvs[4]) * 0.5f, (uvs[1] + uvs[5]) * 0.5f) >= 128

    fun emissiveCoverage(uvs: FloatArray): Float {
        val atlas = emissionAtlas
        if (atlas.width == 0) return 0f
        fun texels(a: Int, b: Int) = maxOf(abs(uvs[b * 2] - uvs[a * 2]) * atlas.width,
            abs(uvs[b * 2 + 1] - uvs[a * 2 + 1]) * atlas.height)
        val ns = ceil(texels(0, 1)).toInt().coerceIn(1, 16)
        val nt = ceil(texels(0, 3)).toInt().coerceIn(1, 16)
        var sum = 0
        for (j in 0..<nt) for (i in 0..<ns) {
            val s = (i + 0.5f) / ns
            val t = (j + 0.5f) / nt
            val u = (uvs[0] + (uvs[2] - uvs[0]) * s) * (1f - t) + (uvs[6] + (uvs[4] - uvs[6]) * s) * t
            val v = (uvs[1] + (uvs[3] - uvs[1]) * s) * (1f - t) + (uvs[7] + (uvs[5] - uvs[7]) * s) * t
            sum += atlas.sample(u, v) and 127
        }
        return sum / (127f * ns * nt)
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
        baseSprite: TextureAtlasSprite,
        scratch: TranslationScratch,
    ): TranslatedSprite {
        val frameWidth = baseSprite.contents().width()
        val frameHeight = baseSprite.contents().height()
        val original = (baseSprite.contents() as? SpriteContentsAccessor)?.`lumina$getOriginalImage`()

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

        val frameCount = if (frameHeight > 0) height / frameHeight else 1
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
        val isWater = id.namespace == "minecraft" && (id.path.contains("water_still") || id.path.contains("water_flow"))

        val defaultSss = if (specularSource == null && isFoliageSprite(id)) 0.40f else 0f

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
            if (maxEmission > 0) markEmissionMapped(images[1])
            else for (index in 0..<pixelCount) {
                val x = index % width
                val y = index / width
                images[1].setPixel(x, y, unmappedEmissionPixel(images[1].getPixel(x, y)))
            }
        } finally {
            normalSource?.close()
            specularSource?.close()
        }

        val mapped = maxEmission > 0
        val emission = ByteArray(frameWidth * frameHeight) { index ->
            val source = index % frameWidth + index / frameWidth * width
            val weight = if (mapped) pbrWeights[source] else 1f
            ((weight * (basePixels[source] ushr 24) / 255f * 127f).roundToInt() or
                if (mapped) 128 else 0).toByte()
        }

        val outputs = Array(2) { i ->
            val img = images[i]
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
            } else if (frameCount > 1 && nonInterpolatedAnim != null) {
                SpriteContents(
                    id,
                    FrameSize(frameWidth, frameHeight),
                    img,
                    Optional.of(nonInterpolatedAnim),
                    emptyList(),
                    Optional.empty(),
                )
            } else {
                SpriteContents(id, FrameSize(frameWidth, frameHeight), img)
            }
        }

        return TranslatedSprite(outputs[0], outputs[1], emission, nonInterpolatedAnim)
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
            fitCompanion(image, width, height, frameWidth, frameHeight, specular = suffix == "_s").also {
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

    internal fun fitCompanion(
        image: NativeImage,
        width: Int,
        height: Int,
        frameWidth: Int,
        frameHeight: Int,
        specular: Boolean,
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
                return downsampleBlocks(image, sheetScale, width, height, specular)
            }
            val frameScale = image.width / frameWidth
            if (
                image.width % frameWidth == 0 && frameScale > 1 && image.height == frameScale * frameHeight &&
                width % frameWidth == 0 && height % frameHeight == 0
            ) {
                val frame = downsampleBlocks(image, frameScale, frameWidth, frameHeight, specular)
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

    private fun downsampleBlocks(source: NativeImage, scale: Int, width: Int, height: Int, specular: Boolean): NativeImage {
        val output = NativeImage(width, height, true)
        for (y in 0..<height) for (x in 0..<width) {
            val pixels = IntArray(scale * scale) { source.getPixel(x * scale + it % scale, y * scale + it / scale) }
            output.setPixel(
                x,
                y,
                if (specular) downsampleSpecularPixel(pixels) else materialMipPixel(pixels, MaterialMip.NORMAL_AO),
            )
        }
        return output
    }

    private fun defaultSprite(id: Identifier, width: Int, height: Int): TranslatedSprite {
        fun image(pixel: Int) = NativeImage(width, height, true).also { output ->
            for (y in 0..<height) for (x in 0..<width) output.setPixel(x, y, pixel)
        }
        return TranslatedSprite(
            SpriteContents(id, FrameSize(width, height), image(argb(255, 128, 128, 255))),
            SpriteContents(id, FrameSize(width, height), image(argb(0, 255, 0, 10))),
            ByteArray(0),
        )
    }

    private fun usesDefaultMaterial(resources: ResourceManager, id: Identifier, base: TextureAtlasSprite): Boolean {
        if ((base.contents() as? SpriteContentsAccessor)?.`lumina$getOriginalImage`() == null) return false
        if (isFoliageSprite(id) || (id.namespace == "minecraft" &&
                (id.path.contains("water_still") || id.path.contains("water_flow")))) return false
        val converter = SpriteSource.TEXTURE_ID_CONVERTER
        val file = converter.idToFile(id)
        return try {
            companionResource(resources, file, converter.idToFile(id.withSuffix("_n"))) == null &&
                companionResource(resources, file, converter.idToFile(id.withSuffix("_s"))) == null
        } catch (_: Exception) {
            false
        }
    }

    private fun copyDefaultEmission(base: TextureAtlasSprite, image: NativeImage, destination: SparseAtlasTexels) {
        val x0 = (base.u0 * destination.width).roundToInt()
        val y0 = (base.v0 * destination.height).roundToInt()
        for (y in 0..<base.contents().height()) for (x in 0..<base.contents().width()) {
            destination[x0 + x, y0 + y] = ((image.getPixel(x, y) ushr 24) * 127 / 255f).roundToInt()
        }
    }

    private fun generateMaterialMips(contents: SpriteContents, maxLevel: Int, kind: MaterialMip) {
        val levels = arrayOfNulls<NativeImage>(maxLevel + 1)
        levels[0] = (contents as SpriteContentsAccessor).`lumina$getOriginalImage`()
        val id = contents.name()
        val water = kind == MaterialMip.NORMAL_AO && id.namespace == "minecraft" &&
            (id.path.contains("water_still") || id.path.contains("water_flow"))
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

    private fun materialPixel(
        sample: CanonicalMaterialSample,
        metalCode: Int,
        isWater: Boolean,
    ): Int {
        val transmissionOrSubsurface = if (isWater) 1.0f else sample.subsurface
        val packedExtra = (transmissionOrSubsurface.coerceIn(0f, 1f) * 63f).roundToInt() or
            if (isWater) 64 else 0
        return argb(
            packedExtra,
            byte(sample.linearRoughness),
            byte(sample.emissionStrength),
            metalCode.coerceIn(0, 255),
        )
    }

    internal fun isFoliageSprite(id: Identifier): Boolean {
        if (id.namespace != "minecraft") return false
        val path = id.path
        if (path.contains("grass_block")) return false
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

    private fun markEmissionMapped(image: NativeImage) {
        for (y in 0..<image.height) for (x in 0..<image.width) {
            image.setPixel(x, y, image.getPixel(x, y) or (128 shl 24))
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
