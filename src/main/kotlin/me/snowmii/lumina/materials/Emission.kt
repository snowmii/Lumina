package me.snowmii.lumina.materials

import net.fabricmc.fabric.api.client.renderer.v1.mesh.MutableQuadView
import net.minecraft.client.model.geom.builders.UVPair
import net.minecraft.client.renderer.block.BlockStateModelSet
import net.minecraft.client.renderer.block.FluidModel
import net.minecraft.client.renderer.block.FluidStateModelSet
import net.minecraft.client.renderer.block.dispatch.BlockStateModel
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart
import net.minecraft.client.renderer.texture.TextureAtlas
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import net.minecraft.client.resources.model.geometry.BakedQuad
import net.minecraft.core.Direction
import net.minecraft.resources.Identifier
import net.minecraft.util.LightCoordsUtil
import net.minecraft.util.RandomSource
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.MultifaceBlock
import net.minecraft.world.level.block.RenderShape
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.material.FluidState
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cbrt
import kotlin.math.ceil
import kotlin.math.pow
import kotlin.math.sqrt

internal const val ATLAS_EMISSION_LIT = 1
internal const val ATLAS_EMISSION_AUTHORED = 2
internal const val ATLAS_EMISSION_MASKED = 4
internal val SRGB_TO_LINEAR =
    FloatArray(256) { ch -> (ch / 255f).let { if (it <= 0.04045f) it / 12.92f else ((it + 0.055f) / 1.055f).pow(2.4f) } }

internal class EmissionTexels(val width: Int, val height: Int) {
    val emission = SparseAtlasTexels(width, height, 0)
    val glow = SparseAtlasTexels(width, height, 0)
    var glows = false
}

internal fun writeEmissionTexels(dst: EmissionTexels, ax: Int, ay: Int, fw: Int, fh: Int, glow: ShortArray, authored: Boolean) {
    val flags = if (authored) ATLAS_EMISSION_MASKED or ATLAS_EMISSION_AUTHORED else ATLAS_EMISSION_MASKED
    for (y in 0..<fh) for (x in 0..<fw) {
        val g = glow[y * fw + x].toInt() and 0xFFFF
        dst.emission[ax + x, ay + y] = if (g != 0) flags or ATLAS_EMISSION_LIT else flags
        dst.glow[ax + x, ay + y] = g
        if (g != 0) dst.glows = true
    }
}

internal fun glowTexel(argb: Int, pattern: Float): Int =
    java.lang.Float.floatToFloat16(((argb ushr 24 and 0xFF) / 255f) * linearPeak(argb) * pattern).toInt() and 0xFFFF

private fun linearPeak(argb: Int): Float =
    maxOf(SRGB_TO_LINEAR[argb ushr 16 and 0xFF], SRGB_TO_LINEAR[argb ushr 8 and 0xFF], SRGB_TO_LINEAR[argb and 0xFF])

/** Mean glow of each texel over every frame of a sprite sheet, so a texel lit in any frame counts as an emitter. */
internal fun glowAcrossFrames(pixels: IntArray, pattern: FloatArray, sheetW: Int, sheetH: Int, w: Int, h: Int): ShortArray {
    val columns = sheetW / w
    val rows = sheetH / h
    return ShortArray(w * h) { texel ->
        var sum = 0f
        for (row in 0..<rows) for (column in 0..<columns) {
            val i = (row * h + texel / w) * sheetW + column * w + texel % w
            sum += java.lang.Float.float16ToFloat(glowTexel(pixels[i], pattern[i]).toShort())
        }
        java.lang.Float.floatToFloat16(sum / (rows * columns))
    }
}

internal class ProjectedRadiantFlux {
    private var px = 0f
    private var nx = 0f
    private var py = 0f
    private var ny = 0f
    private var pz = 0f
    private var nz = 0f
    fun addQuad(v: FloatArray, g: Float) {
        if (g <= 0f) return
        val ax1 = v[3] - v[0]
        val ay1 = v[4] - v[1]
        val az1 = v[5] - v[2]
        val ax2 = v[6] - v[0]
        val ay2 = v[7] - v[1]
        val az2 = v[8] - v[2]
        val ax3 = v[9] - v[0]
        val ay3 = v[10] - v[1]
        val az3 = v[11] - v[2]
        add(
            0.5f * ((ay1 * az2 - az1 * ay2) + (ay2 * az3 - az2 * ay3)) * g,
            0.5f * ((az1 * ax2 - ax1 * az2) + (az2 * ax3 - ax2 * az3)) * g,
            0.5f * ((ax1 * ay2 - ay1 * ax2) + (ax2 * ay3 - ay2 * ax3)) * g,
        )
    }

    fun addUnitCube(g: Float) {
        if (g > 0f) {
            px += g; nx += g; py += g; ny += g; pz += g; nz += g
        }
    }

    private fun add(fx: Float, fy: Float, fz: Float) {
        if (fx > 0f) px += fx else nx -= fx; if (fy > 0f) py += fy else ny -= fy; if (fz > 0f) pz += fz else nz -= fz
    }

    fun peak(): Float = maxOf(px, nx, py, ny, pz, nz)
}

object Emission {
    const val MAX_BLOCK_LIGHT = 15
    const val MAX_BLOCK_LIGHT_F = MAX_BLOCK_LIGHT.toFloat()
    const val VERTEX_LIGHT_MASK = 0xF
    const val MAX_QUAD_RADIANCE = 65408f
    const val DEFAULT_AREA_SCALING = 0.65f
    @Volatile
    var emitterAreaScaling: Double = DEFAULT_AREA_SCALING.toDouble()
        set(value) {
            field = value; EmissiveSprites.refreshRadiances()
        }
    private val uvScratch = ThreadLocal.withInitial { FloatArray(BakedQuad.VERTEX_COUNT * 2) }
    @Volatile
    private var atlas = EmissionAtlas.EMPTY
    private val otherAtlases = ConcurrentHashMap<Identifier, EmissionAtlas>()
    /** Radiance of a white diffuse surface in full light. */
    const val FULLY_LIT_RADIANCE = (1.0 / PI).toFloat()
    val FULL_LEVEL_FACE_RADIANCE: Float = (1.0 / sqrt(2.0)).let { c -> (PI / (4.0 * c * atan(c))).toFloat() }

    internal fun setAtlas(texels: EmissionTexels, location: Identifier = TextureAtlas.LOCATION_BLOCKS) {
        if (location == TextureAtlas.LOCATION_BLOCKS) atlas = EmissionAtlas(texels) else otherAtlases[location] = EmissionAtlas(texels)
    }

    internal fun clearAtlas() {
        atlas = EmissionAtlas.EMPTY; otherAtlases.clear(); EmissiveSprites.clearRadiances()
    }

    fun quadEmits(uvs: FloatArray, meshEmission: Int): Boolean = quadEmits(atlas, uvs, meshEmission)
    private fun quadEmits(a: EmissionAtlas, uvs: FloatArray, meshEmission: Int): Boolean {
        if (a.width == 0) return meshEmission > 0
        var masked = false
        a.forEachSample(uvs, a.emission) { s ->
            val lit = (s and ATLAS_EMISSION_LIT) != 0
            if (meshEmission > 0) {
                if (lit) return true; if ((s and ATLAS_EMISSION_MASKED) != 0) masked = true
            } else if (lit && (s and ATLAS_EMISSION_AUTHORED) != 0) return true
        }
        return meshEmission > 0 && !masked
    }

    internal fun meanQuadGlow(uvs: FloatArray): Float = meanQuadGlow(atlas, uvs)
    private fun meanQuadGlow(atlas: EmissionAtlas, uvs: FloatArray): Float {
        var sum = 0f
        var count = 0
        atlas.forEachSample(uvs, atlas.glow) { sum += java.lang.Float.float16ToFloat(it.toShort()); count++ }
        return if (count > 0) sum / count else 0f
    }

    fun levelFaceRadiance(level: Int): Float = (level / MAX_BLOCK_LIGHT_F).let { FULL_LEVEL_FACE_RADIANCE * it * it }

    internal fun normalizedRadiance(
        level: Int,
        projectedFlux: Float,
        areaExponent: Float = emitterAreaScaling.toFloat(),
    ): Float =
        levelFaceRadiance(level).let { base ->
            if (projectedFlux <= 0f || areaExponent <= 0f) base else (base / projectedFlux.pow(
                areaExponent,
            )).coerceAtMost(MAX_QUAD_RADIANCE)
        }

    /** A block light level shown by faces of this [color]: a dark one does not swallow the light. */
    fun colouredFaceRadiance(level: Int, color: Int): Float = normalizedRadiance(level, linearPeak(color))

    /** The glow of anything without a block light level: a white diffuse surface lit this brightly, whatever its size. */
    fun diffuseGlow(brightness: Int): Float = brightness / MAX_BLOCK_LIGHT_F * FULLY_LIT_RADIANCE

    /** A block light level spread over the glowing parts of its block, whose [measured] radiance is 0 while unknown. */
    private fun levelGlow(level: Int, measured: Float, sheet: EmissionAtlas, uvs: FloatArray): Float = when {
        level <= 0 -> 0f
        measured > 0f -> measured
        else -> normalizedRadiance(level, meanQuadGlow(sheet, uvs))
    }

    /** [glow] is the light the quad was built with: its block's level, or more where the model marks it. */
    fun terrainQuadRadiance(uvs: FloatArray, glow: Int, state: BlockState): Float {
        if (!quadEmits(uvs, glow)) return 0f
        if (glow <= 0) return FULLY_LIT_RADIANCE
        return maxOf(
            levelGlow(state.lightEmission, EmissiveSprites.blockRadiance(state), atlas, uvs),
            if (glow > state.lightEmission) diffuseGlow(glow) else 0f,
        )
    }

    fun bakedQuadRadiance(quad: BakedQuad): Float = quad.materialInfo().let {
        maxOf(spriteRadiance(it.sprite(), unpackBakedQuadUvs(quad, uvScratch.get())), diffuseGlow(it.lightEmission()))
    }

    /** A sprite that only glowing blocks use brings their light level along. */
    internal fun spriteRadiance(sp: TextureAtlasSprite, uvs: FloatArray): Float {
        val location = sp.atlasLocation()
        val sheet = if (location == TextureAtlas.LOCATION_BLOCKS) atlas else otherAtlases[location] ?: EmissionAtlas.EMPTY
        val level = EmissiveSprites.exclusiveSpriteEmission(sp)
        if (level <= 0) return if (quadEmits(sheet, uvs, 0)) FULLY_LIT_RADIANCE else 0f
        return levelGlow(level, EmissiveSprites.exclusiveSpriteRadiance(sp), sheet, uvs)
    }

    internal fun unpackBakedQuadUvs(quad: BakedQuad, out: FloatArray): FloatArray = out.also {
        for (i in 0..<BakedQuad.VERTEX_COUNT) quad.packedUV(i)
            .let { uv -> it[i * 2] = UVPair.unpackU(uv); it[i * 2 + 1] = UVPair.unpackV(uv) }
    }

    /** Radiance of a surface drawn as lit by [packedLight], whatever light really reaches it. */
    fun drawnGlow(packedLight: Int): Float = diffuseGlow(maxOf(LightCoordsUtil.block(packedLight), LightCoordsUtil.sky(packedLight)))

    internal fun sheetGlows(location: Identifier): Boolean = otherAtlases.containsKey(location)

    internal fun sheetRadiance(location: Identifier, uvs: FloatArray): Float =
        otherAtlases[location]?.takeIf { quadEmits(it, uvs, 0) }?.let { FULLY_LIT_RADIANCE } ?: 0f

    @JvmStatic
    fun packVertexLight(packedLight: Int, emission: Int): Int =
        (packedLight and VERTEX_LIGHT_MASK.inv()) or emission.coerceIn(0, VERTEX_LIGHT_MASK)

    @JvmStatic
    fun unpackVertexLight(light: Short): Int = light.toInt() and VERTEX_LIGHT_MASK
    @JvmStatic
    fun blockSpriteEmission(state: BlockState?, sprite: TextureAtlasSprite?): Int =
        (state?.lightEmission ?: 0).let { if (it > 0 && EmissiveSprites.isEmissive(state!!, sprite)) it else 0 }

    @JvmStatic
    fun packIndigoQuadEmission(quad: MutableQuadView, blockState: BlockState) {
        val u = (quad.u(0) + quad.u(1) + quad.u(2) + quad.u(3)) * 0.25f
        val v = (quad.v(0) + quad.v(1) + quad.v(2) + quad.v(3)) * 0.25f
        val em =
            if (blockState.lightEmission > 0 && EmissiveSprites.isEmissive(blockState, u, v)) blockState.lightEmission else 0
        for (i in 0..<4) {
            val declared = if (quad.emissive()) MAX_BLOCK_LIGHT else LightCoordsUtil.block(quad.lightmap(i))
            quad.lightmap(i, packVertexLight(quad.lightmap(i), maxOf(em, declared)))
        }
    }

    private class EmissionAtlas(private val texels: EmissionTexels) {
        val width get() = texels.width
        val height get() = texels.height
        val emission get() = texels.emission
        val glow get() = texels.glow
        fun along(uvs: FloatArray, a: Int, b: Int) =
            ceil(maxOf(abs(uvs[b * 2] - uvs[a * 2]) * width, abs(uvs[b * 2 + 1] - uvs[a * 2 + 1]) * height)).toInt()
                .coerceIn(1, 16)

        inline fun forEachSample(uvs: FloatArray, pixels: SparseAtlasTexels, action: (Int) -> Unit) {
            if (width == 0) return
            val ns = along(uvs, 0, 1)
            val nt = along(uvs, 0, 3)
            for (j in 0..<nt) for (i in 0..<ns) {
                val s = (i + 0.5f) / ns
                val t = (j + 0.5f) / nt
                val u = (uvs[0] + (uvs[2] - uvs[0]) * s) * (1f - t) + (uvs[6] + (uvs[4] - uvs[6]) * s) * t
                val v = (uvs[1] + (uvs[3] - uvs[1]) * s) * (1f - t) + (uvs[7] + (uvs[5] - uvs[7]) * s) * t
                action(pixels[(u * width).toInt().coerceIn(0, width - 1), (v * height).toInt().coerceIn(0, height - 1)])
            }
        }

        companion object {
            val EMPTY = EmissionAtlas(EmissionTexels(0, 0))
        }
    }
}

/** [declared] are the sprites the model itself marks as glowing. */
class StateSprites<K>(val emitting: Boolean, val sprites: Set<K>, val declared: Set<K> = emptySet())

object EmissiveSpriteRule {
    internal fun <K> emissiveSprites(states: List<StateSprites<K>>, nonEmitting: Set<K>): List<Set<K>> = states.map { st ->
        if (!st.emitting) emptySet() else if (st.declared.isNotEmpty()) st.declared else st.sprites.filterTo(LinkedHashSet()) { it !in nonEmitting }.ifEmpty { st.sprites }
    }
}

object EmissiveSprites {
    private val SIDES: Array<Direction?> = arrayOf(null, *Direction.entries.toTypedArray())
    @Volatile
    private var snapshot: Snapshot? = null

    private class Snapshot(
        val table: Array<Array<TextureAtlasSprite>?>, val exEm: IdentityHashMap<TextureAtlasSprite, Int>,
        val levels: IntArray?, val fluxes: FloatArray?, val exFlux: IdentityHashMap<TextureAtlasSprite, Float>?,
        val blockRad: FloatArray?, val exRad: IdentityHashMap<TextureAtlasSprite, Float>?,
    ) {
        fun withoutRadiances() = Snapshot(table, exEm, null, null, null, null, null)
        fun withRadiances(): Snapshot {
            val f = fluxes ?: return this
            val l = levels ?: return this
            val rads = FloatArray(f.size) { id -> if (f[id] > 0f) Emission.normalizedRadiance(l[id], f[id]) else 0f }
            val er = IdentityHashMap<TextureAtlasSprite, Float>(exFlux?.size ?: 0)
            exFlux?.forEach { (sp, flux) ->
                (exEm[sp] ?: 0).takeIf { it > 0 && flux > 0f }?.let { er[sp] = Emission.normalizedRadiance(it, flux) }
            }
            return Snapshot(table, exEm, l, f, exFlux, rads, er)
        }
    }

    internal fun clearRadiances() {
        snapshot = snapshot?.withoutRadiances()
    }

    internal fun refreshRadiances() {
        snapshot = snapshot?.withRadiances()
    }

    @JvmStatic
    fun blockRadiance(state: BlockState?): Float = state?.let { snapshot?.blockRad?.getOrNull(Block.getId(it)) } ?: 0f
    @JvmStatic
    fun exclusiveSpriteRadiance(sprite: TextureAtlasSprite?): Float = sprite?.let { snapshot?.exRad?.get(it) } ?: 0f
    @JvmStatic
    fun exclusiveSpriteEmission(sprite: TextureAtlasSprite?): Int = sprite?.let { snapshot?.exEm?.get(it) } ?: 0
    @JvmStatic
    fun isEmissive(state: BlockState, sprite: TextureAtlasSprite?): Boolean = glows(state) { it === sprite }
    @JvmStatic
    fun isEmissive(state: BlockState, u: Float, v: Float): Boolean = glows(state) { u in it.u0..it.u1 && v in it.v0..it.v1 }

    /** Whether the block's own faces give out its light level. If not, something else has to. */
    fun showsLight(state: BlockState): Boolean =
        snapshot?.table?.let { it.getOrNull(Block.getId(state)) != null } ?: (state.renderShape == RenderShape.MODEL)

    private inline fun glows(state: BlockState, match: (TextureAtlasSprite) -> Boolean): Boolean =
        snapshot?.table?.let { it.getOrNull(Block.getId(state))?.any(match) == true } ?: true

    @JvmStatic
    fun rebuild(blocks: BlockStateModelSet, fluids: FluidStateModelSet) {
        val count = Block.BLOCK_STATE_REGISTRY.size()
        val mCache = IdentityHashMap<BlockStateModel, Set<TextureAtlasSprite>>()
        val fCache = IdentityHashMap<FluidModel, Set<TextureAtlasSprite>>()
        val dCache = IdentityHashMap<BlockStateModel, Set<TextureAtlasSprite>>()
        val rng = RandomSource.create(0L)
        val states = ArrayList<StateSprites<TextureAtlasSprite>>(count)
        val nonEm = HashSet<TextureAtlasSprite>()
        val levels = IntArray(count)
        for (id in 0..<count) {
            val st = Block.BLOCK_STATE_REGISTRY.byId(id)
            val emptyMf = st != null && st.block is MultifaceBlock && Direction.entries.none { MultifaceBlock.hasFace(st, it) }
            val sps = if (st == null || emptyMf) emptySet() else stateSprites(st, blocks, fluids, mCache, fCache, rng)
            levels[id] = st?.lightEmission ?: 0
            states += StateSprites(levels[id] > 0, sps, if (st == null || emptyMf || st.renderShape != RenderShape.MODEL) emptySet() else dCache.getOrPut(blocks.get(st)) { declaredSprites(blocks.get(st), rng) })
            if (levels[id] <= 0) nonEm += sps
        }
        val glowing = EmissiveSpriteRule.emissiveSprites(states, nonEm)
        val emIds = HashSet<Identifier>()
        for (id in 0..<count) if (levels[id] > 0) glowing[id].forEach { emIds += it.contents().name() }
        BlockAtlasIngest.applyInferredEmissions(emIds, states.flatMapTo(HashSet()) { st -> st.sprites.map { it.contents().name() } })
        val exEm = IdentityHashMap<TextureAtlasSprite, Int>()
        val exFlux = IdentityHashMap<TextureAtlasSprite, Float>()
        val fluxes = FloatArray(count)
        val table = arrayOfNulls<Array<TextureAtlasSprite>>(count)
        val parts = ArrayList<BlockStateModelPart>()
        val verts = FloatArray(BakedQuad.VERTEX_COUNT * 3)
        val uvs = FloatArray(BakedQuad.VERTEX_COUNT * 2)
        for (id in 0..<count) {
            val set = glowing[id].takeIf { it.isNotEmpty() } ?: continue
            table[id] = set.toTypedArray()
            val flux = Block.BLOCK_STATE_REGISTRY.byId(id)
                ?.let { stateFlux(it, levels[id], set, blocks, fluids, parts, verts, uvs, rng) } ?: 0f
            fluxes[id] = flux
            for (sp in set) if (sp !in nonEm) {
                val prev = exEm[sp] ?: 0
                if (levels[id] > prev) {
                    exEm[sp] = levels[id]; if (flux > 0f) exFlux[sp] = flux else exFlux.remove(sp)
                } else if (levels[id] == prev && flux > 0f && (exFlux[sp] == null || flux < exFlux[sp]!!)) exFlux[sp] = flux
            }
        }
        snapshot = Snapshot(table, exEm, levels, fluxes, exFlux, null, null).withRadiances()
    }

    private fun stateFlux(
        st: BlockState, lv: Int, glowing: Set<TextureAtlasSprite>, blocks: BlockStateModelSet, fluids: FluidStateModelSet,
        parts: ArrayList<BlockStateModelPart>, verts: FloatArray, uvs: FloatArray, rng: RandomSource,
    ): Float {
        val flux = ProjectedRadiantFlux()
        if (st.renderShape == RenderShape.MODEL) {
            parts.clear(); rng.setSeed(0L); blocks.get(st).collectParts(rng, parts)
            for (part in parts) for (side in SIDES) for (q in part.getQuads(side)) {
                if (q.materialInfo().sprite() !in glowing) continue
                Emission.unpackBakedQuadUvs(q, uvs)
                if (!Emission.quadEmits(uvs, lv)) continue
                for (c in 0..<BakedQuad.VERTEX_COUNT) q.position(c)
                    .let { p -> verts[c * 3] = p.x(); verts[c * 3 + 1] = p.y(); verts[c * 3 + 2] = p.z() }
                flux.addQuad(verts, Emission.meanQuadGlow(uvs))
            }
        }
        st.fluidState.takeIf(::shines)?.let { fl ->
            val sp = fluids.get(fl).stillMaterial().sprite()
            if (sp in glowing) {
                uvs[0] = sp.u0; uvs[1] = sp.v0; uvs[2] = sp.u1; uvs[3] = sp.v0
                uvs[4] = sp.u1; uvs[5] = sp.v1; uvs[6] = sp.u0; uvs[7] = sp.v1
                flux.addUnitCube(Emission.meanQuadGlow(uvs))
            }
        }
        return flux.peak()
    }

    private fun shines(fluid: FluidState) = !fluid.isEmpty && fluid.createLegacyBlock().lightEmission > 0

    private fun declaredSprites(model: BlockStateModel, rng: RandomSource): Set<TextureAtlasSprite> =
        LinkedHashSet<TextureAtlasSprite>().also { set ->
            forEachQuad(model, rng) { if (it.materialInfo().lightEmission() > 0) set += it.materialInfo().sprite() }
        }

    private inline fun forEachQuad(model: BlockStateModel, rng: RandomSource, action: (BakedQuad) -> Unit) {
        val parts = ArrayList<BlockStateModelPart>()
        for (seed in 0L..<16L) {
            parts.clear(); rng.setSeed(seed); model.collectParts(rng, parts)
            for (part in parts) for (side in SIDES) for (quad in part.getQuads(side)) action(quad)
        }
    }

    private fun stateSprites(
        st: BlockState,
        blocks: BlockStateModelSet,
        fluids: FluidStateModelSet,
        mCache: IdentityHashMap<BlockStateModel, Set<TextureAtlasSprite>>,
        fCache: IdentityHashMap<FluidModel, Set<TextureAtlasSprite>>,
        rng: RandomSource,
    ): Set<TextureAtlasSprite> = LinkedHashSet<TextureAtlasSprite>().apply {
        if (st.renderShape == RenderShape.MODEL) addAll(
            mCache.getOrPut(blocks.get(st)) {
                LinkedHashSet<TextureAtlasSprite>().also { set -> forEachQuad(blocks.get(st), rng) { set += it.materialInfo().sprite() } }
            },
        )
        if (!st.fluidState.isEmpty && (st.lightEmission <= 0 || shines(st.fluidState))) fluids.get(st.fluidState).let { m ->
            addAll(
                fCache.getOrPut(m) {
                    LinkedHashSet<TextureAtlasSprite>(3).apply {
                        m.stillMaterial().let { add(it.sprite()) }; m.flowingMaterial()
                            .let { add(it.sprite()) }; m.overlayMaterial()?.let { add(it.sprite()) }
                    }
                },
            )
        }
    }
}

internal class EmissionInferenceScratch {
    val indices = IntArray(256)
    val ls = FloatArray(256)
    val `as` = FloatArray(256)
    val bs = FloatArray(256)
    val cluster = ByteArray(256)
    val cL = FloatArray(3)
    val cA = FloatArray(3)
    val cB = FloatArray(3)
    val cCount = IntArray(3)
    val triL = FloatArray(3)
    val triA = FloatArray(3)
    val triB = FloatArray(3)
    val triCount = IntArray(3)
    val sL = FloatArray(3)
    val sA = FloatArray(3)
    val sB = FloatArray(3)
}

private const val HK_W = 0.75f
private const val TRI_C_GAP = 0.14f
private const val SOFT_MARGIN = 0.25f

internal fun inferEmissionWeights(
    argb: IntArray,
    outWeights: FloatArray,
    pixelCount: Int = argb.size,
    s: EmissionInferenceScratch = EmissionInferenceScratch(),
) {
    var visible = 0; for (i in 0..<pixelCount) if (argb[i] ushr 24 != 0) visible++
    if (visible == 0) {
        outWeights.fill(0f, 0, pixelCount); return
    }
    val step = maxOf(1, (visible + 255) / 256)
    var n = 0
    var seen = 0
    var seed0 = 0
    var minHk = Float.POSITIVE_INFINITY
    var maxCSq = 0f
    for (i in 0..<pixelCount) {
        val px = argb[i]; if (px ushr 24 == 0 || seen++ % step != 0 || n >= 256) continue
        toOklab(px) { l, a, b ->
            s.indices[n] = i; s.ls[n] = l; s.`as`[n] = a; s.bs[n] = b
            val cSq = a * a + b * b; if (cSq > maxCSq) maxCSq = cSq
            val hk = l + HK_W * sqrt(cSq); if (hk < minHk) {
            minHk = hk; seed0 = n
        }
            n++
        }
    }
    val exact = step == 1 && n == visible
    if (runKMeans(2, seed0, n, s, s.cL, s.cA, s.cB, s.cCount) < 2) {
        for (i in 0..<pixelCount) outWeights[i] = if (argb[i] ushr 24 != 0) 1f else 0f; return
    }
    val c0 = hypot2(s.cA[0], s.cB[0])
    val c1 = hypot2(s.cA[1], s.cB[1])
    val hk0 = s.cL[0] + HK_W * c0
    val hk1 = s.cL[1] + HK_W * c1
    val lit2 = if (hk1 >= hk0) 1 else 0
    val host2 = 1 - lit2
    var emitMask = 1 shl lit2
    var hostMask = 1 shl host2
    var useTri = false
    if (maxCSq >= TRI_C_GAP * TRI_C_GAP && runKMeans(3, seed0, n, s, s.triL, s.triA, s.triB, s.triCount) == 3) {
        val tc = FloatArray(3) { hypot2(s.triA[it], s.triB[it]) }
        val thk = FloatArray(3) { s.triL[it] + HK_W * tc[it] }
        val o = intArrayOf(0, 1, 2)
        if (thk[o[0]] > thk[o[1]]) {
            val t = o[0]; o[0] = o[1]; o[1] = t
        }
        if (thk[o[1]] > thk[o[2]]) {
            val t = o[1]; o[1] = o[2]; o[2] = t
        }
        if (thk[o[0]] > thk[o[1]]) {
            val t = o[0]; o[0] = o[1]; o[1] = t
        }
        val d = o[0]
        val m = o[1]
        val l = o[2]
        val cosMl = (s.triA[m] * s.triA[l] + s.triB[m] * s.triB[l]) / (tc[m] * tc[l]).coerceAtLeast(1e-6f)
        val neutralFrame = tc[l] - tc[m] >= TRI_C_GAP && tc[m] < TRI_C_GAP && thk[l] - thk[m] >= 0.08f && s.triL[m] < 0.90f
        val hueSmall =
            tc[m] >= TRI_C_GAP && cosMl <= 0.92f && thk[l] - thk[m] >= 0.26f && s.triL[l] - s.triL[m] >= 0.20f && tc[l] - tc[m] >= 0.05f && s.triCount[l] < s.triCount[m]
        val smallCore = s.triCount[l] < n * 0.08f && thk[m] - thk[d] >= 0.25f && tc[m] - tc[d] >= 0.15f
        if (neutralFrame || hueSmall || smallCore) {
            useTri = true
            for (j in 0..<3) {
                s.cL[j] = s.triL[j]; s.cA[j] = s.triA[j]; s.cB[j] = s.triB[j]
            }
            emitMask = if (neutralFrame || hueSmall) 1 shl l else (1 shl l) or (1 shl m)
            hostMask = if (neutralFrame || hueSmall) (1 shl d) or (1 shl m) else 1 shl d
        }
    }
    if (!useTri) {
        val cDist = hypot2(s.cA[lit2] - s.cA[host2], s.cB[lit2] - s.cB[host2])
        if (abs(hk1 - hk0) < 0.16f && cDist < 0.28f) {
            for (i in 0..<pixelCount) outWeights[i] = if (argb[i] ushr 24 != 0) 1f else 0f; return
        }
        val litC = if (lit2 == 1) c1 else c0
        val hostC = if (host2 == 1) c1 else c0
        val litHk = if (lit2 == 1) hk1 else hk0
        val hostHk = if (host2 == 1) hk1 else hk0
        val dL = s.cL[lit2] - s.cL[host2]
        val dC = litC - hostC
        val sameHue = s.cA[lit2] * s.cA[host2] + s.cB[lit2] * s.cB[host2] >= 0f || litC < 0.08f || hostC < 0.08f
        if (dL > 0.10f && s.cL[host2] >= 0.45f && hostHk >= 0.56f && sameHue && dC <= 0.06f &&
            ((dC < -0.025f && (dC < -0.05f || cDist <= 0.28f * dL || hostC >= 0.28f)) || (cDist <= 0.28f * dL && valleyShare(
                n,
                s,
                lit2,
                host2,
            ) >= 0.025f))
        ) {
            val lo = hostHk * 0.60f
            val inv = 1f / (litHk - lo).coerceAtLeast(1e-4f)
            if (exact) {
                outWeights.fill(0f, 0, pixelCount)
                for (i in 0..<n) outWeights[s.indices[i]] = smoothstep((s.ls[i] + HK_W * hypot2(s.`as`[i], s.bs[i]) - lo) * inv)
            } else for (i in 0..<pixelCount) outWeights[i] =
                if (argb[i] ushr 24 == 0) 0f else smoothstep((pixelHk(argb[i]) - lo) * inv)
            return
        }
    }
    val k = if (useTri) 3 else 2
    if (exact) {
        outWeights.fill(0f, 0, pixelCount)
        for (i in 0..<n) outWeights[s.indices[i]] = softWeight(s.ls[i], s.`as`[i], s.bs[i], k, emitMask, hostMask, s)
    } else for (i in 0..<pixelCount) {
        if (argb[i] ushr 24 == 0) outWeights[i] = 0f else toOklab(argb[i]) { l, a, b ->
            outWeights[i] = softWeight(l, a, b, k, emitMask, hostMask, s)
        }
    }
}

private fun runKMeans(
    k: Int,
    seed0: Int,
    n: Int,
    s: EmissionInferenceScratch,
    cL: FloatArray,
    cA: FloatArray,
    cB: FloatArray,
    cCount: IntArray,
): Int {
    cL[0] = s.ls[seed0]; cA[0] = s.`as`[seed0]; cB[0] = s.bs[seed0]
    var actual = 1
    while (actual < k) {
        var best = -1
        var bestD = 0f
        for (i in 0..<n) {
            var d = Float.POSITIVE_INFINITY; for (c in 0..<actual) d =
                minOf(d, distSq(s.ls[i], s.`as`[i], s.bs[i], cL[c], cA[c], cB[c]))
            if (d > bestD) {
                bestD = d; best = i
            }
        }
        if (best < 0 || bestD < 1e-6f) break
        cL[actual] = s.ls[best]; cA[actual] = s.`as`[best]; cB[actual] = s.bs[best]; actual++
    }
    if (actual < k) return actual
    s.cluster.fill(-1, 0, n)
    repeat(12) {
        var changed = false
        s.sL.fill(0f, 0, k); s.sA.fill(0f, 0, k); s.sB.fill(0f, 0, k); cCount.fill(0, 0, k)
        for (i in 0..<n) {
            var best = 0
            var bestD = distSq(s.ls[i], s.`as`[i], s.bs[i], cL[0], cA[0], cB[0])
            for (c in 1..<k) distSq(s.ls[i], s.`as`[i], s.bs[i], cL[c], cA[c], cB[c]).takeIf { it < bestD }
                ?.let { bestD = it; best = c }
            if (s.cluster[i].toInt() != best) {
                s.cluster[i] = best.toByte(); changed = true
            }
            s.sL[best] += s.ls[i]; s.sA[best] += s.`as`[i]; s.sB[best] += s.bs[i]; cCount[best]++
        }
        if ((0..<k).any { cCount[it] == 0 }) return 1
        for (c in 0..<k) {
            cL[c] = s.sL[c] / cCount[c]; cA[c] = s.sA[c] / cCount[c]; cB[c] = s.sB[c] / cCount[c]
        }
        if (!changed) return k
    }
    return k
}

private fun softWeight(l: Float, a: Float, b: Float, k: Int, emitMask: Int, hostMask: Int, s: EmissionInferenceScratch): Float {
    var dE = Float.POSITIVE_INFINITY
    var dH = Float.POSITIVE_INFINITY
    for (j in 0..<k) distSq(l, a, b, s.cL[j], s.cA[j], s.cB[j]).let { d ->
        if ((emitMask and (1 shl j)) != 0) dE = minOf(dE, d); if ((hostMask and (1 shl j)) != 0) dH = minOf(dH, d)
    }
    val de = sqrt(dE)
    val dh = sqrt(dH)
    val den = dh + de
    return if (den <= 1e-6f) 1f else smoothstep((dh - de) / den / SOFT_MARGIN)
}

private fun valleyShare(n: Int, s: EmissionInferenceScratch, lit: Int, host: Int): Float {
    var mid = 0
    for (i in 0..<n) {
        val de = sqrt(distSq(s.ls[i], s.`as`[i], s.bs[i], s.cL[lit], s.cA[lit], s.cB[lit]))
        val dh = sqrt(distSq(s.ls[i], s.`as`[i], s.bs[i], s.cL[host], s.cA[host], s.cB[host]))
        if (dh + de > 1e-6f && abs(dh - de) < SOFT_MARGIN * (dh + de)) mid++
    }
    return mid.toFloat() / n
}

private fun smoothstep(v: Float) = v.coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
private fun hypot2(a: Float, b: Float) = sqrt(a * a + b * b)
private fun distSq(l0: Float, a0: Float, b0: Float, l1: Float, a1: Float, b1: Float) =
    (l0 - l1) * (l0 - l1) + (a0 - a1) * (a0 - a1) + (b0 - b1) * (b0 - b1)

private fun pixelHk(px: Int): Float {
    var r = 0f; toOklab(px) { l, a, b -> r = l + HK_W * hypot2(a, b) }; return r
}

private inline fun toOklab(px: Int, out: (Float, Float, Float) -> Unit) {
    val r = SRGB_TO_LINEAR[px ushr 16 and 255]
    val g = SRGB_TO_LINEAR[px ushr 8 and 255]
    val b = SRGB_TO_LINEAR[px and 255]
    val l = cbrt(0.4122214708f * r + 0.5363325363f * g + 0.0514459929f * b)
    val m = cbrt(0.2119034982f * r + 0.6806995451f * g + 0.1073969566f * b)
    val s = cbrt(0.0883024619f * r + 0.2817188376f * g + 0.6299787005f * b)
    out(
        0.2104542553f * l + 0.7936177850f * m - 0.0040720468f * s,
        (1.9779984951f * l - 2.4285922050f * m + 0.4505937099f * s) * 2f,
        (0.0259040371f * l + 0.7827717662f * m - 0.8086757660f * s) * 2f,
    )
}
