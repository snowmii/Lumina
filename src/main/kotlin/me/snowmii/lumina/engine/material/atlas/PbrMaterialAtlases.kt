package me.snowmii.lumina.engine.material.atlas

import com.mojang.blaze3d.platform.NativeImage
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.Lumina
import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.material.ATLAS_EMISSION_AUTHORED
import me.snowmii.lumina.engine.material.ATLAS_EMISSION_LIT
import me.snowmii.lumina.engine.material.ATLAS_EMISSION_MASKED
import me.snowmii.lumina.engine.material.Emission
import me.snowmii.lumina.engine.material.EmissionTexels
import me.snowmii.lumina.engine.material.GLOW_SHIFT
import me.snowmii.lumina.engine.material.glowTexel
import me.snowmii.lumina.engine.material.labpbr.DEFAULT_FALLBACK_RELIEF_DEPTH
import me.snowmii.lumina.engine.material.labpbr.EMISSION_AUTHORED_MAX
import me.snowmii.lumina.engine.material.labpbr.EmissionInferenceScratch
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
import me.snowmii.lumina.engine.material.labpbr.encodeEmissionByte
import me.snowmii.lumina.engine.material.labpbr.inferEmissionWeights
import me.snowmii.lumina.engine.material.labpbr.materialMipPixel
import me.snowmii.lumina.engine.material.labpbr.neutralizeTransparentTexels
import me.snowmii.lumina.engine.material.labpbr.unmappedEmissionPixel
import me.snowmii.lumina.engine.material.labpbr.withEmissionByte
import me.snowmii.lumina.engine.material.opacity.AtlasAlphaMask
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
import java.io.IOException
import java.util.*
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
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
    @Volatile
    private var companionFileIds: Set<Identifier>? = null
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
        val startNs = System.nanoTime()
        generation.incrementAndGet()
        if (VulkanContext.getCurrent() == null) {
            close()
            return
        }
        val indexed = indexCompanionSprites(resources)
        companionSpriteIds = indexed.baseIds
        companionFileIds = indexed.fileIds
        val emissionPixels = EmissionTexels(blocks.width(), blocks.height())
        val footprints = blocks.regions().map { (id, baseSprite) ->
            PbrSpriteFootprint(
                id, baseSprite.x, baseSprite.y, baseSprite.contents().width(), baseSprite.contents().height(),
                (baseSprite.u0 * blocks.width() - baseSprite.x).roundToInt(),
            )
        }
        val packing = PbrAtlasPacking.create(blocks.width(), blocks.height(), blocks.mipLevel(), footprints)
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

        val entries = blocks.regions().entries.toList()
        val maxMip = blocks.mipLevel()
        val atlasWidth = packing?.width ?: blocks.width()
        val atlasHeight = packing?.height ?: blocks.height()

        materials.upload(blocks, packing) {
            translateSpritesInParallel(resources, entries, maxMip) { id, baseSprite, translated ->
                if (baseSprite.isAnimated) addAnimated(baseSprite)
                if (isWaterSprite(id)) {
                    waterBounds.add(floatArrayOf(baseSprite.u0, baseSprite.v0, baseSprite.u1, baseSprite.v1))
                }
                val position = packing?.positions?.get(id)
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
                        val x = position?.x ?: baseSprite.x
                        val y = position?.y ?: baseSprite.y
                        val border = position?.padding ?: padding
                        val normalSprite =
                            TextureAtlasSpriteInvoker.`lumina$create`(materials.location(), normal, atlasWidth, atlasHeight, x, y, border)
                        val materialSprite = TextureAtlasSpriteInvoker.`lumina$create`(
                            materials.location(),
                            material,
                            atlasWidth,
                            atlasHeight,
                            x,
                            y,
                            border,
                        )
                        sprite(normalSprite, translated.animation, 0)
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
                "Packed {} block sprites into {}x{} (vanilla blocks {}x{})",
                footprints.size, packing.width, packing.height, blocks.width(), blocks.height(),
            )
        } else {
            logger.warn("Could not pack {} block sprites; material atlases use the {}x{} block atlas layout",
                footprints.size, blocks.width(), blocks.height())
        }
        val uploadedSprites = packing?.positions?.size ?: blocks.regions().size
        val sharpCount = reliefEntries.count { it.mode == TriangleRecord.RELIEF_MODE_SHARP }
        val smoothCount = reliefEntries.size - sharpCount
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        logger.info(
            "Translated {} block sprites into Lumina material atlases in {} ms: normalAo ({} static, {} animated), material ({} static, {} animated), relief ({} sharp, {} smooth, depth {} m)",
            uploadedSprites,
            elapsedMs,
            uploadedSprites - normalAnimated, normalAnimated,
            uploadedSprites - materialAnimated, materialAnimated,
            sharpCount, smoothCount, String.format("%.3f", reliefDepth),
        )
    }

    private class PreparedSprite(
        val id: Identifier,
        val baseSprite: TextureAtlasSprite,
        val translated: TranslatedSprite,
    )

    private fun translateSpritesInParallel(
        resources: ResourceManager,
        entries: List<Map.Entry<Identifier, TextureAtlasSprite>>,
        maxMip: Int,
        consume: (Identifier, TextureAtlasSprite, TranslatedSprite) -> Unit,
    ) {
        if (entries.isEmpty()) return
        val workerCount = (Runtime.getRuntime().availableProcessors() - 1).coerceIn(2, 16).coerceAtMost(entries.size)
        val queue = ArrayBlockingQueue<PreparedSprite>(workerCount * 2)
        val nextIndex = AtomicInteger(0)
        val cancelled = AtomicBoolean(false)
        val workerFailure = AtomicReference<Throwable?>(null)
        val workers = Array(workerCount) { idx ->
            Thread({
                val scratch = TranslationScratch()
                val mipScratch = IntArray(4)
                try {
                    while (!cancelled.get()) {
                        val i = nextIndex.getAndIncrement()
                        if (i >= entries.size) break
                        val (id, baseSprite) = entries[i]
                        val translated = runCatching {
                            translateSprite(resources, id, baseSprite.contents(), scratch).also {
                                generateMaterialMips(it.normalAo, maxMip, MaterialMips.NORMAL_AO, mipScratch)
                                generateMaterialMips(it.material, maxMip, MaterialMips.LINEAR, mipScratch)
                            }
                        }.onFailure {
                            logger.warn("Unable to translate PBR sprite {}; using unmaterialled defaults", id, it)
                        }.getOrElse {
                            defaultSprite(id, baseSprite.contents().width(), baseSprite.contents().height()).also {
                                generateMaterialMips(it.normalAo, maxMip, MaterialMips.NORMAL_AO, mipScratch)
                                generateMaterialMips(it.material, maxMip, MaterialMips.LINEAR, mipScratch)
                            }
                        }
                        val item = PreparedSprite(id, baseSprite, translated)
                        while (!cancelled.get()) {
                            if (queue.offer(item, 50, java.util.concurrent.TimeUnit.MILLISECONDS)) break
                        }
                        if (cancelled.get()) {
                            translated.normalAo.close()
                            translated.material.close()
                        }
                    }
                } catch (t: Throwable) {
                    workerFailure.compareAndSet(null, t)
                    cancelled.set(true)
                }
            }, "lumina-pbr-worker-$idx").apply {
                isDaemon = true
                start()
            }
        }
        try {
            var remaining = entries.size
            while (remaining > 0) {
                workerFailure.get()?.let { throw it }
                val item = queue.poll(50, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                consume(item.id, item.baseSprite, item.translated)
                remaining--
            }
        } catch (t: Throwable) {
            cancelled.set(true)
            throw t
        } finally {
            cancelled.set(true)
            while (true) {
                val leftover = queue.poll() ?: break
                leftover.translated.normalAo.close()
                leftover.translated.material.close()
            }
            for (worker in workers) {
                worker.join()
            }
            while (true) {
                val leftover = queue.poll() ?: break
                leftover.translated.normalAo.close()
                leftover.translated.material.close()
            }
        }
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
        companionFileIds = null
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
    ): TranslatedSprite {
        val translated = translateImages(resources, id, base, scratch)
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
        val emission: IntArray,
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
            normalImage = NativeImage(width, height, false)
        } else {
            val resource = resources.getResource(SpriteSource.TEXTURE_ID_CONVERTER.idToFile(id)).orElse(null)
            val img = resource?.let { readImage(it, id) } ?: NativeImage(frameWidth, frameHeight, true)
            width = img.width
            height = img.height
            normalImage = img
        }
        val pixelCount = width * height
        scratch.ensureCapacity(pixelCount)
        val basePixels = scratch.base
        val baseImage = original ?: normalImage
        var baseIdx = 0
        for (y in 0..<height) for (x in 0..<width) basePixels[baseIdx++] = baseImage.getPixel(x, y)

        val materialImage = NativeImage(width, height, false)

        val animMetadata = if (height > frameHeight) {
            resources.getResource(SpriteSource.TEXTURE_ID_CONVERTER.idToFile(id)).orElse(null)
                ?.metadata()?.getSection(AnimationMetadataSection.TYPE)?.orElse(null)
        } else {
            null
        }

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
            if (!authoredPbr) {
                inferEmissionWeights(basePixels, pbrWeights, pixelCount, scratch.inference)
                for (index in 0..<pixelCount) {
                    materialPixels[index] = withEmissionByte(materialPixels[index], encodeEmissionByte(pbrWeights[index]))
                }
            }
            var outIdx = 0
            for (y in 0..<height) {
                for (x in 0..<width) {
                    normalImage.setPixel(x, y, normalPixels[outIdx])
                    materialImage.setPixel(x, y, materialPixels[outIdx])
                    outIdx++
                }
            }
            val flags = ATLAS_EMISSION_MASKED or (if (authoredPbr) ATLAS_EMISSION_AUTHORED else 0)
            val emission = IntArray(frameWidth * frameHeight)
            var emIdx = 0
            for (y in 0..<frameHeight) {
                val rowBase = y * width
                for (x in 0..<frameWidth) {
                    val source = rowBase + x
                    val weight = pbrWeights[source]
                    val lit = if (weight > 0f && (basePixels[source] ushr 24) > 0) ATLAS_EMISSION_LIT else 0
                    emission[emIdx++] = (flags or lit) or (glowTexel(basePixels[source], weight) shl GLOW_SHIFT)
                }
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
        val companionId = id.withSuffix(suffix)
        val indexedFiles = companionFileIds
        if (indexedFiles != null && companionId !in indexedFiles) return null
        val baseFile = SpriteSource.TEXTURE_ID_CONVERTER.idToFile(id)
        val file = SpriteSource.TEXTURE_ID_CONVERTER.idToFile(companionId)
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

    private fun readImage(resource: Resource, id: Identifier): NativeImage? = try {
        resource.open().use(NativeImage::read)
    } catch (failure: IOException) {
        logger.warn("Ignoring unreadable texture {}: {}", id, failure.toString())
        null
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
            IntArray(0),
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
        val baseImage = resources.getResource(baseFile).orElse(null)?.let { readImage(it, baseFile) }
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

    private class CompanionIndex(val baseIds: Set<Identifier>, val fileIds: Set<Identifier>)

    private fun indexCompanionSprites(resources: ResourceManager): CompanionIndex {
        val converter = SpriteSource.TEXTURE_ID_CONVERTER
        val baseIds = HashSet<Identifier>()
        val fileIds = HashSet<Identifier>()
        for (file in resources.listResources("textures") { it.path.endsWith("_n.png") || it.path.endsWith("_s.png") }.keys) {
            if (!converter.matches(file)) continue
            val id = converter.fileToId(file)
            val path = id.path
            if (path.endsWith("_n") || path.endsWith("_s")) {
                fileIds.add(id)
                baseIds.add(Identifier.fromNamespaceAndPath(id.namespace, path.dropLast(2)))
            }
        }
        return CompanionIndex(baseIds, fileIds)
    }

    private fun mayHaveCompanion(resources: ResourceManager, id: Identifier): Boolean =
        companionSpriteIds?.let { id in it } ?: hasCompanion(resources, id)

    private val WATER_STILL_SPRITE = Identifier.withDefaultNamespace("block/water_still")
    private val WATER_FLOW_SPRITE = Identifier.withDefaultNamespace("block/water_flow")
    private val WATER_OVERLAY_SPRITE = Identifier.withDefaultNamespace("block/water_overlay")

    private fun isWaterSprite(id: Identifier): Boolean =
        id == WATER_STILL_SPRITE ||
            id == WATER_FLOW_SPRITE || id == WATER_OVERLAY_SPRITE




    private fun hasCompanion(resources: ResourceManager, id: Identifier): Boolean =
        hasResource(resources, id, id.withSuffix("_n")) || hasResource(resources, id, id.withSuffix("_s"))

    private fun hasResource(resources: ResourceManager, base: Identifier, other: Identifier): Boolean {
        val converter = SpriteSource.TEXTURE_ID_CONVERTER
        return companionResource(resources, converter.idToFile(base), converter.idToFile(other)) != null
    }


    private fun generateMaterialMips(
        contents: SpriteContents,
        maxLevel: Int,
        kind: MaterialMips,
        pixels: IntArray = IntArray(4),
    ) {
        val levels = arrayOfNulls<NativeImage>(maxLevel + 1)
        levels[0] = (contents as SpriteContentsAccessor).`lumina$getOriginalImage`()
        val id = contents.name()
        val water = kind == MaterialMips.NORMAL_AO && isWaterSprite(id)
        if (water) centerWaterNormalFrames(requireNotNull(levels[0]), contents.width(), contents.height())
        try {
            for (level in 1..maxLevel) {
                val source = requireNotNull(levels[level - 1])
                val outW = source.width shr 1
                val outH = source.height shr 1
                val output = NativeImage(outW, outH, false)
                levels[level] = output
                for (y in 0..<outH) {
                    val sy = y shl 1
                    for (x in 0..<outW) {
                        val sx = x shl 1
                        pixels[0] = source.getPixel(sx, sy)
                        pixels[1] = source.getPixel(sx + 1, sy)
                        pixels[2] = source.getPixel(sx, sy + 1)
                        pixels[3] = source.getPixel(sx + 1, sy + 1)
                        output.setPixel(x, y, materialMipPixel(pixels, kind))
                    }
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
        destination: EmissionTexels,
    ) {
        if (translated.emission.isEmpty()) return
        val frameWidth = base.contents().width()
        val frameHeight = base.contents().height()
        val x0 = (base.u0 * destination.width).roundToInt()
        val y0 = (base.v0 * destination.height).roundToInt()
        for (y in 0..<frameHeight) for (x in 0..<frameWidth) {
            val texel = translated.emission[x + y * frameWidth]
            destination.emission[x0 + x, y0 + y] = texel and 0xFF
            destination.glow[x0 + x, y0 + y] = texel ushr GLOW_SHIFT
        }
    }

    private data class TranslatedSprite(
        val normalAo: SpriteContents,
        val material: SpriteContents,
        val emission: IntArray,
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
        val inference = EmissionInferenceScratch()

        fun ensureCapacity(pixelCount: Int) {
            if (base.size >= pixelCount) return
            normal = IntArray(pixelCount)
            material = IntArray(pixelCount)
            emissionWeights = FloatArray(pixelCount)
            base = IntArray(pixelCount)
        }
    }
}
