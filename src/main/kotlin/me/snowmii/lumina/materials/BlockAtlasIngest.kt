package me.snowmii.lumina.materials

import com.mojang.blaze3d.platform.NativeImage
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.mixin.accessor.SpriteContentsAccessor
import me.snowmii.lumina.vk.VulkanContext
import net.minecraft.client.renderer.texture.SpriteLoader
import net.minecraft.client.renderer.texture.StitcherException
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import net.minecraft.client.renderer.texture.atlas.SpriteSource
import net.minecraft.client.resources.metadata.animation.AnimationMetadataSection
import net.minecraft.resources.Identifier
import net.minecraft.server.packs.resources.Resource
import net.minecraft.server.packs.resources.ResourceManager
import org.slf4j.LoggerFactory
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

object BlockAtlasIngest {
    private val logger = LoggerFactory.getLogger("lumina-pbr")
    private val atlas = PbrAtlas()
    private val clearGlassId = Identifier.withDefaultNamespace("block/glass")
    private val waterIds =
        setOf("water_still", "water_flow", "water_overlay").mapTo(HashSet()) { Identifier.withDefaultNamespace("block/$it") }
    private val generation = AtomicLong()
    internal val revision: Long get() = generation.get()
    @Volatile
    internal var packGlow = PackGlow.NONE; private set

    @Volatile
    var clearGlassTranslucent: Boolean? = null; private set

    @Volatile
    private var companionSpriteIds: Set<Identifier>? = null
    @Volatile
    private var companionFileIds: Set<Identifier>? = null
    private var animatedBounds = IntArray(0)
    private val atlasAnimatedBounds = ConcurrentHashMap<Identifier, List<IntArray>>()
    @Volatile
    var reliefSprites: ReliefSpriteTable = ReliefSpriteTable.EMPTY; private set

    @Volatile
    var reliefDepth: Float = DEFAULT_FALLBACK_RELIEF_DEPTH; private set
    var animationTick = 0L; private set
    var reloadRevision = 0L; private set
    private var stagedReload: StagedReload? = null

    internal val isUploaded: Boolean get() = stagedReload == null && atlas.textureView != null
    val textureView: GpuTextureView? get() = atlas.textureView
    internal val lookupView: GpuTextureView? get() = atlas.lookupView
    internal val atlasInfo: MaterialAtlasUniform? get() = atlas.atlasInfo

    internal fun animatesPixels(x: Int, y: Int, w: Int, h: Int): Boolean {
        val bounds = animatedBounds
        val x1 = x + w
        val y1 = y + h
        var i = 0
        while (i < bounds.size) {
            if (bounds[i] < x1 && x < bounds[i + 2] && bounds[i + 1] < y1 && y < bounds[i + 3]) return true
            i += 4
        }
        return false
    }

    @JvmStatic
    fun recordAtlasAnimations(location: Identifier, sprites: List<TextureAtlasSprite>) {
        val bounds = ArrayList<IntArray>()
        for (sp in sprites) {
            if (!sp.isAnimated) continue
            val c = sp.contents()
            bounds += intArrayOf(sp.x, sp.y, sp.x + c.width(), sp.y + c.height())
        }
        if (bounds.isEmpty()) atlasAnimatedBounds.remove(location) else atlasAnimatedBounds[location] = bounds
    }

    internal fun atlasAnimatedBounds(location: Identifier): List<IntArray> = atlasAnimatedBounds[location].orEmpty()

    internal fun mayHaveCompanion(resources: ResourceManager, id: Identifier): Boolean =
        companionSpriteIds?.let { id in it } ?: (companionResource(
            resources,
            conv(id),
            conv(id.withSuffix("_n")),
        ) != null || companionResource(resources, conv(id), conv(id.withSuffix("_s"))) != null)

    internal fun loadCompanionPair(resources: ResourceManager, id: Identifier, w: Int, h: Int, fw: Int, fh: Int) =
        loadCompanion(resources, id, "_n", w, h, fw, fh) to loadCompanion(resources, id, "_s", w, h, fw, fh)

    /** A pack's normal or specular image. Whatever its size was, texels come out in Lumina's own layout. */
    internal class CompanionImage(private val image: NativeImage, private val packed: Boolean, private val specular: Boolean) : AutoCloseable {
        operator fun get(x: Int, y: Int): Int {
            val texel = image.getPixel(x, y)
            return if (packed) texel else if (specular) LabPbrAdapter.packMaterialArgb(texel, true) else LabPbrAdapter.packNormalAoArgb(texel)
        }

        override fun close() = image.close()
    }

    private fun flattenBounds(list: List<IntArray>): IntArray {
        val out = IntArray(list.size * 4)
        var o = 0
        for (b in list) {
            out[o] = b[0]; out[o + 1] = b[1]; out[o + 2] = b[2]; out[o + 3] = b[3]
            o += 4
        }
        return out
    }

    private fun conv(id: Identifier) = SpriteSource.TEXTURE_ID_CONVERTER.idToFile(id)

    fun reload(resources: ResourceManager, blocks: SpriteLoader.Preparations) {
        val startNs = System.nanoTime(); generation.incrementAndGet()
        if (VulkanContext.getCurrent() == null) {
            close(); return
        }
        val bases = HashSet<Identifier>()
        val files = HashSet<Identifier>()
        for (file in resources.listResources("textures") { it.path.endsWith("_n.png") || it.path.endsWith("_s.png") }.keys) {
            if (!SpriteSource.TEXTURE_ID_CONVERTER.matches(file)) continue
            val id = SpriteSource.TEXTURE_ID_CONVERTER.fileToId(file)
            if (id.path.endsWith("_n") || id.path.endsWith("_s")) {
                files += id; bases += Identifier.fromNamespaceAndPath(id.namespace, id.path.dropLast(2))
            }
        }
        companionSpriteIds = bases; companionFileIds = files; packGlow = PackGlow.of(resources)
        Emission.clearAtlas()
        val atlasW = blocks.width()
        val atlasH = blocks.height()
        val maxMip = blocks.mipLevel()
        val alphaTexels = SparseAtlasTexels(atlasW, atlasH, AtlasAlphaMask.DYNAMIC_ALPHA)
        val emission = EmissionTexels(atlasW, atlasH)
        val scratchLocal = ThreadLocal.withInitial(::ScanScratch)
        val mipLocal = ThreadLocal.withInitial { IntArray(4) }
        val results = blocks.regions().entries.toList().parallelStream().map { (id, sp) ->
            runCatching {
                ingestSprite(
                    resources,
                    id,
                    sp,
                    maxMip,
                    atlasW,
                    atlasH,
                    scratchLocal.get(),
                    mipLocal.get(),
                )
            }.getOrElse {
                logger.warn("Unable to ingest sprite {}; leaving unmapped", id, it)
                ScanResult(
                    id,
                    sp,
                    ShortArray(sp.contents().width() * sp.contents().height()) { AtlasAlphaMask.DYNAMIC_ALPHA.toShort() },
                    false,
                    null,
                    ReliefAnalysis.NONE,
                    null,
                    null,
                )
            }
        }.toList()
        val animated = ArrayList<IntArray>()
        val reliefEntries = ArrayList<ReliefSprite>()
        val reliefDepths = ArrayList<Float>()
        val footprints = ArrayList<PbrSpriteFootprint>()
        val pbrSprites = ArrayList<PreparedPbrSprite>()
        val pending = HashMap<Identifier, PendingSprite>()
        var authoredCount = 0
        var glass: Boolean? = null
        for (r in results) {
            val sp = r.sp
            val fw = sp.contents().width()
            val fh = sp.contents().height()
            val ax = (sp.u0 * atlasW).roundToInt()
            val ay = (sp.v0 * atlasH).roundToInt()
            if (sp.isAnimated || (r.pbr != null && !r.pbr.material.constant && r.pbr.animation != null)) {
                animated += intArrayOf(ax, ay, ax + fw, ay + fh)
            }
            if (r.id == clearGlassId) glass = r.translucent
            val padX = maxOf(0, ax - sp.x)
            val padY = maxOf(0, ay - sp.y)
            val xEnd = ax + fw + padX
            val yEnd = ay + fh + padY
            for (y in sp.y..<yEnd) {
                val sy = (y - ay).coerceIn(0, fh - 1) * fw
                for (x in sp.x..<xEnd) {
                    alphaTexels[x, y] = r.alpha[sy + (x - ax).coerceIn(0, fw - 1)].toInt() and 0xFFFF
                }
            }
            if (r.authoredGlow != null) {
                writeEmissionTexels(emission, ax, ay, fw, fh, r.authoredGlow, true); authoredCount++
            } else if (r.pending != null) pending[r.id] = r.pending
            if (r.pbr != null) {
                r.pending?.pbrIndex = pbrSprites.size
                footprints += PbrSpriteFootprint(r.id, sp.x, sp.y, fw, fh, ax - sp.x); pbrSprites += r.pbr
                if (r.relief.mode != RELIEF_NONE) {
                    reliefEntries += ReliefSprite(
                        ax,
                        ay,
                        fw,
                        fh,
                        r.relief.mode,
                    ); if (r.relief.authoredDepth > 0f) reliefDepths += r.relief.authoredDepth
                }
            }
        }
        animatedBounds = flattenBounds(animated); reliefSprites = ReliefSpriteTable.of(atlasW, atlasH, reliefEntries)
        reliefDepth = calibratePackReliefDepth(reliefDepths); Emission.setAtlas(emission)
        clearGlassTranslucent = glass; AtlasAlphaMask.current = AtlasAlphaMask(alphaTexels)
        stagedReload = StagedReload(
            resources,
            results.size,
            atlasW,
            atlasH,
            maxMip,
            pbrSprites,
            footprints,
            authoredCount,
            emission,
            pending,
            reliefEntries.size,
            (System.nanoTime() - startNs) / 1_000_000L,
        )
    }

    /** Sprites of light-emitting blocks get their glow from the picture, sprites only items use from the pack's glowing opacities. */
    internal fun applyInferredEmissions(emittingSpriteIds: Set<Identifier>, blockSpriteIds: Set<Identifier>) {
        val staged = stagedReload ?: return; stagedReload = null
        var inferred = 0
        val glowing = staged.pending.filter { (id, sprite) -> id in emittingSpriteIds || sprite.glowsByAlpha && id !in blockSpriteIds }
        if (glowing.isNotEmpty()) {
            val scratch = ScanScratch()
            val inferScratch = EmissionInferenceScratch()
            val mip = IntArray(4)
            var weights = FloatArray(0)
            var matOut = IntArray(0)
            var extraAnim: ArrayList<IntArray>? = null
            for ((id, sp) in glowing) {
                val (sw, sh) = loadSpritePixels(staged.resources, id, sp.sprite, sp.fw, sp.fh, scratch)
                val count = sw * sh; if (count <= 0) continue
                if (weights.size < count) weights = FloatArray(count); if (matOut.size < count) matOut = IntArray(count)
                val authored = id !in emittingSpriteIds
                if (authored) packGlow.alphasOf(staged.resources, id).let { alphas ->
                    for (i in 0..<count) weights[i] = if (scratch.base[i] ushr 24 in alphas) 1f else 0f
                } else inferEmissionWeights(scratch.base, weights, count, inferScratch)
                writeEmissionTexels(staged.emission, sp.ax, sp.ay, sp.fw, sp.fh, glowAcrossFrames(scratch.base, weights, sw, sh, sp.fw, sp.fh), authored)
                val baseMat = sp.matPixels?.takeIf { it.size == count }
                for (i in 0..<count) matOut[i] =
                    withEmissionByte(baseMat?.get(i) ?: DEFAULT_MATERIAL, encodeEmissionByte(weights[i]))
                val matChain =
                    buildRawMipChain(matOut, sw, sh, sp.fw, sp.fh, staged.maxMip, MaterialMips.LINEAR, mip, false, false)
                if (sp.pbrIndex >= 0) {
                    val ex = staged.pbrSprites[sp.pbrIndex]
                    staged.pbrSprites[sp.pbrIndex] =
                        PreparedPbrSprite(id, ex.x, ex.y, ex.padding, ex.normalAo, matChain, ex.animation)
                } else {
                    val nChain = buildRawMipChain(
                        IntArray(sp.fw * sp.fh) { DEFAULT_NORMAL_AO },
                        sp.fw,
                        sp.fh,
                        sp.fw,
                        sp.fh,
                        staged.maxMip,
                        MaterialMips.NORMAL_AO,
                        mip,
                        true,
                        false,
                    )
                    staged.footprints += PbrSpriteFootprint(id, sp.x, sp.y, sp.fw, sp.fh, sp.pad)
                    staged.pbrSprites += PreparedPbrSprite(id, sp.x, sp.y, sp.pad, nChain, matChain, sp.anim)
                    if (!matChain.constant && matChain.frameCount > 1 && sp.anim != null) {
                        (extraAnim ?: ArrayList<IntArray>().also { extraAnim = it }) += intArrayOf(
                            sp.ax,
                            sp.ay,
                            sp.ax + sp.fw,
                            sp.ay + sp.fh,
                        )
                    }
                }
                inferred++
            }
            extraAnim?.let { extra ->
                val base = animatedBounds
                val merged = base.copyOf(base.size + extra.size * 4)
                var o = base.size
                for (b in extra) {
                    merged[o] = b[0]; merged[o + 1] = b[1]; merged[o + 2] = b[2]; merged[o + 3] = b[3]
                    o += 4
                }
                animatedBounds = merged
            }
        }
        if (inferred > 0) Emission.setAtlas(staged.emission); uploadStaged(staged, inferred)
    }

    private fun uploadStaged(s: StagedReload, inferred: Int) {
        if (VulkanContext.getCurrent() == null) return
        val t0 = System.nanoTime()
        val packing = try {
            PbrAtlasPacking.create(s.atlasW, s.atlasH, s.maxMip, s.footprints)
        } catch (e: StitcherException) {
            logger.warn("Pack materials do not fit one texture; drawing without them", e)
            PbrAtlasPacking.create(s.atlasW, s.atlasH, s.maxMip, emptyList())
        }
        atlas.upload(
            s.atlasW, s.atlasH, s.maxMip, packing,
            s.pbrSprites.mapNotNull { sp ->
                packing.positions[sp.id]?.let {
                    PreparedPbrSprite(
                        sp.id,
                        it.x,
                        it.y,
                        it.padding,
                        sp.normalAo,
                        sp.material,
                        sp.animation,
                    )
                }
            },
        )
        reloadRevision++
        logger.info(
            "Ingested {} sprites ({} PBR -> {}, {}x{}, {} authored + {} inferred, {} relief, depth {} m) in {} + {} ms",
            s.spriteCount,
            s.pbrSprites.size,
            "${packing.width}x${packing.height}",
            s.atlasW,
            s.atlasH,
            s.authoredCount,
            inferred,
            s.reliefCount,
            String.format("%.3f", reliefDepth),
            s.scanMs,
            (System.nanoTime() - t0) / 1_000_000L,
        )
    }

    @JvmStatic
    fun tick() {
        animationTick++; if (!java.lang.Boolean.getBoolean("lumina.profile.skipAtlasAnimation")) atlas.tick()
    }

    fun close() {
        generation.incrementAndGet(); companionSpriteIds = null; companionFileIds = null; stagedReload = null; packGlow = PackGlow.NONE
        atlas.close(); Emission.clearAtlas(); animatedBounds = IntArray(0); reliefSprites = ReliefSpriteTable.EMPTY
        reliefDepth = DEFAULT_FALLBACK_RELIEF_DEPTH; clearGlassTranslucent = null; AtlasAlphaMask.current =
            AtlasAlphaMask.EMPTY; reloadRevision++
    }

    private fun ingestSprite(
        resources: ResourceManager,
        id: Identifier,
        sp: TextureAtlasSprite,
        maxMip: Int,
        atlasW: Int,
        atlasH: Int,
        s: ScanScratch,
        mip: IntArray,
    ): ScanResult {
        val fw = sp.contents().width()
        val fh = sp.contents().height()
        val (w, h) = loadSpritePixels(resources, id, sp, fw, fh, s)
        val count = w * h
        val alpha = ShortArray(fw * fh)
        var translucent = false
        var aIdx = 0
        for (y in 0..<fh) for (x in 0..<fw) {
            val a = if (w == fw && h == fh) (s.base[y * w + x] ushr 24) and 0xFF else frameOpacity(
                x,
                y,
                fw,
                fh,
                w,
                h,
            ) { px, py -> s.base[py * w + px] }
            if (a in 1..254) translucent = true; alpha[aIdx++] = a.toShort()
        }
        val glowsByAlpha = packGlow.alphasOf(resources, id).let { alphas -> alphas.isNotEmpty() && (0..<count).any { s.base[it] ushr 24 in alphas } }
        val water = id in waterIds
        val (nSrc, sSrc) = if (!water && !mayHaveCompanion(resources, id)) null to null else loadCompanionPair(
            resources,
            id,
            w,
            h,
            fw,
            fh,
        )
        try {
            if (nSrc == null && sSrc == null) return ScanResult(
                id,
                sp,
                alpha,
                translucent,
                null,
                ReliefAnalysis.NONE,
                null,
                pendingOf(resources, id, sp, atlasW, atlasH, fw, fh, w, h, count, null, glowsByAlpha),
            )
            val anim = loadAnim(resources, id, w, h, fw, fh)
            var maxEm = 0
            for (i in 0..<count) {
                val x = i % w
                val y = i / w
                s.normal[i] =
                    nSrc?.get(x, y) ?: DEFAULT_NORMAL_AO
                val m =
                    sSrc?.get(x, y) ?: DEFAULT_MATERIAL
                s.material[i] = m
                val em = m ushr 8 and 255
                if (em != EMISSION_UNMAPPED && em > maxEm) maxEm = em
                s.weights[i] = if (sSrc != null && em != EMISSION_UNMAPPED) em / EMISSION_AUTHORED_MAX.toFloat() else 0f
            }
            if (maxEm == 0) for (i in 0..<count) s.material[i] = unmappedEmissionPixel(s.material[i])
            neutralizeTransparentTexels(s.normal, s.material, s.base, count)
            val nChain = buildRawMipChain(s.normal, w, h, fw, fh, maxMip, MaterialMips.NORMAL_AO, mip, nSrc == null, water)
            val mChain = buildRawMipChain(s.material, w, h, fw, fh, maxMip, MaterialMips.LINEAR, mip, sSrc == null, false)
            val relief = if (nSrc != null && !water) analyzeReliefSurface(s.normal, w, fw, fh) else ReliefAnalysis.NONE
            val authoredGlow = if (maxEm > 0) glowAcrossFrames(s.base, s.weights, w, h, fw, fh) else null
            val pending =
                if (maxEm == 0) pendingOf(resources, id, sp, atlasW, atlasH, fw, fh, w, h, count, anim, glowsByAlpha, s.material) else null
            return ScanResult(
                id,
                sp,
                alpha,
                translucent,
                PreparedPbrSprite(id, sp.x, sp.y, (sp.u0 * atlasW - sp.x).roundToInt(), nChain, mChain, anim),
                relief,
                authoredGlow,
                pending,
            )
        } finally {
            nSrc?.close(); sSrc?.close()
        }
    }

    private fun pendingOf(
        res: ResourceManager,
        id: Identifier,
        sp: TextureAtlasSprite,
        aw: Int,
        ah: Int,
        fw: Int,
        fh: Int,
        w: Int,
        h: Int,
        count: Int,
        anim: AnimationMetadataSection?,
        glowsByAlpha: Boolean,
        mat: IntArray? = null,
    ) =
        if (count > 0) (sp.u0 * aw).roundToInt().let { ax ->
            PendingSprite(
                sp,
                ax,
                (sp.v0 * ah).roundToInt(),
                sp.x,
                sp.y,
                ax - sp.x,
                fw,
                fh,
                anim ?: loadAnim(res, id, w, h, fw, fh),
                mat?.copyOf(count),
                glowsByAlpha,
            )
        } else null

    private fun loadSpritePixels(
        res: ResourceManager,
        id: Identifier,
        sp: TextureAtlasSprite,
        fw: Int,
        fh: Int,
        s: ScanScratch,
    ): Pair<Int, Int> {
        val orig = (sp.contents() as? SpriteContentsAccessor)?.`lumina$getOriginalImage`()
        var fb: NativeImage? = null
        val img = if (orig != null && !orig.isClosed) orig else (res.getResource(conv(id)).orElse(null)?.let { readImg(it, id) }
            ?: NativeImage(fw, fh, true)).also { fb = it }
        s.ensure(img.width * img.height)
        try {
            var i = 0; for (y in 0..<img.height) for (x in 0..<img.width) s.base[i++] = img.getPixel(x, y)
        } finally {
            fb?.close()
        }
        return img.width to img.height
    }

    private fun loadAnim(res: ResourceManager, id: Identifier, w: Int, h: Int, fw: Int, fh: Int): AnimationMetadataSection? =
        if (w <= fw && h <= fh) null else res.getResource(conv(id)).orElse(null)?.metadata()?.getSection(AnimationMetadataSection.TYPE)
            ?.orElse(null)
            ?.let {
                if (it.interpolatedFrames()) AnimationMetadataSection(
                    it.frames(),
                    it.frameWidth(),
                    it.frameHeight(),
                    it.defaultFrameTime(),
                    false,
                ) else it
            }

    internal fun buildRawMipChain(
        pixels: IntArray,
        w: Int,
        h: Int,
        fw: Int,
        fh: Int,
        maxMip: Int,
        kind: MaterialMips,
        mip: IntArray,
        constant: Boolean,
        water: Boolean,
    ): RawMipChain {
        val rawCols = if (fw > 0) maxOf(1, w / fw) else 1
        val rawRows = if (fh > 0) maxOf(1, h / fh) else 1
        val frames = rawCols * rawRows
        val single = frames <= 1 || constant || (1..<frames).all { f ->
            val fx = (f % rawCols) * fw
            val fy = (f / rawCols) * fh
            (0..<fh).all { y -> (0..<fw).all { x -> pixels[(fy + y) * w + fx + x] == pixels[y * w + x] } }
        }
        val cols = if (single) 1 else rawCols
        val rows = if (single) 1 else rawRows
        val w0 = cols * fw
        val h0 = rows * fh
        val l0 = IntArray(w0 * h0).also { for (y in 0..<h0) pixels.copyInto(it, y * w0, y * w, y * w + w0) }
        if (water && !constant) centerWaterNormalFrames(l0, w0, h0, fw, fh)
        val levels = Array(maxMip + 1) { l0 }
        val ws = IntArray(maxMip + 1) { w0 }
        val hs = IntArray(maxMip + 1) { h0 }
        for (lv in 1..maxMip) {
            val src = levels[lv - 1]
            val sw = ws[lv - 1]
            val sfw = maxOf(1, fw shr (lv - 1))
            val sfh = maxOf(1, fh shr (lv - 1))
            val mfw = maxOf(1, fw shr lv)
            val mfh = maxOf(1, fh shr lv)
            val mw = cols * mfw
            val mh = rows * mfh
            levels[lv] = IntArray(mw * mh).also { out ->
                if (constant) out.fill(l0[0]) else {
                    for (fr in 0..<rows) for (fc in 0..<cols) {
                        val sbx = fc * sfw
                        val sby = fr * sfh
                        val dbx = fc * mfw
                        val dby = fr * mfh
                        for (y in 0..<mfh) for (x in 0..<mfw) {
                            val r0 = (sby + minOf(y shl 1, sfh - 1)) * sw
                            val r1 = (sby + minOf((y shl 1) + 1, sfh - 1)) * sw
                            val sx0 = sbx + minOf(x shl 1, sfw - 1)
                            val sx1 = sbx + minOf((x shl 1) + 1, sfw - 1)
                            mip[0] = src[r0 + sx0]; mip[1] = src[r0 + sx1]; mip[2] = src[r1 + sx0]; mip[3] = src[r1 + sx1]
                            out[(dby + y) * mw + dbx + x] = materialMipPixel(mip, kind)
                        }
                    }
                    if (water) centerWaterNormalFrames(out, mw, mh, mfw, mfh)
                }
            }; ws[lv] = mw; hs[lv] = mh
        }
        return RawMipChain(fw, fh, levels, ws, hs, single)
    }

    private fun loadCompanion(
        res: ResourceManager,
        id: Identifier,
        suffix: String,
        w: Int,
        h: Int,
        fw: Int,
        fh: Int,
    ): CompanionImage? {
        val cid = id.withSuffix(suffix); if (companionFileIds?.let { cid !in it } == true) return null
        val file = conv(cid)
        return try {
            companionResource(res, conv(id), file)?.open()?.use(NativeImage::read)?.let { img ->
                fitCompanion(
                    img,
                    w,
                    h,
                    fw,
                    fh,
                    suffix == "_s",
                ).also {
                    if (it == null) logger.warn(
                        "Ignoring LabPBR texture {}: {}x{} != {}x{}",
                        file,
                        img.width,
                        img.height,
                        w,
                        h,
                    )
                }
            }
        } catch (e: Exception) {
            logger.warn("Ignoring unreadable LabPBR texture {}: {}", file, e.toString()); null
        }
    }

    private fun readImg(res: Resource, id: Identifier): NativeImage? = try {
        res.open().use(NativeImage::read)
    } catch (e: IOException) {
        logger.warn("Ignoring unreadable {}: {}", id, e.toString()); null
    }

    private fun companionResource(res: ResourceManager, baseFile: Identifier, file: Identifier): Resource? {
        val stack = res.getResourceStack(file); if (stack.isEmpty()) return null
        val basePack = res.getResource(baseFile).orElse(null)?.sourcePackId()
        return stack.firstOrNull { it.sourcePackId() == basePack } ?: res.getResource(file).orElse(null)
            ?.takeUnless { c -> res.getResourceStack(baseFile).any { it.sourcePackId() == c.sourcePackId() } }
    }

    private fun fitCompanion(img: NativeImage, w: Int, h: Int, fw: Int, fh: Int, isSpec: Boolean): CompanionImage? {
        if (img.width == w && img.height == h) return CompanionImage(img, false, isSpec)
        try {
            if (fw % img.width == 0 && fh % img.height == 0 && w % fw == 0 && h % fh == 0) {
                return CompanionImage(
                    NativeImage(w, h, false).also { out ->
                        for (y in 0..<h) for (x in 0..<w) out.setPixel(
                            x,
                            y,
                            img.getPixel((x % fw) * img.width / fw, (y % fh) * img.height / fh),
                        )
                    },
                    false,
                    isSpec,
                )
            }
            val ss = img.width / w; if (img.width % w == 0 && ss > 1 && img.height == ss * h) return CompanionImage(
                downsample(
                    img,
                    ss,
                    w,
                    h,
                    isSpec,
                ),
                true,
                isSpec,
            )
            val fs = img.width / fw; if (img.width % fw == 0 && fs > 1 && img.height == fs * fh && w % fw == 0 && h % fh == 0) {
                downsample(img, fs, fw, fh, isSpec).use { f ->
                    return CompanionImage(
                        NativeImage(
                            w,
                            h,
                            false,
                        ).also { t -> for (y in 0..<h) for (x in 0..<w) t.setPixel(x, y, f.getPixel(x % fw, y % fh)) },
                        true,
                        isSpec,
                    )
                }
            }
            return null
        } finally {
            img.close()
        }
    }

    private fun downsample(src: NativeImage, scale: Int, w: Int, h: Int, isSpec: Boolean): NativeImage =
        NativeImage(w, h, false).also { out ->
            val px = IntArray(scale * scale)
            for (y in 0..<h) for (x in 0..<w) {
                for (i in px.indices) px[i] = src.getPixel(x * scale + i % scale, y * scale + i / scale)
                    .let { if (isSpec) LabPbrAdapter.packMaterialArgb(it, true) else LabPbrAdapter.packNormalAoArgb(it) }
                out.setPixel(x, y, materialMipPixel(px, if (isSpec) MaterialMips.LINEAR else MaterialMips.NORMAL_AO))
            }
        }

    private class PendingSprite(
        val sprite: TextureAtlasSprite,
        val ax: Int,
        val ay: Int,
        val x: Int,
        val y: Int,
        val pad: Int,
        val fw: Int,
        val fh: Int,
        val anim: AnimationMetadataSection?,
        val matPixels: IntArray?,
        val glowsByAlpha: Boolean,
        var pbrIndex: Int = -1,
    )

    private class ScanResult(
        val id: Identifier,
        val sp: TextureAtlasSprite,
        val alpha: ShortArray,
        val translucent: Boolean,
        val pbr: PreparedPbrSprite?,
        val relief: ReliefAnalysis,
        val authoredGlow: ShortArray?,
        val pending: PendingSprite?,
    )

    private class StagedReload(
        val resources: ResourceManager,
        val spriteCount: Int,
        val atlasW: Int,
        val atlasH: Int,
        val maxMip: Int,
        val pbrSprites: ArrayList<PreparedPbrSprite>,
        val footprints: ArrayList<PbrSpriteFootprint>,
        val authoredCount: Int,
        val emission: EmissionTexels,
        val pending: HashMap<Identifier, PendingSprite>,
        val reliefCount: Int,
        val scanMs: Long,
    )

    private class ScanScratch {
        var base = IntArray(0)
        var normal = IntArray(0)
        var material = IntArray(0)
        var weights = FloatArray(0)
        fun ensure(n: Int) {
            if (base.size < n) {
                base = IntArray(n); normal = IntArray(n); material = IntArray(n); weights = FloatArray(n)
            }
        }
    }
}
