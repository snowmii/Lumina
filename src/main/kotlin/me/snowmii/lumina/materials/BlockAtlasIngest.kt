package me.snowmii.lumina.materials

import com.mojang.blaze3d.platform.NativeImage
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.mixin.accessor.SpriteContentsAccessor
import me.snowmii.lumina.vk.VulkanContext
import net.minecraft.client.renderer.texture.SpriteLoader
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
    private val waterIds =
        setOf("water_still", "water_flow", "water_overlay").mapTo(HashSet()) { Identifier.withDefaultNamespace("block/$it") }
    private val generation = AtomicLong()

    @Volatile
    var clearGlassTranslucent: Boolean? = null; private set

    @Volatile
    private var companionSpriteIds: Set<Identifier>? = null
    @Volatile
    private var companionFileIds: Set<Identifier>? = null
    private var animatedBounds = emptyList<IntArray>()
    @Volatile
    var reliefSprites: ReliefSpriteTable = ReliefSpriteTable.EMPTY; private set

    @Volatile
    var reliefDepth: Float = DEFAULT_FALLBACK_RELIEF_DEPTH; private set
    var animationTick = 0L; private set
    var reloadRevision = 0L; private set
    private var stagedReload: StagedReload? = null

    internal val isUploaded: Boolean get() = atlas.textureView != null && atlas.lookupView != null
    val textureView: GpuTextureView?
        get() {
            flushStagedUploadIfNeeded(); return atlas.textureView
        }
    internal val lookupView: GpuTextureView?
        get() {
            flushStagedUploadIfNeeded(); return atlas.lookupView
        }
    internal val atlasInfo: MaterialAtlasUniform?
        get() {
            flushStagedUploadIfNeeded(); return atlas.atlasInfo
        }

    internal fun animatesPixels(x: Int, y: Int, w: Int, h: Int): Boolean =
        animatedBounds.any { it[0] < x + w && x < it[2] && it[1] < y + h && y < it[3] }

    internal fun mayHaveCompanion(resources: ResourceManager, id: Identifier): Boolean =
        companionSpriteIds?.let { id in it } ?: (companionResource(
            resources,
            conv(id),
            conv(id.withSuffix("_n")),
        ) != null || companionResource(resources, conv(id), conv(id.withSuffix("_s"))) != null)

    internal fun loadCompanionPair(resources: ResourceManager, id: Identifier, w: Int, h: Int, fw: Int, fh: Int) =
        loadCompanion(resources, id, "_n", w, h, fw, fh) to loadCompanion(resources, id, "_s", w, h, fw, fh)

    internal class CompanionImage(val image: NativeImage, val packed: Boolean) : AutoCloseable {
        override fun close() = image.close()
    }

    private fun conv(id: Identifier) = SpriteSource.TEXTURE_ID_CONVERTER.idToFile(id)

    fun reload(resources: ResourceManager, blocks: SpriteLoader.Preparations, waitForRenderPearl: () -> Unit) {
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
        companionSpriteIds = bases; companionFileIds = files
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
            if (sp.isAnimated || r.pbr?.animation != null) animated += intArrayOf(ax, ay, ax + fw, ay + fh)
            if (r.id == clearGlassId) glass = r.translucent
            var idx = 0; for (y in 0..<fh) for (x in 0..<fw) alphaTexels[ax + x, ay + y] = r.alpha[idx++].toInt() and 0xFFFF
            if (r.authPx != null && r.authW != null) {
                writeEmissionTexels(emission, ax, ay, fw, fw, fh, r.authPx, r.authW, true); authoredCount++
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
        animatedBounds = animated; reliefSprites = ReliefSpriteTable.of(atlasW, atlasH, reliefEntries)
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
            waitForRenderPearl,
        )
    }

    internal fun applyInferredEmissions(emittingSpriteIds: Set<Identifier>) {
        val staged = stagedReload ?: return; stagedReload = null
        var inferred = 0
        if (emittingSpriteIds.isNotEmpty()) {
            val scratch = ScanScratch()
            val inferScratch = EmissionInferenceScratch()
            val mip = IntArray(4)
            var weights = FloatArray(0)
            var matOut = IntArray(0)
            var extraAnim: ArrayList<IntArray>? = null
            for (id in emittingSpriteIds) {
                val sp = staged.pending[id] ?: continue
                val (sw, sh) = loadSpritePixels(staged.resources, id, sp.sprite, sp.fw, sp.fh, scratch)
                val count = sw * sh; if (count <= 0) continue
                if (weights.size < count) weights = FloatArray(count); if (matOut.size < count) matOut = IntArray(count)
                inferEmissionWeights(scratch.base, weights, count, inferScratch)
                writeEmissionTexels(staged.emission, sp.ax, sp.ay, sw, sp.fw, sp.fh, scratch.base, weights, false)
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
                        (extraAnim ?: ArrayList(animatedBounds).also { extraAnim = it }) += intArrayOf(
                            sp.ax,
                            sp.ay,
                            sp.ax + sp.fw,
                            sp.ay + sp.fh,
                        )
                    }
                }
                inferred++
            }
            extraAnim?.let { animatedBounds = it }
        }
        if (inferred > 0) Emission.setAtlas(staged.emission); uploadStaged(staged, inferred)
    }

    private fun flushStagedUploadIfNeeded() {
        stagedReload?.let { stagedReload = null; uploadStaged(it, 0) }
    }

    private fun uploadStaged(s: StagedReload, inferred: Int) {
        if (VulkanContext.getCurrent() == null) return
        val t0 = System.nanoTime()
        val packing = PbrAtlasPacking.create(s.atlasW, s.atlasH, s.maxMip, s.footprints)
        if (packing != null) atlas.upload(
            s.atlasW, s.atlasH, s.maxMip, packing,
            s.pbrSprites.map { sp ->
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
                } ?: sp
            },
            s.waitForRenderPearl,
        )
        reloadRevision++
        logger.info(
            "Ingested {} sprites ({} PBR -> {}, {}x{}, {} authored + {} inferred, {} relief, depth {} m) in {} + {} ms",
            s.spriteCount,
            s.pbrSprites.size,
            packing?.let { "${it.width}x${it.height}" } ?: "none",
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
        generation.incrementAndGet(); companionSpriteIds = null; companionFileIds = null; stagedReload = null
        atlas.close(); Emission.clearAtlas(); animatedBounds = emptyList(); reliefSprites = ReliefSpriteTable.EMPTY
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
                null,
                pendingOf(resources, id, sp, atlasW, atlasH, fw, fh, h, count, null),
            )
            val anim = loadAnim(resources, id, h, fh)
            var maxEm = 0
            for (i in 0..<count) {
                val x = i % w
                val y = i / w
                s.normal[i] =
                    nSrc?.let { val p = it.image.getPixel(x, y); if (it.packed) p else LabPbrAdapter.packNormalAoArgb(p) }
                        ?: DEFAULT_NORMAL_AO
                val m =
                    sSrc?.let { val p = it.image.getPixel(x, y); if (it.packed) p else LabPbrAdapter.packMaterialArgb(p, true) }
                        ?: DEFAULT_MATERIAL
                s.material[i] = m
                val em = m ushr 8 and 255
                if (em != EMISSION_UNMAPPED && em > maxEm) maxEm = em
                s.weights[i] = if (sSrc != null && em != EMISSION_UNMAPPED) em / EMISSION_AUTHORED_MAX.toFloat() else 0f
            }
            neutralizeTransparentTexels(s.normal, s.material, s.base, count)
            val nChain = buildRawMipChain(s.normal, w, h, fw, fh, maxMip, MaterialMips.NORMAL_AO, mip, nSrc == null, water)
            val mChain = buildRawMipChain(s.material, w, h, fw, fh, maxMip, MaterialMips.LINEAR, mip, sSrc == null, false)
            val relief = if (nSrc != null && !water) analyzeReliefSurface(s.normal, w, fw, fh) else ReliefAnalysis.NONE
            val authPx = if (maxEm > 0) IntArray(fw * fh).also {
                for (y in 0..<fh) s.base.copyInto(
                    it,
                    y * fw,
                    y * w,
                    y * w + fw,
                )
            } else null
            val authW = if (maxEm > 0) FloatArray(fw * fh).also {
                for (y in 0..<fh) s.weights.copyInto(
                    it,
                    y * fw,
                    y * w,
                    y * w + fw,
                )
            } else null
            val pending =
                if (maxEm == 0) pendingOf(resources, id, sp, atlasW, atlasH, fw, fh, h, count, anim, s.material) else null
            return ScanResult(
                id,
                sp,
                alpha,
                translucent,
                PreparedPbrSprite(id, sp.x, sp.y, (sp.u0 * atlasW - sp.x).roundToInt(), nChain, mChain, anim),
                relief,
                authPx,
                authW,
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
        h: Int,
        count: Int,
        anim: AnimationMetadataSection?,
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
                anim ?: loadAnim(res, id, h, fh),
                mat?.copyOf(count),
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

    private fun writeEmissionTexels(
        dst: EmissionTexels,
        ax: Int,
        ay: Int,
        sw: Int,
        fw: Int,
        fh: Int,
        px: IntArray,
        w: FloatArray,
        authored: Boolean,
    ) {
        val flags = if (authored) ATLAS_EMISSION_MASKED or ATLAS_EMISSION_AUTHORED else ATLAS_EMISSION_MASKED
        for (y in 0..<fh) for (x in 0..<fw) {
            val i = y * sw + x
            val g = glowTexel(px[i], w[i])
            dst.emission[ax + x, ay + y] =
                flags or if (if (authored) g != 0 else w[i] > 0f && (px[i] ushr 24) > 0) ATLAS_EMISSION_LIT else 0
            dst.glow[ax + x, ay + y] = g
        }
    }

    private fun loadAnim(res: ResourceManager, id: Identifier, h: Int, fh: Int): AnimationMetadataSection? =
        if (h <= fh) null else res.getResource(conv(id)).orElse(null)?.metadata()?.getSection(AnimationMetadataSection.TYPE)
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

    private fun buildRawMipChain(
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
        val frames = if (fh > 0) h / fh else 1
        val single =
            frames <= 1 || constant || (1..<frames).all { f -> (0..<fh).all { y -> (0..<fw).all { x -> pixels[(f * fh + y) * w + x] == pixels[y * w + x] } } }
        val w0 = if (single) fw else w
        val h0 = if (single) fh else h
        val l0 = IntArray(w0 * h0).also { for (y in 0..<h0) pixels.copyInto(it, y * w0, y * w, y * w + w0) }
        if (water && !constant) centerWaterNormalFrames(l0, w0, h0, fw, fh)
        val levels = Array(maxMip + 1) { l0 }
        val ws = IntArray(maxMip + 1) { w0 }
        val hs = IntArray(maxMip + 1) { h0 }
        for (lv in 1..maxMip) {
            val src = levels[lv - 1]
            val sw = ws[lv - 1]
            val sh = hs[lv - 1]
            val mw = maxOf(1, sw shr 1)
            val mh = maxOf(1, sh shr 1)
            levels[lv] = IntArray(mw * mh).also { out ->
                if (constant) out.fill(l0[0]) else {
                    for (y in 0..<mh) for (x in 0..<mw) {
                        val r0 = (y shl 1) * sw
                        val r1 = minOf((y shl 1) + 1, sh - 1) * sw
                        val sx = x shl 1
                        val sx1 = minOf(sx + 1, sw - 1)
                        mip[0] = src[r0 + sx]; mip[1] = src[r0 + sx1]; mip[2] = src[r1 + sx]; mip[3] =
                            src[r1 + sx1]; out[y * mw + x] = materialMipPixel(mip, kind)
                    }
                    if (water) centerWaterNormalFrames(out, mw, mh, maxOf(1, fw shr lv), maxOf(1, fh shr lv))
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
        if (img.width == w && img.height == h) return CompanionImage(img, false)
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
        var pbrIndex: Int = -1,
    )

    private class ScanResult(
        val id: Identifier,
        val sp: TextureAtlasSprite,
        val alpha: ShortArray,
        val translucent: Boolean,
        val pbr: PreparedPbrSprite?,
        val relief: ReliefAnalysis,
        val authPx: IntArray?,
        val authW: FloatArray?,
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
        val waitForRenderPearl: () -> Unit,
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
