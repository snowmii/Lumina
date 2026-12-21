package me.snowmii.lumina.materials

import com.mojang.blaze3d.platform.NativeImage
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.mixin.accessor.DynamicTextureAtlasAccessor
import me.snowmii.lumina.mixin.accessor.SpriteContentsAccessor
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.GpuImage
import me.snowmii.lumina.vk.commands.Rgba8Patch
import net.minecraft.client.renderer.texture.AbstractTexture
import net.minecraft.client.renderer.texture.SpriteLoader
import net.minecraft.client.renderer.texture.TextureAtlas
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import net.minecraft.client.renderer.texture.atlas.SpriteSource
import net.minecraft.client.resources.metadata.animation.AnimationMetadataSection
import net.minecraft.resources.Identifier
import net.minecraft.server.packs.resources.Resource
import net.minecraft.server.packs.resources.ResourceManager
import org.slf4j.LoggerFactory
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

object BlockAtlasIngest {
    private val logger = LoggerFactory.getLogger("lumina-pbr")
    private val atlas = PbrAtlas()
    private val clearGlassId = Identifier.withDefaultNamespace("block/glass")
    private val waterStillId = Identifier.withDefaultNamespace("block/water_still")
    private val waterFlowId = Identifier.withDefaultNamespace("block/water_flow")
    private val waterOverlayId = Identifier.withDefaultNamespace("block/water_overlay")

    @Volatile
    var clearGlassTranslucent: Boolean? = null
        private set

    private data class AnimatedBounds(val x0: Int, val y0: Int, val x1: Int, val y1: Int)

    private val generation = AtomicLong()
    @Volatile
    private var companionSpriteIds: Set<Identifier>? = null
    @Volatile
    private var companionFileIds: Set<Identifier>? = null
    private var animatedBounds = emptyList<AnimatedBounds>()
    @Volatile
    var reliefSprites: ReliefSpriteTable = ReliefSpriteTable.EMPTY
        private set
    @Volatile
    var reliefDepth: Float = DEFAULT_FALLBACK_RELIEF_DEPTH
        private set
    var animationTick = 0L
        private set
    var reloadRevision = 0L
        private set

    private var stagedReload: StagedReload? = null

    internal fun animatesPixels(x: Int, y: Int, width: Int, height: Int): Boolean =
        animatedBounds.any { b -> b.x0 < x + width && x < b.x1 && b.y0 < y + height && y < b.y1 }

    internal val isUploaded: Boolean get() = atlas.textureView != null && atlas.lookupView != null

    val textureView: GpuTextureView?
        get() {
            flushStagedUploadIfNeeded()
            return atlas.textureView
        }
    internal val lookupView: GpuTextureView?
        get() {
            flushStagedUploadIfNeeded()
            return atlas.lookupView
        }
    internal val atlasInfo: MaterialAtlasUniform?
        get() {
            flushStagedUploadIfNeeded()
            return atlas.atlasInfo
        }
    val emissionPyramid: GpuImage? get() = atlas.emissionPyramid
    fun emissionRegion(id: Identifier): EmissionRegion? = atlas.emissionRegion(id)

    fun reload(resources: ResourceManager, blocks: SpriteLoader.Preparations, waitForRenderPearl: () -> Unit) {
        val startNs = System.nanoTime()
        generation.incrementAndGet()
        if (VulkanContext.getCurrent() == null) {
            close()
            return
        }
        val indexed = indexCompanionSprites(resources)
        companionSpriteIds = indexed.baseIds
        companionFileIds = indexed.fileIds
        val atlasW = blocks.width()
        val atlasH = blocks.height()
        val maxMip = blocks.mipLevel()
        val alphaTexels = SparseAtlasTexels(atlasW, atlasH, AtlasAlphaMask.DYNAMIC_ALPHA)
        val emissionPixels = EmissionTexels(atlasW, atlasH)
        val entries = blocks.regions().entries.toList()
        val scratchLocal = ThreadLocal.withInitial(::TranslationScratch)
        val mipLocal = ThreadLocal.withInitial { IntArray(4) }
        val results = entries.parallelStream().map { (id, baseSprite) ->
            runCatching {
                ingestSprite(resources, id, baseSprite, maxMip, atlasW, atlasH, scratchLocal.get(), mipLocal.get())
            }.getOrElse {
                logger.warn("Unable to ingest sprite {}; leaving unmapped", id, it)
                val fw = baseSprite.contents().width()
                val fh = baseSprite.contents().height()
                ScanResult(
                    id, baseSprite, ShortArray(fw * fh) { AtlasAlphaMask.DYNAMIC_ALPHA.toShort() },
                    false, null, ReliefAnalysis.NONE, null, null,
                )
            }
        }.toList()

        val animated = LinkedHashSet<AnimatedBounds>()
        val reliefEntries = ArrayList<ReliefSprite>()
        val reliefDepths = ArrayList<Float>()
        val footprints = ArrayList<PbrSpriteFootprint>()
        val pbrSprites = ArrayList<PreparedPbrSprite>()
        val authoredEmissions = ArrayList<PreparedEmissionSprite>()
        val pending = HashMap<Identifier, PendingVanillaSprite>()
        var glassTranslucent: Boolean? = null

        fun addAnimated(sprite: TextureAtlasSprite) {
            val x0 = (sprite.u0 * atlasW).roundToInt()
            val y0 = (sprite.v0 * atlasH).roundToInt()
            animated.add(AnimatedBounds(x0, y0, x0 + sprite.contents().width(), y0 + sprite.contents().height()))
        }

        for (result in results) {
            val sprite = result.baseSprite
            val id = result.id
            if (sprite.isAnimated) addAnimated(sprite)
            if (id == clearGlassId) glassTranslucent = result.translucentAlpha
            val ax0 = (sprite.u0 * atlasW).roundToInt()
            val ay0 = (sprite.v0 * atlasH).roundToInt()
            val fw = sprite.contents().width()
            val fh = sprite.contents().height()
            var aIdx = 0
            for (y in 0..<fh) {
                val ty = ay0 + y
                for (x in 0..<fw) alphaTexels[ax0 + x, ty] = result.alpha[aIdx++].toInt() and 0xFFFF
            }
            if (result.authoredEmission != null) {
                copyEmissionToTexels(result.authoredEmission, ax0, ay0, emissionPixels)
                authoredEmissions.add(result.authoredEmission)
            } else if (result.pendingVanilla != null) {
                pending[id] = result.pendingVanilla
            }
            if (result.pbr != null) {
                val padding = (sprite.u0 * atlasW - sprite.x).roundToInt()
                val pbrIndex = pbrSprites.size
                footprints.add(PbrSpriteFootprint(id, sprite.x, sprite.y, fw, fh, padding))
                pbrSprites.add(result.pbr)
                result.pendingVanilla?.pbrIndex = pbrIndex
                if (result.relief.mode != RELIEF_NONE) {
                    reliefEntries.add(ReliefSprite(ax0, ay0, fw, fh, result.relief.mode))
                    if (result.relief.authoredDepth > 0f) reliefDepths.add(result.relief.authoredDepth)
                }
                if (result.pbr.animation != null) addAnimated(sprite)
            }
        }

        animatedBounds = animated.toList()
        reliefSprites = ReliefSpriteTable.of(atlasW, atlasH, reliefEntries)
        reliefDepth = calibratePackReliefDepth(reliefDepths)
        Emission.setAtlas(emissionPixels)
        clearGlassTranslucent = glassTranslucent
        AtlasAlphaMask.current = AtlasAlphaMask(alphaTexels)
        stagedReload = StagedReload(
            spriteCount = entries.size,
            atlasW = atlasW,
            atlasH = atlasH,
            maxMip = maxMip,
            pbrSprites = pbrSprites,
            footprints = footprints,
            authoredEmissions = authoredEmissions,
            emissionPixels = emissionPixels,
            pendingVanilla = pending,
            reliefCount = reliefEntries.size,
            scanElapsedMs = (System.nanoTime() - startNs) / 1_000_000L,
            waitForRenderPearl = waitForRenderPearl,
        )
    }

    internal fun applyInferredEmissions(emittingSpriteIds: Set<Identifier>) {
        val staged = stagedReload ?: return
        stagedReload = null
        val pending = staged.pendingVanilla
        val emissionPixels = staged.emissionPixels
        val inferredSprites = ArrayList<PreparedEmissionSprite>()
        if (emittingSpriteIds.isNotEmpty()) {
            val scratch = EmissionInferenceScratch()
            val mipScratch = IntArray(4)
            var weights = FloatArray(0)
            var materialOut = IntArray(0)
            var animatedUpdated: LinkedHashSet<AnimatedBounds>? = null
            for (id in emittingSpriteIds) {
                val sprite = pending[id] ?: continue
                val pixelCount = sprite.pixels.size
                if (weights.size < pixelCount) weights = FloatArray(pixelCount)
                if (materialOut.size < pixelCount) materialOut = IntArray(pixelCount)
                inferEmissionWeights(sprite.pixels, weights, pixelCount, scratch)
                val prepared = bakeEmissionSprite(
                    id, sprite.pixels, weights, sprite.sheetWidth, sprite.sheetHeight,
                    sprite.frameWidth, sprite.frameHeight, sprite.animation,
                )
                val baseHalf = prepared.frames[0][0]
                for (y in 0..<sprite.frameHeight) {
                    val srcRow = y * sprite.sheetWidth
                    val dstRow = y * sprite.frameWidth
                    for (x in 0..<sprite.frameWidth) {
                        val glow = baseHalf[dstRow + x].toInt() and 0xFFFF
                        val lit = if (weights[srcRow + x] > 0f && (sprite.pixels[srcRow + x] ushr 24) > 0) ATLAS_EMISSION_LIT else 0
                        emissionPixels.emission[sprite.atlasX + x, sprite.atlasY + y] = ATLAS_EMISSION_MASKED or lit
                        emissionPixels.glow[sprite.atlasX + x, sprite.atlasY + y] = glow
                    }
                }
                applyInferredEmissionToMaterial(sprite.materialPixels, weights, pixelCount, materialOut)
                val materialChain = buildRawMipChain(
                    materialOut, sprite.sheetWidth, sprite.sheetHeight,
                    sprite.frameWidth, sprite.frameHeight, staged.maxMip,
                    MaterialMips.LINEAR, mipScratch, constant = false, waterNormal = false,
                )
                if (sprite.pbrIndex >= 0) {
                    val existing = staged.pbrSprites[sprite.pbrIndex]
                    staged.pbrSprites[sprite.pbrIndex] = PreparedPbrSprite(
                        id, existing.x, existing.y, existing.padding,
                        existing.normalAo, materialChain, existing.animation,
                    )
                } else {
                    val normalLevel0 = IntArray(sprite.frameWidth * sprite.frameHeight) { DEFAULT_NORMAL_AO }
                    val normalChain = buildRawMipChain(
                        normalLevel0, sprite.frameWidth, sprite.frameHeight,
                        sprite.frameWidth, sprite.frameHeight, staged.maxMip,
                        MaterialMips.NORMAL_AO, mipScratch, constant = true, waterNormal = false,
                    )
                    staged.footprints.add(
                        PbrSpriteFootprint(id, sprite.x, sprite.y, sprite.frameWidth, sprite.frameHeight, sprite.padding),
                    )
                    staged.pbrSprites.add(
                        PreparedPbrSprite(id, sprite.x, sprite.y, sprite.padding, normalChain, materialChain, sprite.animation),
                    )
                    if (!materialChain.constant && materialChain.frameCount > 1 && sprite.animation != null) {
                        val set = animatedUpdated ?: LinkedHashSet(animatedBounds).also { animatedUpdated = it }
                        set.add(
                            AnimatedBounds(
                                sprite.atlasX, sprite.atlasY,
                                sprite.atlasX + sprite.frameWidth, sprite.atlasY + sprite.frameHeight,
                            ),
                        )
                    }
                }
                inferredSprites.add(prepared)
            }
            if (animatedUpdated != null) animatedBounds = animatedUpdated.toList()
        }
        if (inferredSprites.isNotEmpty()) {
            Emission.setAtlas(emissionPixels)
        }
        uploadStaged(staged, inferredSprites)
    }

    private fun flushStagedUploadIfNeeded() {
        val staged = stagedReload ?: return
        stagedReload = null
        uploadStaged(staged, emptyList())
    }

    private fun uploadStaged(staged: StagedReload, inferredSprites: List<PreparedEmissionSprite>) {
        if (VulkanContext.getCurrent() == null) return
        val uploadStartNs = System.nanoTime()
        val packing = PbrAtlasPacking.create(staged.atlasW, staged.atlasH, staged.maxMip, staged.footprints, sparse = true)
        if (packing != null) {
            val positioned = staged.pbrSprites.map { sprite ->
                val pos = packing.positions[sprite.id]
                if (pos != null) {
                    PreparedPbrSprite(sprite.id, pos.x, pos.y, pos.padding, sprite.normalAo, sprite.material, sprite.animation)
                } else sprite
            }
            atlas.upload(staged.atlasW, staged.atlasH, staged.maxMip, packing, positioned, staged.waitForRenderPearl)
        }
        val allEmissions = if (inferredSprites.isEmpty()) staged.authoredEmissions else staged.authoredEmissions + inferredSprites
        atlas.uploadEmissionPyramid(allEmissions)
        reloadRevision++
        val uploadMs = (System.nanoTime() - uploadStartNs) / 1_000_000L
        logger.info(
            "Single-pass ingested {} sprites ({} sparse PBR -> {}, vanilla {}x{}, {} authored + {} inferred emitters, {} relief, depth {} m) in {} ms scan + {} ms upload",
            staged.spriteCount, staged.pbrSprites.size, packing?.let { "${it.width}x${it.height}" } ?: "none",
            staged.atlasW, staged.atlasH, staged.authoredEmissions.size, inferredSprites.size,
            staged.reliefCount, String.format("%.3f", reliefDepth), staged.scanElapsedMs, uploadMs,
        )
    }

    @JvmStatic
    fun tick() {
        animationTick++
        if (java.lang.Boolean.getBoolean("lumina.profile.skipAtlasAnimation")) return
        atlas.tick()
    }

    fun close() {
        generation.incrementAndGet()
        companionSpriteIds = null
        companionFileIds = null
        stagedReload = null
        atlas.close()
        Emission.clearAtlas()
        animatedBounds = emptyList()
        reliefSprites = ReliefSpriteTable.EMPTY
        reliefDepth = DEFAULT_FALLBACK_RELIEF_DEPTH
        reloadRevision++
        clearGlassTranslucent = null
        AtlasAlphaMask.current = AtlasAlphaMask.EMPTY
    }

    private class StagedReload(
        val spriteCount: Int,
        val atlasW: Int,
        val atlasH: Int,
        val maxMip: Int,
        val pbrSprites: ArrayList<PreparedPbrSprite>,
        val footprints: ArrayList<PbrSpriteFootprint>,
        val authoredEmissions: List<PreparedEmissionSprite>,
        val emissionPixels: EmissionTexels,
        val pendingVanilla: HashMap<Identifier, PendingVanillaSprite>,
        val reliefCount: Int,
        val scanElapsedMs: Long,
        val waitForRenderPearl: () -> Unit,
    )

    private class PendingVanillaSprite(
        val atlasX: Int, val atlasY: Int,
        val x: Int, val y: Int, val padding: Int,
        val frameWidth: Int, val frameHeight: Int,
        val sheetWidth: Int, val sheetHeight: Int,
        val pixels: IntArray, val animation: AnimationMetadataSection?,
        val materialPixels: IntArray?,
        var pbrIndex: Int = -1,
    )

    private class ScanResult(
        val id: Identifier,
        val baseSprite: TextureAtlasSprite,
        val alpha: ShortArray,
        val translucentAlpha: Boolean,
        val pbr: PreparedPbrSprite?,
        val relief: ReliefAnalysis,
        val authoredEmission: PreparedEmissionSprite?,
        val pendingVanilla: PendingVanillaSprite?,
    )

    private fun pendingVanillaOf(
        resources: ResourceManager, id: Identifier, baseSprite: TextureAtlasSprite,
        atlasW: Int, atlasH: Int, fw: Int, fh: Int, width: Int, height: Int,
        basePixels: IntArray, pixelCount: Int, anim: AnimationMetadataSection?,
        materialPixels: IntArray? = null,
    ): PendingVanillaSprite? = if (pixelCount > 0) {
        val atlasX = (baseSprite.u0 * atlasW).roundToInt()
        val atlasY = (baseSprite.v0 * atlasH).roundToInt()
        val padding = atlasX - baseSprite.x
        PendingVanillaSprite(
            atlasX, atlasY,
            baseSprite.x, baseSprite.y, padding,
            fw, fh, width, height, basePixels.copyOf(pixelCount),
            anim ?: loadAnimationMetadata(resources, id, height, fh),
            materialPixels?.copyOf(pixelCount),
        )
    } else null

    private fun bakeEmissionSprite(
        id: Identifier, pixels: IntArray, weights: FloatArray,
        sheetW: Int, sheetH: Int, fw: Int, fh: Int, anim: AnimationMetadataSection?,
    ): PreparedEmissionSprite {
        val cols = sheetW / fw
        val frameCount = cols * (sheetH / fh)
        val mipLevels = emissionMipLevels(fw, fh)
        val frames = Array(frameCount) { f ->
            val fx = (f % cols) * fw
            val fy = (f / cols) * fh
            val baseHalf = ShortArray(fw * fh)
            for (y in 0..<fh) {
                val srcRow = (fy + y) * sheetW + fx
                val dstRow = y * fw
                for (x in 0..<fw) {
                    val srcIdx = srcRow + x
                    baseHalf[dstRow + x] = glowTexel(pixels[srcIdx], weights[srcIdx]).toShort()
                }
            }
            bakeEmissionPyramidMips(baseHalf, fw, fh, mipLevels)
        }
        return PreparedEmissionSprite(id, fw, fh, frames, anim)
    }

    private fun ingestSprite(
        resources: ResourceManager, id: Identifier, baseSprite: TextureAtlasSprite,
        maxMip: Int, atlasW: Int, atlasH: Int,
        scratch: TranslationScratch, mipScratch: IntArray,
    ): ScanResult {
        val base = baseSprite.contents()
        val fw = base.width()
        val fh = base.height()
        val original = (base as? SpriteContentsAccessor)?.`lumina$getOriginalImage`()
        val width: Int
        val height: Int
        var fallbackBase: NativeImage? = null
        val baseImage = if (original != null) {
            width = original.width; height = original.height; original
        } else {
            val resource = resources.getResource(SpriteSource.TEXTURE_ID_CONVERTER.idToFile(id)).orElse(null)
            val img = resource?.let { readImage(it, id) } ?: NativeImage(fw, fh, true)
            width = img.width; height = img.height; fallbackBase = img; img
        }
        val pixelCount = width * height
        scratch.ensureCapacity(pixelCount)
        val basePixels = scratch.base
        val alpha = ShortArray(fw * fh)
        var translucentAlpha = false
        val singleFrame = width == fw && height == fh
        try {
            var idx = 0
            for (y in 0..<height) for (x in 0..<width) basePixels[idx++] = baseImage.getPixel(x, y)
        } finally {
            fallbackBase?.close()
        }
        var aIdx = 0
        for (y in 0..<fh) for (x in 0..<fw) {
            val a = if (singleFrame) (basePixels[y * width + x] ushr 24) and 0xFF
            else frameOpacity(x, y, fw, fh, width, height) { px, py -> basePixels[py * width + px] }
            if (a in 1..254) translucentAlpha = true
            alpha[aIdx++] = a.toShort()
        }

        val water = isWaterSprite(id)
        if (!water && !mayHaveCompanion(resources, id)) {
            val pending = pendingVanillaOf(resources, id, baseSprite, atlasW, atlasH, fw, fh, width, height, basePixels, pixelCount, null)
            return ScanResult(id, baseSprite, alpha, translucentAlpha, null, ReliefAnalysis.NONE, null, pending)
        }

        return withCompanions(resources, id, width, height, fw, fh) { normalSource, specularSource ->
            if (normalSource == null && specularSource == null) {
                val pending = pendingVanillaOf(resources, id, baseSprite, atlasW, atlasH, fw, fh, width, height, basePixels, pixelCount, null)
                return@withCompanions ScanResult(id, baseSprite, alpha, translucentAlpha, null, ReliefAnalysis.NONE, null, pending)
            }
            val anim = loadAnimationMetadata(resources, id, height, fh)
            val normalPixels = scratch.normal
            val materialPixels = scratch.material
            val pbrWeights = scratch.emissionWeights
            val authoredPbr = translateTexels(width, pixelCount, normalSource, specularSource, basePixels, normalPixels, materialPixels, pbrWeights) > 0
            val normalChain = buildRawMipChain(normalPixels, width, height, fw, fh, maxMip, MaterialMips.NORMAL_AO, mipScratch, normalSource == null, water)
            val materialChain = buildRawMipChain(materialPixels, width, height, fw, fh, maxMip, MaterialMips.LINEAR, mipScratch, specularSource == null, false)
            val relief = if (normalSource != null && !water) analyzeReliefSurface(normalPixels, width, fw, fh) else ReliefAnalysis.NONE
            val authoredEm = if (authoredPbr) bakeEmissionSprite(id, basePixels, pbrWeights, width, height, fw, fh, anim) else null
            val pending = if (!authoredPbr) {
                pendingVanillaOf(resources, id, baseSprite, atlasW, atlasH, fw, fh, width, height, basePixels, pixelCount, anim, materialPixels)
            } else null
            val pbr = PreparedPbrSprite(
                id, baseSprite.x, baseSprite.y, (baseSprite.u0 * atlasW - baseSprite.x).roundToInt(),
                normalChain, materialChain, anim,
            )
            ScanResult(id, baseSprite, alpha, translucentAlpha, pbr, relief, authoredEm, pending)
        }
    }

    private fun copyEmissionToTexels(sprite: PreparedEmissionSprite, x0: Int, y0: Int, destination: EmissionTexels) {
        val base = sprite.frames[0][0]
        val flags = ATLAS_EMISSION_MASKED or ATLAS_EMISSION_AUTHORED
        for (y in 0..<sprite.frameHeight) {
            val row = y * sprite.frameWidth
            for (x in 0..<sprite.frameWidth) {
                val glow = base[row + x].toInt() and 0xFFFF
                destination.emission[x0 + x, y0 + y] = flags or (if (glow != 0) ATLAS_EMISSION_LIT else 0)
                destination.glow[x0 + x, y0 + y] = glow
            }
        }
    }

    private fun loadAnimationMetadata(resources: ResourceManager, id: Identifier, height: Int, frameHeight: Int): AnimationMetadataSection? {
        if (height <= frameHeight) return null
        val raw = resources.getResource(SpriteSource.TEXTURE_ID_CONVERTER.idToFile(id)).orElse(null)
            ?.metadata()?.getSection(AnimationMetadataSection.TYPE)?.orElse(null) ?: return null
        return if (raw.interpolatedFrames()) {
            AnimationMetadataSection(raw.frames(), raw.frameWidth(), raw.frameHeight(), raw.defaultFrameTime(), false)
        } else raw
    }

    private fun areAllFramesIdentical(pixels: IntArray, stride: Int, frameWidth: Int, frameHeight: Int, frameCount: Int): Boolean {
        if (frameCount <= 1) return true
        for (frame in 1..<frameCount) {
            val frameBase = frame * frameHeight * stride
            for (y in 0..<frameHeight) {
                val row0 = y * stride
                val rowF = frameBase + row0
                for (x in 0..<frameWidth) if (pixels[rowF + x] != pixels[row0 + x]) return false
            }
        }
        return true
    }

    private fun buildRawMipChain(
        pixels: IntArray, width: Int, height: Int, frameWidth: Int, frameHeight: Int,
        maxMip: Int, kind: MaterialMips, mipScratch: IntArray, constant: Boolean, waterNormal: Boolean,
    ): RawMipChain {
        val frameCount = if (frameHeight > 0) height / frameHeight else 1
        val singleFrame = frameCount <= 1 || constant || areAllFramesIdentical(pixels, width, frameWidth, frameHeight, frameCount)
        val outW0 = if (singleFrame) frameWidth else width
        val outH0 = if (singleFrame) frameHeight else height
        val level0 = IntArray(outW0 * outH0)
        for (y in 0..<outH0) pixels.copyInto(level0, y * outW0, y * width, y * width + outW0)
        if (waterNormal && !constant) centerWaterNormalFrames(level0, outW0, outH0, frameWidth, frameHeight)

        val levelCount = maxMip + 1
        val levels = arrayOfNulls<IntArray>(levelCount)
        val widths = IntArray(levelCount)
        val heights = IntArray(levelCount)
        levels[0] = level0; widths[0] = outW0; heights[0] = outH0
        val constantPixel = if (constant) level0[0] else 0
        for (level in 1..maxMip) {
            val src = levels[level - 1]!!
            val srcW = widths[level - 1]
            val outW = maxOf(1, srcW shr 1)
            val outH = maxOf(1, heights[level - 1] shr 1)
            val out = IntArray(outW * outH)
            if (constant) {
                out.fill(constantPixel)
            } else {
                for (y in 0..<outH) {
                    val sy = y shl 1
                    val r0 = sy * srcW
                    val r1 = minOf(sy + 1, heights[level - 1] - 1) * srcW
                    for (x in 0..<outW) {
                        val sx = x shl 1
                        val sx1 = minOf(sx + 1, srcW - 1)
                        mipScratch[0] = src[r0 + sx]; mipScratch[1] = src[r0 + sx1]
                        mipScratch[2] = src[r1 + sx]; mipScratch[3] = src[r1 + sx1]
                        out[y * outW + x] = materialMipPixel(mipScratch, kind)
                    }
                }
                if (waterNormal) {
                    centerWaterNormalFrames(out, outW, outH, maxOf(1, frameWidth shr level), maxOf(1, frameHeight shr level))
                }
            }
            levels[level] = out; widths[level] = outW; heights[level] = outH
        }
        return RawMipChain(frameWidth, frameHeight, levels.requireNoNulls(), widths, heights, singleFrame)
    }

    internal class FeatureMaterialImages(
        val width: Int, val height: Int,
        val normalAoClearArgb: Int, val materialClearArgb: Int,
        val normalAoPatches: List<Rgba8Patch>, val materialPatches: List<Rgba8Patch>,
    )

    private class FeatureSpriteSpec(val id: Identifier, val x: Int, val y: Int, val frameWidth: Int, val frameHeight: Int)
    private class FeatureMaterialRequest(val width: Int, val height: Int, val sprites: List<FeatureSpriteSpec>)

    internal fun prepareFeatureMaterialTask(
        resources: ResourceManager, location: Identifier, texture: AbstractTexture,
    ): (() -> FeatureMaterialImages?)? {
        val view = texture.textureView
        val request = captureFeatureRequest(resources, location, texture, view.getWidth(0), view.getHeight(0)) ?: return null
        val epoch = generation.get()
        return { translateFeatureRequest(resources, request, epoch) }
    }

    private fun captureFeatureRequest(
        resources: ResourceManager, location: Identifier, texture: AbstractTexture, width: Int, height: Int,
    ): FeatureMaterialRequest? {
        if (width <= 0 || height <= 0) return null
        val sprites = if (texture is TextureAtlas) {
            buildList {
                for (sprite in (texture as DynamicTextureAtlasAccessor).`lumina$getSprites`()) {
                    val id = sprite.contents().name()
                    if (!mayHaveCompanion(resources, id)) continue
                    add(FeatureSpriteSpec(id, (sprite.u0 * width).roundToInt(), (sprite.v0 * height).roundToInt(), sprite.contents().width(), sprite.contents().height()))
                }
            }
        } else {
            val converter = SpriteSource.TEXTURE_ID_CONVERTER
            if (!converter.matches(location)) return null
            val id = converter.fileToId(location)
            if (!mayHaveCompanion(resources, id)) return null
            listOf(FeatureSpriteSpec(id, 0, 0, width, height))
        }
        return if (sprites.isEmpty()) null else FeatureMaterialRequest(width, height, sprites)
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
                normalPatches.add(normal); materialPatches.add(material)
            }
        }
        if (normalPatches.isEmpty() || generation.get() != expectedEpoch) return null
        return FeatureMaterialImages(request.width, request.height, DEFAULT_NORMAL_AO, defaultMaterialPixel, normalPatches, materialPatches)
    }

    private fun translateFeaturePatch(
        resources: ResourceManager, spec: FeatureSpriteSpec, atlasWidth: Int, atlasHeight: Int, scratch: TranslationScratch,
    ): Pair<Rgba8Patch, Rgba8Patch>? {
        val baseFile = SpriteSource.TEXTURE_ID_CONVERTER.idToFile(spec.id)
        val baseImage = resources.getResource(baseFile).orElse(null)?.let { readImage(it, baseFile) }
        val width = baseImage?.width ?: spec.frameWidth
        val height = baseImage?.height ?: spec.frameHeight
        val fw = if (spec.frameWidth > 0) spec.frameWidth.coerceAtMost(width) else width
        val fh = if (spec.frameHeight > 0) spec.frameHeight.coerceAtMost(height) else height
        val x0 = maxOf(0, spec.x); val x1 = minOf(atlasWidth, spec.x + fw)
        val y0 = maxOf(0, spec.y); val y1 = minOf(atlasHeight, spec.y + fh)
        val framePixels = fw * fh
        if (framePixels <= 0 || x0 >= x1 || y0 >= y1) {
            baseImage?.close()
            return null
        }
        try {
            return withCompanions(resources, spec.id, width, height, fw, fh) { normalSource, specularSource ->
                if (normalSource == null && specularSource == null) return@withCompanions null
                scratch.ensureCapacity(framePixels)
                val basePixels = scratch.base
                if (baseImage != null) for (i in 0..<framePixels) basePixels[i] = baseImage.getPixel(i % fw, i / fw)
                else basePixels.fill(-1, 0, framePixels)
                val maxEmission = translateTexels(fw, framePixels, normalSource, specularSource, basePixels, scratch.normal, scratch.material, null)
                if (maxEmission == 0) for (i in 0..<framePixels) scratch.material[i] = unmappedEmissionPixel(scratch.material[i])
                val outW = x1 - x0; val outH = y1 - y0
                Rgba8Patch(x0, y0, outW, outH, argbToRgba(scratch.normal, fw, x0 - spec.x, y0 - spec.y, outW, outH)) to
                    Rgba8Patch(x0, y0, outW, outH, argbToRgba(scratch.material, fw, x0 - spec.x, y0 - spec.y, outW, outH))
            }
        } catch (failure: Throwable) {
            logger.warn("Unable to translate PBR texture {}; using defaults", spec.id, failure)
            return null
        } finally {
            baseImage?.close()
        }
    }

    private fun argbToRgba(pixels: IntArray, stride: Int, srcX: Int, srcY: Int, width: Int, height: Int): ByteArray {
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
        width: Int, pixelCount: Int, normalSource: NativeImage?, specularSource: NativeImage?,
        basePixels: IntArray, normalOut: IntArray, materialOut: IntArray, pbrWeights: FloatArray?,
    ): Int {
        var maxEmission = 0
        for (index in 0..<pixelCount) {
            val x = index % width; val y = index / width
            normalOut[index] = if (normalSource != null) LabPbrAdapter.packNormalAoArgb(normalSource.getPixel(x, y)) else DEFAULT_NORMAL_AO
            val specArgb = if (specularSource != null) specularSource.getPixel(x, y) else 0
            val mat = LabPbrAdapter.packMaterialArgb(specArgb, specularSource != null)
            materialOut[index] = mat
            val emissionByte = mat shr 8 and 255
            if (emissionByte != EMISSION_UNMAPPED && emissionByte > maxEmission) maxEmission = emissionByte
            if (pbrWeights != null) {
                pbrWeights[index] = if (specularSource != null && emissionByte != EMISSION_UNMAPPED) {
                    emissionByte / EMISSION_AUTHORED_MAX.toFloat()
                } else 0f
            }
        }
        neutralizeTransparentTexels(normalOut, materialOut, basePixels, pixelCount)
        return maxEmission
    }

    private inline fun <R> withCompanions(
        resources: ResourceManager, id: Identifier, width: Int, height: Int, fw: Int, fh: Int,
        translate: (normal: NativeImage?, specular: NativeImage?) -> R,
    ): R {
        val normal = loadCompanion(resources, id, "_n", width, height, fw, fh)
        val specular = loadCompanion(resources, id, "_s", width, height, fw, fh)
        try {
            return translate(normal, specular)
        } finally {
            normal?.close(); specular?.close()
        }
    }

    private fun loadCompanion(
        resources: ResourceManager, id: Identifier, suffix: String, width: Int, height: Int, fw: Int, fh: Int,
    ): NativeImage? {
        val companionId = id.withSuffix(suffix)
        val indexedFiles = companionFileIds
        if (indexedFiles != null && companionId !in indexedFiles) return null
        val file = SpriteSource.TEXTURE_ID_CONVERTER.idToFile(companionId)
        return try {
            val resource = companionResource(resources, SpriteSource.TEXTURE_ID_CONVERTER.idToFile(id), file) ?: return null
            val image = resource.open().use(NativeImage::read)
            val (iw, ih) = image.width to image.height
            fitCompanion(image, width, height, fw, fh, isSpecular = suffix == "_s").also {
                if (it == null) logger.warn("Ignoring LabPBR texture {}: {}x{} does not fit {}x{}", file, iw, ih, width, height)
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
        return top.takeUnless { c -> resources.getResourceStack(baseFile).any { it.sourcePackId() == c.sourcePackId() } }
    }

    private fun fitCompanion(image: NativeImage, width: Int, height: Int, fw: Int, fh: Int, isSpecular: Boolean): NativeImage? {
        if (image.width == width && image.height == height) return image
        try {
            if (fw % image.width == 0 && fh % image.height == 0 && width % fw == 0 && height % fh == 0) {
                val repeated = NativeImage(width, height, false)
                for (y in 0..<height) for (x in 0..<width) {
                    repeated.setPixel(x, y, image.getPixel((x % fw) * image.width / fw, (y % fh) * image.height / fh))
                }
                return repeated
            }
            val sheetScale = image.width / width
            if (image.width % width == 0 && sheetScale > 1 && image.height == sheetScale * height) {
                return downsampleBlocks(image, sheetScale, width, height, isSpecular)
            }
            val frameScale = image.width / fw
            if (image.width % fw == 0 && frameScale > 1 && image.height == frameScale * fh && width % fw == 0 && height % fh == 0) {
                val frame = downsampleBlocks(image, frameScale, fw, fh, isSpecular)
                try {
                    val tiled = NativeImage(width, height, false)
                    for (y in 0..<height) for (x in 0..<width) tiled.setPixel(x, y, frame.getPixel(x % fw, y % fh))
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

    private fun downsampleBlocks(source: NativeImage, scale: Int, width: Int, height: Int, isSpecular: Boolean): NativeImage {
        val output = NativeImage(width, height, false)
        val pixels = IntArray(scale * scale)
        for (y in 0..<height) for (x in 0..<width) {
            for (i in pixels.indices) {
                val raw = source.getPixel(x * scale + i % scale, y * scale + i / scale)
                pixels[i] = if (isSpecular) LabPbrAdapter.packMaterialArgb(raw, hasSpec = true) else LabPbrAdapter.packNormalAoArgb(raw)
            }
            output.setPixel(x, y, materialMipPixel(pixels, if (isSpecular) MaterialMips.LINEAR else MaterialMips.NORMAL_AO))
        }
        return output
    }

    private class CompanionIndex(val baseIds: Set<Identifier>, val fileIds: Set<Identifier>)

    private fun indexCompanionSprites(resources: ResourceManager): CompanionIndex {
        val converter = SpriteSource.TEXTURE_ID_CONVERTER
        val baseIds = HashSet<Identifier>()
        val fileIds = HashSet<Identifier>()
        for (file in resources.listResources("textures") { it.path.endsWith("_n.png") || it.path.endsWith("_s.png") }.keys) {
            if (!converter.matches(file)) continue
            val id = converter.fileToId(file)
            if (id.path.endsWith("_n") || id.path.endsWith("_s")) {
                fileIds.add(id)
                baseIds.add(Identifier.fromNamespaceAndPath(id.namespace, id.path.dropLast(2)))
            }
        }
        return CompanionIndex(baseIds, fileIds)
    }

    private fun mayHaveCompanion(resources: ResourceManager, id: Identifier): Boolean =
        companionSpriteIds?.let { id in it } ?: (hasResource(resources, id, id.withSuffix("_n")) || hasResource(resources, id, id.withSuffix("_s")))

    private fun hasResource(resources: ResourceManager, base: Identifier, other: Identifier): Boolean {
        val converter = SpriteSource.TEXTURE_ID_CONVERTER
        return companionResource(resources, converter.idToFile(base), converter.idToFile(other)) != null
    }

    private fun isWaterSprite(id: Identifier): Boolean =
        id == waterStillId || id == waterFlowId || id == waterOverlayId

    private val DEFAULT_NORMAL_AO = argb(255, 128, 128, 255)
    private val DEFAULT_MATERIAL: Int = LabPbrAdapter.packMaterialArgb(0, hasSpec = false)
    private val defaultMaterialPixel: Int = unmappedEmissionPixel(DEFAULT_MATERIAL)

    internal fun applyInferredEmissionToMaterial(
        baseMaterialPixels: IntArray?,
        weights: FloatArray,
        pixelCount: Int = weights.size,
        out: IntArray = IntArray(pixelCount),
    ): IntArray {
        val defaultMat = DEFAULT_MATERIAL
        for (i in 0..<pixelCount) {
            val mat = baseMaterialPixels?.get(i) ?: defaultMat
            out[i] = withEmissionByte(mat, encodeEmissionByte(weights[i]))
        }
        return out
    }

    private class TranslationScratch {
        var base = IntArray(0); private set
        var normal = IntArray(0); private set
        var material = IntArray(0); private set
        var emissionWeights = FloatArray(0); private set

        fun ensureCapacity(pixelCount: Int) {
            if (base.size >= pixelCount) return
            normal = IntArray(pixelCount); material = IntArray(pixelCount)
            emissionWeights = FloatArray(pixelCount); base = IntArray(pixelCount)
        }
    }
}
