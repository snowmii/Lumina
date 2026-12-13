package me.snowmii.lumina.engine.material.atlas

import com.mojang.blaze3d.platform.NativeImage
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.Lumina
import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.material.ATLAS_EMISSION_AUTHORED
import me.snowmii.lumina.engine.material.ATLAS_EMISSION_MASKED
import me.snowmii.lumina.engine.material.ATLAS_EMISSION_VALUE_MASK
import me.snowmii.lumina.engine.material.Emission
import me.snowmii.lumina.engine.material.labpbr.DEFAULT_FALLBACK_RELIEF_DEPTH
import me.snowmii.lumina.engine.material.labpbr.EMISSION_AUTHORED_MAX
import me.snowmii.lumina.engine.material.labpbr.LabPbr13Adapter
import me.snowmii.lumina.engine.material.labpbr.MaterialMips
import me.snowmii.lumina.engine.material.labpbr.ReliefAnalysis
import me.snowmii.lumina.engine.material.labpbr.ReliefSprite
import me.snowmii.lumina.engine.material.labpbr.ReliefSpriteTable
import me.snowmii.lumina.engine.material.labpbr.analyzeReliefSurface
import me.snowmii.lumina.engine.material.labpbr.argb
import me.snowmii.lumina.engine.material.labpbr.calibratePackReliefDepth
import me.snowmii.lumina.engine.material.labpbr.centerWaterNormalFrames
import me.snowmii.lumina.engine.material.labpbr.downsampleSpecularPixel
import me.snowmii.lumina.engine.material.labpbr.emissionCounterparts
import me.snowmii.lumina.engine.material.labpbr.encodeEmissionByte
import me.snowmii.lumina.engine.material.labpbr.inferDiffEmissionMask
import me.snowmii.lumina.engine.material.labpbr.materialMipPixel
import me.snowmii.lumina.engine.material.labpbr.neutralizeTransparentTexels
import me.snowmii.lumina.engine.material.labpbr.unmappedEmissionPixel
import me.snowmii.lumina.engine.material.labpbr.withEmissionByte
import me.snowmii.lumina.engine.material.opacity.AtlasAlphaMask
import me.snowmii.lumina.engine.material.opacity.SparseAtlasTexels
import me.snowmii.lumina.mixin.accessor.DynamicTextureAtlasAccessor
import me.snowmii.lumina.mixin.accessor.SpriteContentsAccessor
import me.snowmii.lumina.mixin.accessor.TextureAtlasSpriteInvoker
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.Rgba8Patch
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
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

object PbrMaterialAtlases {
    private val logger = LoggerFactory.getLogger("lumina-pbr")
    private val materials = PbrAtlas(Lumina.id("textures/atlas/materials"))
    private val clearGlassId = Identifier.withDefaultNamespace("block/glass")
    @Volatile
    var clearGlassTranslucent: Boolean? = null
        private set

    private data class AnimatedBounds(val x0: Int, val y0: Int, val x1: Int, val y1: Int)

    private val generation = AtomicLong()
    @Volatile
    private var companionSpriteIds: Set<Identifier>? = null
    private val waterBounds = ArrayList<FloatArray>()
    private var animatedBounds = emptyList<AnimatedBounds>()
    @Volatile
    internal var reliefSprites: ReliefSpriteTable = ReliefSpriteTable.EMPTY
        private set
    @Volatile
    internal var reliefDepth: Float = DEFAULT_FALLBACK_RELIEF_DEPTH
        private set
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
    internal val atlasInfo: MaterialAtlasUniform? get() = materials.atlasInfo

    @JvmStatic
    fun reload(resources: ResourceManager, blocks: SpriteLoader.Preparations) {
        generation.incrementAndGet()
        if (VulkanContext.getCurrent() == null) {
            close()
            return
        }
        companionSpriteIds = indexCompanionSprites(resources)
        val emissionPixels = SparseAtlasTexels(blocks.width(), blocks.height(), 0)
        val regionKeys = blocks.regions().keys
        val authored = blocks.regions().mapNotNull { (id, baseSprite) ->
            if (usesDefaultMaterial(resources, id, baseSprite, regionKeys)) null else PbrSpriteFootprint(
                id, baseSprite.x, baseSprite.y, baseSprite.contents().width(), baseSprite.contents().height(),
                (baseSprite.u0 * blocks.width() - baseSprite.x).roundToInt(),
            )
        }
        val packing = PbrAtlasPacking.create(blocks.width(), blocks.height(), blocks.mipLevel(), authored)
        val scratch = TranslationScratch()
        var normalAnimated = 0
        var materialAnimated = 0
        val animated = LinkedHashSet<AnimatedBounds>()
        val reliefEntries = ArrayList<ReliefSprite>()
        val reliefDepths = ArrayList<Float>()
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
                val translated = runCatching { translateSprite(resources, id, baseSprite.contents(), scratch, regionKeys) }
                    .onFailure { logger.warn("Unable to translate PBR sprite {}; using unmaterialled defaults", id, it) }
                    .getOrElse { defaultSprite(id, baseSprite.contents().width(), baseSprite.contents().height()) }
                if (translated.relief.mode != TriangleRecord.RELIEF_MODE_NONE) {
                    val rx = (baseSprite.u0 * blocks.width()).roundToInt()
                    val ry = (baseSprite.v0 * blocks.height()).roundToInt()
                    reliefEntries.add(
                        ReliefSprite(rx, ry, baseSprite.contents().width(), baseSprite.contents().height(), translated.relief.mode),
                    )
                    if (translated.relief.authoredDepth > 0f) reliefDepths.add(translated.relief.authoredDepth)
                }
                translated.normalAo.use { normal ->
                    translated.material.use { material ->
                        copyEmission(translated, baseSprite, emissionPixels)
                        val padding = (baseSprite.u0 * blocks.width() - baseSprite.x).roundToInt()
                        val width = packing?.width ?: blocks.width()
                        val height = packing?.height ?: blocks.height()
                        val x = position?.x ?: baseSprite.x
                        val y = position?.y ?: baseSprite.y
                        val border = position?.padding ?: padding
                        val normalSprite =
                            TextureAtlasSpriteInvoker.`lumina$create`(materials.location(), normal, width, height, x, y, border)
                        val materialSprite = TextureAtlasSpriteInvoker.`lumina$create`(
                            materials.location(),
                            material,
                            width,
                            height,
                            x,
                            y,
                            border,
                        )
                        generateMaterialMips(normal, blocks.mipLevel(), MaterialMips.NORMAL_AO)
                        sprite(normalSprite, translated.animation, 0)
                        generateMaterialMips(material, blocks.mipLevel(), MaterialMips.LINEAR)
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
        reliefSprites = ReliefSpriteTable.of(blocks.width(), blocks.height(), reliefEntries)
        reliefDepth = calibratePackReliefDepth(reliefDepths)
        reloadRevision++
        Emission.setAtlas(emissionPixels)
        clearGlassTranslucent = hasTranslucentAlpha(blocks.regions()[clearGlassId])
        AtlasAlphaMask.current = AtlasAlphaMask.build(blocks)
        if (packing != null) {
            logger.info(
                "Packed {} authored PBR sprites into {}x{} (vanilla blocks {}x{})",
                authored.size, packing.width, packing.height, blocks.width(), blocks.height(),
            )
        }
        val uploadedSprites = packing?.positions?.size ?: blocks.regions().size
        val sharpCount = reliefEntries.count { it.mode == TriangleRecord.RELIEF_MODE_SHARP }
        val smoothCount = reliefEntries.size - sharpCount
        logger.info(
            "Translated {} block sprites into Lumina material atlases: normalAo ({} static, {} animated), material ({} static, {} animated), relief ({} sharp, {} smooth, depth {} m)",
            uploadedSprites,
            uploadedSprites - normalAnimated, normalAnimated,
            uploadedSprites - materialAnimated, materialAnimated,
            sharpCount, smoothCount, String.format("%.3f", reliefDepth),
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
        generation.incrementAndGet()
        companionSpriteIds = null
        materials.close()
        Emission.clearAtlas()
        animatedBounds = emptyList()
        reliefSprites = ReliefSpriteTable.EMPTY
        reliefDepth = DEFAULT_FALLBACK_RELIEF_DEPTH
        reloadRevision++
        clearGlassTranslucent = null
        AtlasAlphaMask.current = AtlasAlphaMask.EMPTY
        waterBounds.clear()
    }

    private fun hasTranslucentAlpha(sprite: TextureAtlasSprite?): Boolean {
        val image = (sprite?.contents() as? SpriteContentsAccessor)?.`lumina$getOriginalImage`() ?: return false
        for (y in 0..<sprite.contents().height()) for (x in 0..<sprite.contents().width()) {
            if ((image.getPixel(x, y) ushr 24) in 1..254) return true
        }
        return false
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
        knownSprites: Set<Identifier>,
    ): TranslatedSprite {
        val translated = translateImages(resources, id, base, scratch, knownSprites)
        val frameWidth = base.width()
        val frameHeight = base.height()
        val normalOut = buildSpriteContents(id, translated.normalAo, frameWidth, frameHeight, translated.animation)
        val materialOut = buildSpriteContents(id, translated.material, frameWidth, frameHeight, translated.animation)
        return TranslatedSprite(normalOut, materialOut, translated.emission, translated.animation, translated.relief)
    }

    private fun buildSpriteContents(
        id: Identifier,
        image: NativeImage,
        frameWidth: Int,
        frameHeight: Int,
        animation: AnimationMetadataSection?,
    ): SpriteContents {
        val frameCount = if (frameHeight > 0) image.height / frameHeight else 1
        if (frameCount <= 1) return SpriteContents(id, FrameSize(frameWidth, frameHeight), image)
        if (areAllFramesIdentical(image, frameWidth, frameHeight, frameCount)) {
            val staticImage = NativeImage(frameWidth, frameHeight, true)
            for (y in 0 until frameHeight) for (x in 0 until frameWidth) {
                staticImage.setPixel(x, y, image.getPixel(x, y))
            }
            image.close()
            return SpriteContents(id, FrameSize(frameWidth, frameHeight), staticImage)
        }
        return if (animation != null) {
            SpriteContents(id, FrameSize(frameWidth, frameHeight), image, Optional.of(animation), emptyList(), Optional.empty())
        } else {
            SpriteContents(id, FrameSize(frameWidth, frameHeight), image)
        }
    }

    private class TranslatedImages(
        val normalAo: NativeImage,
        val material: NativeImage,
        val emission: ByteArray,
        val animation: AnimationMetadataSection?,
        val relief: ReliefAnalysis,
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
        knownSprites: Set<Identifier>,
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

        val pbrWeights = scratch.emissionWeights
        val normalPixels = scratch.normal
        val materialPixels = scratch.material
        return withCompanions(resources, id, width, height, frameWidth, frameHeight) { normalSource, specularSource ->
            val maxEmission = translateTexels(
                id, width, pixelCount, normalSource, specularSource, basePixels, normalPixels, materialPixels, pbrWeights,
            )
            val authoredPbr = maxEmission > 0
            var masked = authoredPbr
            if (!authoredPbr) {
                val inferred =
                    inferUnlitDiffEmission(resources, id, basePixels, width, height, frameWidth, frameHeight, knownSprites)
                if (inferred != null) {
                    masked = true
                    for (index in 0..<pixelCount) {
                        val weight = inferred[index]
                        pbrWeights[index] = weight
                        materialPixels[index] = withEmissionByte(materialPixels[index], encodeEmissionByte(weight))
                    }
                } else {
                    for (index in 0..<pixelCount) {
                        materialPixels[index] = unmappedEmissionPixel(materialPixels[index])
                    }
                }
            }
            for (index in 0..<pixelCount) {
                normalImage.setPixel(index % width, index / width, normalPixels[index])
                materialImage.setPixel(index % width, index / width, materialPixels[index])
            }
            val flags = (if (masked) ATLAS_EMISSION_MASKED else 0) or (if (authoredPbr) ATLAS_EMISSION_AUTHORED else 0)
            val emission = ByteArray(frameWidth * frameHeight) { index ->
                val source = index % frameWidth + index / frameWidth * width
                val weight = if (masked) pbrWeights[source] else 1f
                ((weight * (basePixels[source] ushr 24) / 255f * ATLAS_EMISSION_VALUE_MASK).roundToInt() or flags).toByte()
            }
            val relief = if (normalSource != null && !isWaterSprite(id)) {
                analyzeReliefSurface(normalPixels, width, frameWidth, frameHeight)
            } else {
                ReliefAnalysis(TriangleRecord.RELIEF_MODE_NONE, 0f)
            }
            TranslatedImages(normalImage, materialImage, emission, nonInterpolatedAnim, relief)
        }
    }

    private inline fun <R> withCompanions(
        resources: ResourceManager, id: Identifier,
        width: Int, height: Int, frameWidth: Int, frameHeight: Int,
        translate: (normal: NativeImage?, specular: NativeImage?) -> R,
    ): R {
        val normal = loadCompanion(resources, id, "_n", width, height, frameWidth, frameHeight)
        val specular = loadCompanion(resources, id, "_s", width, height, frameWidth, frameHeight)
        try {
            return translate(normal, specular)
        } finally {
            normal?.close()
            specular?.close()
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
                if (it == null) logger.warn(
                    "Ignoring LabPBR texture {}: {}x{} does not fit {}x{}",
                    file,
                    imageWidth,
                    imageHeight,
                    width,
                    height,
                )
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
        return top.takeUnless { companion ->
            resources.getResourceStack(baseFile).any { it.sourcePackId() == companion.sourcePackId() }
        }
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
        val pixels = IntArray(scale * scale)
        for (y in 0..<height) for (x in 0..<width) {
            for (i in pixels.indices) pixels[i] = source.getPixel(x * scale + i % scale, y * scale + i / scale)
            output.setPixel(
                x,
                y,
                when (kind) {
                    CompanionKind.SPECULAR -> downsampleSpecularPixel(pixels)
                    CompanionKind.NORMAL_AO -> materialMipPixel(pixels, MaterialMips.NORMAL_AO)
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
    private val defaultMaterialPixel: Int = unmappedEmissionPixel(
        LabPbr13Adapter.packMaterialArgb(0, hasSpec = false, isWater = false, EMISSION_AUTHORED_MAX),
    )

    internal class FeatureMaterialImages(
        val width: Int,
        val height: Int,
        val normalAoClearArgb: Int,
        val materialClearArgb: Int,
        val normalAoPatches: List<Rgba8Patch>,
        val materialPatches: List<Rgba8Patch>,
    ) {
        fun normalAoPixel(index: Int): Int = samplePixel(normalAoPatches, normalAoClearArgb, index % width, index / width)

        fun materialPixel(index: Int): Int = samplePixel(materialPatches, materialClearArgb, index % width, index / width)

        private fun samplePixel(patches: List<Rgba8Patch>, clearArgb: Int, x: Int, y: Int): Int {
            for (i in patches.lastIndex downTo 0) {
                val patch = patches[i]
                if (x in patch.x..<patch.x + patch.width && y in patch.y..<patch.y + patch.height) {
                    val base = ((y - patch.y) * patch.width + (x - patch.x)) * Int.SIZE_BYTES
                    return argb(
                        patch.rgba[base + 3].toInt() and 0xFF,
                        patch.rgba[base].toInt() and 0xFF,
                        patch.rgba[base + 1].toInt() and 0xFF,
                        patch.rgba[base + 2].toInt() and 0xFF,
                    )
                }
            }
            return clearArgb
        }
    }

    private class FeatureSpriteSpec(
        val id: Identifier,
        val x: Int,
        val y: Int,
        val frameWidth: Int,
        val frameHeight: Int,
    )

    private class FeatureMaterialRequest(
        val width: Int,
        val height: Int,
        val sprites: List<FeatureSpriteSpec>,
    )

    internal fun prepareFeatureMaterialTask(
        resources: ResourceManager, location: Identifier, texture: AbstractTexture,
    ): (() -> FeatureMaterialImages?)? {
        val view = texture.textureView
        val width = view.getWidth(0)
        val height = view.getHeight(0)
        val request = captureFeatureRequest(resources, location, texture, width, height) ?: return null
        val epoch = generation.get()
        return { translateFeatureRequest(resources, request, epoch) }
    }

    internal fun translateFeatureMaterials(
        resources: ResourceManager, location: Identifier, texture: AbstractTexture,
    ): FeatureMaterialImages? = prepareFeatureMaterialTask(resources, location, texture)?.invoke()

    private fun captureFeatureRequest(
        resources: ResourceManager, location: Identifier, texture: AbstractTexture, width: Int, height: Int,
    ): FeatureMaterialRequest? {
        if (width <= 0 || height <= 0) return null
        val sprites = if (texture is TextureAtlas) {
            val matching = ArrayList<FeatureSpriteSpec>()
            for (sprite in (texture as DynamicTextureAtlasAccessor).`lumina$getSprites`()) {
                val id = sprite.contents().name()
                if (!mayHaveCompanion(resources, id)) continue
                matching.add(
                    FeatureSpriteSpec(
                        id,
                        (sprite.u0 * width).roundToInt(),
                        (sprite.v0 * height).roundToInt(),
                        sprite.contents().width(),
                        sprite.contents().height(),
                    ),
                )
            }
            matching
        } else {
            val converter = SpriteSource.TEXTURE_ID_CONVERTER
            if (!converter.matches(location)) return null
            val id = converter.fileToId(location)
            if (!mayHaveCompanion(resources, id)) return null
            listOf(FeatureSpriteSpec(id, 0, 0, width, height))
        }
        if (sprites.isEmpty()) return null
        return FeatureMaterialRequest(width, height, sprites)
    }

    private fun translateFeatureRequest(
        resources: ResourceManager, request: FeatureMaterialRequest, expectedEpoch: Long,
    ): FeatureMaterialImages? {
        val normalPatches = ArrayList<Rgba8Patch>(request.sprites.size)
        val materialPatches = ArrayList<Rgba8Patch>(request.sprites.size)
        val scratch = TranslationScratch()
        for (spec in request.sprites) {
            if (generation.get() != expectedEpoch) return null
            translateFeaturePatch(resources, spec, request.width, request.height, scratch)?.let { (normal, material) ->
                normalPatches.add(normal)
                materialPatches.add(material)
            }
        }
        if (normalPatches.isEmpty() || generation.get() != expectedEpoch) return null
        return FeatureMaterialImages(
            request.width, request.height, DEFAULT_NORMAL_AO, defaultMaterialPixel, normalPatches, materialPatches,
        )
    }

    private fun translateFeaturePatch(
        resources: ResourceManager,
        spec: FeatureSpriteSpec,
        atlasWidth: Int,
        atlasHeight: Int,
        scratch: TranslationScratch,
    ): Pair<Rgba8Patch, Rgba8Patch>? {
        val baseFile = SpriteSource.TEXTURE_ID_CONVERTER.idToFile(spec.id)
        val baseImage = runCatching {
            resources.getResource(baseFile).orElse(null)?.open()?.use(NativeImage::read)
        }.getOrNull()
        val width = baseImage?.width ?: spec.frameWidth
        val height = baseImage?.height ?: spec.frameHeight
        val frameWidth = if (spec.frameWidth > 0) spec.frameWidth.coerceAtMost(width) else width
        val frameHeight = if (spec.frameHeight > 0) spec.frameHeight.coerceAtMost(height) else height
        val xStart = maxOf(0, spec.x)
        val xEnd = minOf(atlasWidth, spec.x + frameWidth)
        val yStart = maxOf(0, spec.y)
        val yEnd = minOf(atlasHeight, spec.y + frameHeight)
        val framePixels = frameWidth * frameHeight
        if (framePixels <= 0 || xStart >= xEnd || yStart >= yEnd) {
            baseImage?.close()
            return null
        }
        try {
            return withCompanions(resources, spec.id, width, height, frameWidth, frameHeight) { normalSource, specularSource ->
                if (normalSource == null && specularSource == null) return@withCompanions null
                scratch.ensureCapacity(framePixels)
                val basePixels = scratch.base
                if (baseImage != null) {
                    for (i in 0..<framePixels) basePixels[i] = baseImage.getPixel(i % frameWidth, i / frameWidth)
                } else {
                    basePixels.fill(-1, 0, framePixels)
                }
                val normalOut = scratch.normal
                val materialOut = scratch.material
                val maxEmission = translateTexels(
                    spec.id, frameWidth, framePixels, normalSource, specularSource, basePixels, normalOut, materialOut, null,
                )
                if (maxEmission == 0) {
                    for (index in 0..<framePixels) materialOut[index] = unmappedEmissionPixel(materialOut[index])
                }
                val outW = xEnd - xStart
                val outH = yEnd - yStart
                val normalRgba = packArgbRegionToRgba(normalOut, frameWidth, xStart - spec.x, yStart - spec.y, outW, outH)
                val materialRgba = packArgbRegionToRgba(materialOut, frameWidth, xStart - spec.x, yStart - spec.y, outW, outH)
                Rgba8Patch(xStart, yStart, outW, outH, normalRgba) to Rgba8Patch(xStart, yStart, outW, outH, materialRgba)
            }
        } catch (failure: Throwable) {
            logger.warn("Unable to translate PBR texture {}; using defaults", spec.id, failure)
            return null
        } finally {
            baseImage?.close()
        }
    }

    private fun packArgbRegionToRgba(
        pixels: IntArray, stride: Int, srcX: Int, srcY: Int, width: Int, height: Int,
    ): ByteArray {
        val rgba = ByteArray(width * height * Int.SIZE_BYTES)
        var out = 0
        for (y in 0..<height) {
            val row = (srcY + y) * stride + srcX
            for (x in 0..<width) {
                val pixel = pixels[row + x]
                rgba[out++] = (pixel ushr 16).toByte()
                rgba[out++] = (pixel ushr 8).toByte()
                rgba[out++] = pixel.toByte()
                rgba[out++] = (pixel ushr 24).toByte()
            }
        }
        return rgba
    }

    private fun translateTexels(
        id: Identifier,
        width: Int,
        pixelCount: Int,
        normalSource: NativeImage?,
        specularSource: NativeImage?,
        basePixels: IntArray,
        normalOut: IntArray,
        materialOut: IntArray,
        pbrWeights: FloatArray?,
    ): Int {
        val isWater = isWaterSprite(id)
        var maxEmission = 0
        for (index in 0..<pixelCount) {
            val x = index % width
            val y = index / width
            normalOut[index] = if (normalSource != null) {
                LabPbr13Adapter.packNormalAoArgb(normalSource.getPixel(x, y))
            } else {
                DEFAULT_NORMAL_AO
            }
            val specArgb = if (specularSource != null) specularSource.getPixel(x, y) else 0
            val mat = LabPbr13Adapter.packMaterialArgb(
                specArgb, specularSource != null, isWater, EMISSION_AUTHORED_MAX,
            )
            materialOut[index] = mat
            val emissionByte = mat shr 8 and 255
            if (emissionByte > maxEmission) maxEmission = emissionByte
            if (pbrWeights != null) {
                pbrWeights[index] = if (specularSource != null) LabPbr13Adapter.emissionStrength(specArgb ushr 24) else 0f
            }
        }
        neutralizeTransparentTexels(normalOut, materialOut, basePixels, pixelCount)
        return maxEmission
    }

    private fun indexCompanionSprites(resources: ResourceManager): Set<Identifier> {
        val converter = SpriteSource.TEXTURE_ID_CONVERTER
        val indexed = HashSet<Identifier>()
        for (file in resources.listResources("textures") { it.path.endsWith("_n.png") || it.path.endsWith("_s.png") }.keys) {
            if (!converter.matches(file)) continue
            val id = converter.fileToId(file)
            val path = id.path
            if (path.endsWith("_n") || path.endsWith("_s")) {
                indexed.add(Identifier.fromNamespaceAndPath(id.namespace, path.dropLast(2)))
            }
        }
        return indexed
    }

    private fun mayHaveCompanion(resources: ResourceManager, id: Identifier): Boolean =
        companionSpriteIds?.let { id in it } ?: hasCompanion(resources, id)

    private val WATER_STILL_SPRITE = Identifier.withDefaultNamespace("block/water_still")
    private val WATER_FLOW_SPRITE = Identifier.withDefaultNamespace("block/water_flow")
    private val WATER_OVERLAY_SPRITE = Identifier.withDefaultNamespace("block/water_overlay")

    private fun isWaterSprite(id: Identifier): Boolean =
        id == WATER_STILL_SPRITE ||
            id == WATER_FLOW_SPRITE || id == WATER_OVERLAY_SPRITE

    private fun inferUnlitDiffEmission(
        resources: ResourceManager,
        id: Identifier,
        basePixels: IntArray,
        width: Int,
        height: Int,
        frameWidth: Int,
        frameHeight: Int,
        knownSprites: Set<Identifier>,
    ): FloatArray? {
        val converter = SpriteSource.TEXTURE_ID_CONVERTER
        val baseFile = converter.idToFile(id)
        for (counterpart in emissionCounterparts(id.path)) {
            val counterpartId = Identifier.fromNamespaceAndPath(id.namespace, counterpart.path)
            if (counterpartId !in knownSprites) continue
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

    private fun usesDefaultMaterial(
        resources: ResourceManager,
        id: Identifier,
        base: TextureAtlasSprite,
        knownSprites: Set<Identifier>,
    ): Boolean {
        if ((base.contents() as? SpriteContentsAccessor)?.`lumina$getOriginalImage`() == null) return false
        if (isWaterSprite(id)) return false
        return !(mayHaveCompanion(resources, id) && hasCompanion(resources, id)) && !hasEmissionCounterpart(
            resources,
            id,
            knownSprites,
        )
    }

    private fun hasEmissionCounterpart(resources: ResourceManager, id: Identifier, knownSprites: Set<Identifier>): Boolean =
        emissionCounterparts(id.path).any {
            val counterpartId = Identifier.fromNamespaceAndPath(id.namespace, it.path)
            counterpartId in knownSprites && hasResource(resources, id, counterpartId)
        }

    private fun hasCompanion(resources: ResourceManager, id: Identifier): Boolean =
        hasResource(resources, id, id.withSuffix("_n")) || hasResource(resources, id, id.withSuffix("_s"))

    private fun hasResource(resources: ResourceManager, base: Identifier, other: Identifier): Boolean {
        val converter = SpriteSource.TEXTURE_ID_CONVERTER
        return try {
            companionResource(resources, converter.idToFile(base), converter.idToFile(other)) != null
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

    private fun generateMaterialMips(contents: SpriteContents, maxLevel: Int, kind: MaterialMips) {
        val levels = arrayOfNulls<NativeImage>(maxLevel + 1)
        levels[0] = (contents as SpriteContentsAccessor).`lumina$getOriginalImage`()
        val id = contents.name()
        val water = kind == MaterialMips.NORMAL_AO && isWaterSprite(id)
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

    private data class TranslatedSprite(
        val normalAo: SpriteContents,
        val material: SpriteContents,
        val emission: ByteArray,
        val animation: AnimationMetadataSection? = null,
        val relief: ReliefAnalysis = ReliefAnalysis(TriangleRecord.RELIEF_MODE_NONE, 0f),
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
}
