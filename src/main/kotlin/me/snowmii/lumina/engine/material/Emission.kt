package me.snowmii.lumina.engine.material

import me.snowmii.lumina.engine.material.labpbr.SRGB_TO_LINEAR
import me.snowmii.lumina.engine.material.opacity.SparseAtlasTexels
import me.snowmii.lumina.mixin.accessor.EntityRendererInvoker
import me.snowmii.lumina.setting.LuminaConfig
import net.fabricmc.fabric.api.client.renderer.v1.mesh.MutableQuadView
import net.minecraft.client.renderer.block.BlockStateModelSet
import net.minecraft.client.renderer.block.FluidModel
import net.minecraft.client.renderer.block.FluidStateModelSet
import net.minecraft.client.renderer.block.dispatch.BlockStateModel
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart
import net.minecraft.client.renderer.entity.DisplayRenderer
import net.minecraft.client.renderer.entity.EntityRenderDispatcher
import net.minecraft.client.renderer.entity.state.DisplayEntityRenderState
import net.minecraft.client.renderer.entity.state.EntityRenderState
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import net.minecraft.client.resources.model.geometry.BakedQuad
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.util.LightCoordsUtil
import net.minecraft.util.RandomSource
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.MultifaceBlock
import net.minecraft.world.level.block.RenderShape
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.material.FluidState
import java.util.*
import net.minecraft.client.model.geom.builders.UVPair
import net.minecraft.client.renderer.texture.TextureAtlas
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.pow
import kotlin.math.sqrt

internal const val ATLAS_EMISSION_LIT = 1
internal const val ATLAS_EMISSION_AUTHORED = 2
internal const val ATLAS_EMISSION_MASKED = 4
internal const val GLOW_SHIFT = 16
private const val GLOW_MAX = 255f

internal class EmissionTexels(val width: Int, val height: Int) {
    val emission = SparseAtlasTexels(width, height, 0)
    val glow = SparseAtlasTexels(width, height, 0)
}

internal fun glowTexel(argb: Int, pattern: Float): Int {
    val alpha = (argb ushr 24 and 0xFF) / GLOW_MAX
    val peakChannel = maxOf(
        SRGB_TO_LINEAR[argb ushr 16 and 0xFF],
        SRGB_TO_LINEAR[argb ushr 8 and 0xFF],
        SRGB_TO_LINEAR[argb and 0xFF],
    )
    return java.lang.Float.floatToFloat16(alpha * peakChannel * pattern).toInt() and 0xFFFF
}

internal class ProjectedRadiantFlux {
    private var posX = 0f
    private var negX = 0f
    private var posY = 0f
    private var negY = 0f
    private var posZ = 0f
    private var negZ = 0f

    fun addQuad(vertices: FloatArray, meanGlow: Float) {
        if (meanGlow <= 0f) return
        val ax1 = vertices[3] - vertices[0]
        val ay1 = vertices[4] - vertices[1]
        val az1 = vertices[5] - vertices[2]
        val ax2 = vertices[6] - vertices[0]
        val ay2 = vertices[7] - vertices[1]
        val az2 = vertices[8] - vertices[2]
        val ax3 = vertices[9] - vertices[0]
        val ay3 = vertices[10] - vertices[1]
        val az3 = vertices[11] - vertices[2]
        val nx = 0.5f * ((ay1 * az2 - az1 * ay2) + (ay2 * az3 - az2 * ay3))
        val ny = 0.5f * ((az1 * ax2 - ax1 * az2) + (az2 * ax3 - ax2 * az3))
        val nz = 0.5f * ((ax1 * ay2 - ay1 * ax2) + (ax2 * ay3 - ay2 * ax3))
        addAreaVector(nx * meanGlow, ny * meanGlow, nz * meanGlow)
    }

    fun addUnitCube(meanGlow: Float) {
        if (meanGlow <= 0f) return
        posX += meanGlow
        negX += meanGlow
        posY += meanGlow
        negY += meanGlow
        posZ += meanGlow
        negZ += meanGlow
    }

    private fun addAreaVector(fx: Float, fy: Float, fz: Float) {
        if (fx > 0f) posX += fx else negX -= fx
        if (fy > 0f) posY += fy else negY -= fy
        if (fz > 0f) posZ += fz else negZ -= fz
    }

    fun peak(): Float = maxOf(posX, negX, posY, negY, posZ, negZ)
}

object Emission {
    const val MAX_BLOCK_LIGHT = 15
    const val MAX_BLOCK_LIGHT_F = MAX_BLOCK_LIGHT.toFloat()
    const val MAX_SMOOTH_BLOCK_LIGHT = 240f
    const val VERTEX_LIGHT_MASK = 0xF
    const val MAX_QUAD_RADIANCE = 65408f
    const val DEFAULT_AREA_SCALING = 0.65f
    private const val QUAD_COVERAGE_MAX_SAMPLES = 16

    @JvmField
    var probingZeroAmbient: Boolean = false

    @Volatile
    private var emissionAtlas = EmissionAtlas.EMPTY

    internal fun setAtlas(texels: EmissionTexels) {
        emissionAtlas = EmissionAtlas(texels)
    }

    internal fun clearAtlas() {
        emissionAtlas = EmissionAtlas.EMPTY
        EmissiveSprites.clearRadiances()
    }

    fun quadEmits(uvs: FloatArray, meshEmission: Int): Boolean {
        val atlas = emissionAtlas
        if (atlas.width == 0) return meshEmission > 0
        var masked = false
        atlas.forEachQuadSample(uvs, atlas.emission) { sample ->
            val texelLit = (sample and ATLAS_EMISSION_LIT) != 0
            if (meshEmission > 0) {
                if (texelLit) return true
                if ((sample and ATLAS_EMISSION_MASKED) != 0) masked = true
            } else if (texelLit && (sample and ATLAS_EMISSION_AUTHORED) != 0) {
                return true
            }
        }
        return meshEmission > 0 && !masked
    }

    internal fun meanQuadGlow(uvs: FloatArray): Float {
        var sum = 0f
        var count = 0
        val atlas = emissionAtlas
        atlas.forEachQuadSample(uvs, atlas.glow) { texel ->
            sum += java.lang.Float.float16ToFloat(texel.toShort())
            count++
        }
        return if (count > 0) sum / count else 0f
    }

    val FULL_LEVEL_FACE_RADIANCE: Float =
        (PI / squareIrradiancePerRadiance(halfSide = HALF_BLOCK, distance = HALF_BLOCK)).toFloat()

    fun levelFaceRadiance(level: Int): Float {
        val fraction = level / MAX_BLOCK_LIGHT_F
        return FULL_LEVEL_FACE_RADIANCE * fraction * fraction
    }

    internal fun normalizedRadiance(
        level: Int,
        projectedFlux: Float,
        areaExponent: Float = LuminaConfig.emitterAreaScaling.toFloat(),
    ): Float {
        val base = levelFaceRadiance(level)
        if (projectedFlux <= 0f || areaExponent <= 0f) return base
        return (base / projectedFlux.pow(areaExponent)).coerceAtMost(MAX_QUAD_RADIANCE)
    }

    fun terrainQuadRadiance(uvs: FloatArray, level: Int, state: BlockState? = null): Float {
        if (level <= 0) return FULL_LEVEL_FACE_RADIANCE
        if (state != null && state.lightEmission == level) {
            val blockRad = EmissiveSprites.blockRadiance(state)
            if (blockRad > 0f) return blockRad
        }
        return normalizedRadiance(level, meanQuadGlow(uvs))
    }

    fun bakedQuadRadiance(quad: BakedQuad, level: Int, state: BlockState? = null): Float {
        val sprite = quad.materialInfo().sprite()
        if (sprite.atlasLocation() != TextureAtlas.LOCATION_BLOCKS) {
            return if (level > 0) levelFaceRadiance(level) else 0f
        }
        if (level > 0) {
            if (state != null && state.lightEmission == level) {
                val blockRad = EmissiveSprites.blockRadiance(state)
                if (blockRad > 0f) return blockRad
            }
            if (EmissiveSprites.exclusiveSpriteEmission(sprite) == level) {
                val spriteRad = EmissiveSprites.exclusiveSpriteRadiance(sprite)
                if (spriteRad > 0f) return spriteRad
            }
        } else if (emissionAtlas.width == 0) {
            return 0f
        }
        val uvs = unpackBakedQuadUvs(quad, bakedUvScratch.get())
        if (level <= 0) return if (quadEmits(uvs, 0)) FULL_LEVEL_FACE_RADIANCE else 0f
        return terrainQuadRadiance(uvs, level)
    }

    private val bakedUvScratch = ThreadLocal.withInitial { FloatArray(BakedQuad.VERTEX_COUNT * 2) }

    internal fun unpackBakedQuadUvs(quad: BakedQuad, out: FloatArray): FloatArray {
        for (i in 0..<BakedQuad.VERTEX_COUNT) {
            val uv = quad.packedUV(i)
            out[i * 2] = UVPair.unpackU(uv)
            out[i * 2 + 1] = UVPair.unpackV(uv)
        }
        return out
    }

    /** Irradiance over radiance at distance d on the axis of a uniformly glowing square of half side s facing the point. */
    private fun squareIrradiancePerRadiance(halfSide: Double, distance: Double): Double {
        val a = halfSide / distance
        val c = a / sqrt(1.0 + a * a)
        return SQUARE_QUADRANTS * c * atan(c)
    }

    private const val HALF_BLOCK = 0.5
    private const val SQUARE_QUADRANTS = 4.0

    @JvmStatic
    fun withZeroAmbient(action: Runnable) {
        val previous = probingZeroAmbient
        probingZeroAmbient = true
        try {
            action.run()
        } finally {
            probingZeroAmbient = previous
        }
    }

    /** Paper white over π, scaled by a 0..1 light level: a subtle glow that stays below lit surfaces. */
    @JvmStatic
    fun diffuseGlow(level: Float): Float = level / PI.toFloat()

    @JvmStatic
    fun normalizeBlockLight(level: Int): Float = level / MAX_BLOCK_LIGHT_F

    @JvmStatic
    fun normalizeSmoothBlockLight(lightCoords: Int): Float =
        (LightCoordsUtil.smoothBlock(lightCoords) / MAX_SMOOTH_BLOCK_LIGHT).coerceIn(0f, 1f)

    @JvmStatic
    fun entitySelfEmission(dispatcher: EntityRenderDispatcher, entity: Entity, partialTick: Float): Float {
        val renderer = dispatcher.getRenderer(entity)
        if (renderer is DisplayRenderer<*, *, *>) return 0f
        val pos = BlockPos.containing(entity.getLightProbePosition(partialTick))
        var selfBlock = 0
        withZeroAmbient {
            selfBlock = (renderer as EntityRendererInvoker).`lumina$getBlockLightLevel`(entity, pos)
        }
        return normalizeBlockLight(selfBlock).coerceIn(0f, 1f)
    }

    @JvmStatic
    fun packVertexLight(packedLight: Int, emission: Int): Int =
        (packedLight and VERTEX_LIGHT_MASK.inv()) or emission.coerceIn(0, VERTEX_LIGHT_MASK)

    @JvmStatic
    fun unpackVertexLight(light: Short): Int = light.toInt() and VERTEX_LIGHT_MASK

    @JvmStatic
    fun packIndigoQuadEmission(quad: MutableQuadView, blockState: BlockState) {
        val u = (quad.u(0) + quad.u(1) + quad.u(2) + quad.u(3)) * 0.25f
        val v = (quad.v(0) + quad.v(1) + quad.v(2) + quad.v(3)) * 0.25f
        val emission = blockUvEmission(blockState, u, v)
        for (i in 0 until 4) {
            quad.lightmap(i, packVertexLight(quad.lightmap(i), emission))
        }
    }

    @JvmStatic
    fun blockSpriteEmission(state: BlockState?, sprite: TextureAtlasSprite?): Int {
        val blockEmission = state?.lightEmission ?: 0
        return if (blockEmission > 0 && EmissiveSprites.isEmissive(state!!, sprite)) blockEmission else 0
    }

    private fun blockUvEmission(state: BlockState, u: Float, v: Float): Int {
        val blockEmission = state.lightEmission
        return if (blockEmission > 0 && EmissiveSprites.isEmissive(state, u, v)) blockEmission else 0
    }

    @JvmStatic
    fun displayBrightness(state: EntityRenderState): Float {
        if (state !is DisplayEntityRenderState) return 0f
        val override = state.renderState?.brightnessOverride() ?: -1
        if (override == -1) return 0f
        return normalizeBlockLight(maxOf(LightCoordsUtil.block(override), LightCoordsUtil.sky(override)))
    }

    private class EmissionAtlas(private val texels: EmissionTexels) {
        val width: Int get() = texels.width
        val height: Int get() = texels.height
        val emission: SparseAtlasTexels get() = texels.emission
        val glow: SparseAtlasTexels get() = texels.glow

        fun samplesAlong(uvs: FloatArray, a: Int, b: Int): Int = ceil(
            maxOf(abs(uvs[b * 2] - uvs[a * 2]) * width, abs(uvs[b * 2 + 1] - uvs[a * 2 + 1]) * height),
        ).toInt().coerceIn(1, QUAD_COVERAGE_MAX_SAMPLES)

        inline fun forEachQuadSample(uvs: FloatArray, pixels: SparseAtlasTexels, action: (Int) -> Unit) {
            if (width == 0) return
            val ns = samplesAlong(uvs, 0, 1)
            val nt = samplesAlong(uvs, 0, 3)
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

class StateSprites<K>(val emitting: Boolean, val sprites: Set<K>)

object EmissiveSpriteRule {
    fun <K> emissiveSprites(states: List<StateSprites<K>>): List<Set<K>> {
        val shared = HashSet<K>()
        for (state in states) if (!state.emitting) shared += state.sprites
        return emissiveSprites(states, shared)
    }

    internal fun <K> emissiveSprites(states: List<StateSprites<K>>, nonEmitting: Set<K>): List<Set<K>> =
        states.map { state ->
            if (!state.emitting) {
                emptySet()
            } else {
                val exclusive = state.sprites.filterTo(LinkedHashSet()) { it !in nonEmitting }
                if (exclusive.isEmpty()) state.sprites else exclusive
            }
        }
}

object EmissiveSprites {
    private const val VARIANT_SEEDS = 16L
    private val SIDES: Array<Direction?> = arrayOf(null, *Direction.entries.toTypedArray())

    private class Snapshot(
        val table: Array<Array<TextureAtlasSprite>?>,
        val exclusiveEmission: IdentityHashMap<TextureAtlasSprite, Int>,
        val blockLightLevels: IntArray?,
        val blockFluxes: FloatArray?,
        val exclusiveFlux: IdentityHashMap<TextureAtlasSprite, Float>?,
        val blockRadiances: FloatArray?,
        val exclusiveRadiance: IdentityHashMap<TextureAtlasSprite, Float>?,
    ) {
        fun withoutRadiances() = Snapshot(table, exclusiveEmission, null, null, null, null, null)

        fun withRadiances(): Snapshot {
            val fluxes = blockFluxes ?: return this
            val levels = blockLightLevels ?: return this
            val radiances = FloatArray(fluxes.size) { id ->
                val flux = fluxes[id]
                if (flux > 0f) Emission.normalizedRadiance(levels[id], flux) else 0f
            }
            val exFlux = exclusiveFlux
            val exRad = IdentityHashMap<TextureAtlasSprite, Float>(exFlux?.size ?: 0)
            if (exFlux != null) {
                for ((sprite, flux) in exFlux) {
                    val level = exclusiveEmission[sprite] ?: 0
                    if (level > 0 && flux > 0f) exRad[sprite] = Emission.normalizedRadiance(level, flux)
                }
            }
            return Snapshot(table, exclusiveEmission, levels, fluxes, exFlux, radiances, exRad)
        }
    }

    @Volatile
    private var snapshot: Snapshot? = null

    internal fun clearRadiances() {
        snapshot = snapshot?.withoutRadiances()
    }

    fun refreshRadiances() {
        snapshot = snapshot?.withRadiances()
    }

    @JvmStatic
    fun rebuild(blocks: BlockStateModelSet, fluids: FluidStateModelSet) {
        val count = Block.BLOCK_STATE_REGISTRY.size()
        val modelCache = IdentityHashMap<BlockStateModel, Set<TextureAtlasSprite>>()
        val fluidCache = IdentityHashMap<FluidModel, Set<TextureAtlasSprite>>()
        val random = RandomSource.create(0L)
        val states = ArrayList<StateSprites<TextureAtlasSprite>>(count)
        val nonEmitting = HashSet<TextureAtlasSprite>()
        val lightLevels = IntArray(count)
        for (id in 0 until count) {
            val state: BlockState? = Block.BLOCK_STATE_REGISTRY.byId(id)
            val emptyMultiface = state != null && state.block is MultifaceBlock &&
                Direction.entries.none { MultifaceBlock.hasFace(state, it) }
            val sprites = if (state == null || emptyMultiface) emptySet() else stateSprites(state, blocks, fluids, modelCache, fluidCache, random)
            val level = state?.lightEmission ?: 0
            lightLevels[id] = level
            val emitting = level > 0
            states += StateSprites(emitting, sprites)
            if (!emitting) nonEmitting += sprites
        }
        val glowing = EmissiveSpriteRule.emissiveSprites(states, nonEmitting)
        val spriteEmission = IdentityHashMap<TextureAtlasSprite, Int>()
        val spriteFlux = IdentityHashMap<TextureAtlasSprite, Float>()
        val fluxes = FloatArray(count)
        val built = arrayOfNulls<Array<TextureAtlasSprite>>(count)
        val partsScratch = ArrayList<BlockStateModelPart>()
        val vertsScratch = FloatArray(BakedQuad.VERTEX_COUNT * 3)
        val uvScratch = FloatArray(BakedQuad.VERTEX_COUNT * 2)
        for (id in 0 until count) {
            val set = glowing[id]
            if (set.isEmpty()) continue
            built[id] = set.toTypedArray()
            val level = lightLevels[id]
            val state = Block.BLOCK_STATE_REGISTRY.byId(id)
            val flux = if (state != null) {
                stateProjectedFlux(state, level, set, blocks, fluids, partsScratch, vertsScratch, uvScratch, random)
            } else 0f
            fluxes[id] = flux
            for (sprite in set) {
                if (sprite !in nonEmitting) {
                    val prev = spriteEmission[sprite] ?: 0
                    if (level > prev) {
                        spriteEmission[sprite] = level
                        if (flux > 0f) spriteFlux[sprite] = flux else spriteFlux.remove(sprite)
                    } else if (level == prev && flux > 0f) {
                        val prevFlux = spriteFlux[sprite]
                        if (prevFlux == null || flux < prevFlux) spriteFlux[sprite] = flux
                    }
                }
            }
        }
        snapshot = Snapshot(built, spriteEmission, lightLevels, fluxes, spriteFlux, null, null).withRadiances()
    }

    @JvmStatic
    fun blockRadiance(state: BlockState?): Float {
        if (state == null) return 0f
        return snapshot?.blockRadiances?.getOrNull(Block.getId(state)) ?: 0f
    }

    @JvmStatic
    fun exclusiveSpriteRadiance(sprite: TextureAtlasSprite?): Float =
        if (sprite == null) 0f else snapshot?.exclusiveRadiance?.get(sprite) ?: 0f

    @JvmStatic
    fun exclusiveSpriteEmission(sprite: TextureAtlasSprite?): Int =
        if (sprite == null) 0 else snapshot?.exclusiveEmission?.get(sprite) ?: 0

    private fun stateProjectedFlux(
        state: BlockState,
        level: Int,
        glowingSprites: Set<TextureAtlasSprite>,
        blocks: BlockStateModelSet,
        fluids: FluidStateModelSet,
        parts: ArrayList<BlockStateModelPart>,
        verts: FloatArray,
        uvs: FloatArray,
        random: RandomSource,
    ): Float {
        val flux = ProjectedRadiantFlux()
        if (state.renderShape == RenderShape.MODEL) {
            parts.clear()
            random.setSeed(0L)
            blocks.get(state).collectParts(random, parts)
            for (part in parts) for (side in SIDES) for (quad in part.getQuads(side)) {
                val sprite = quad.materialInfo().sprite()
                if (sprite !in glowingSprites) continue
                Emission.unpackBakedQuadUvs(quad, uvs)
                if (!Emission.quadEmits(uvs, level)) continue
                for (corner in 0..<BakedQuad.VERTEX_COUNT) {
                    val p = quad.position(corner)
                    verts[corner * 3] = p.x()
                    verts[corner * 3 + 1] = p.y()
                    verts[corner * 3 + 2] = p.z()
                }
                flux.addQuad(verts, Emission.meanQuadGlow(uvs))
            }
        }
        val fluid = state.fluidState
        if (!fluid.isEmpty && fluid.createLegacyBlock().lightEmission > 0) {
            val sprite = fluids.get(fluid).stillMaterial().sprite()
            if (sprite in glowingSprites) {
                uvs[0] = sprite.u0; uvs[1] = sprite.v0
                uvs[2] = sprite.u1; uvs[3] = sprite.v0
                uvs[4] = sprite.u1; uvs[5] = sprite.v1
                uvs[6] = sprite.u0; uvs[7] = sprite.v1
                flux.addUnitCube(Emission.meanQuadGlow(uvs))
            }
        }
        return flux.peak()
    }

    @JvmStatic
    fun isEmissive(state: BlockState, sprite: TextureAtlasSprite?): Boolean =
        glows(state) { it === sprite }

    @JvmStatic
    fun isEmissive(state: BlockState, u: Float, v: Float): Boolean =
        glows(state) { u >= it.u0 && u <= it.u1 && v >= it.v0 && v <= it.v1 }

    private inline fun glows(state: BlockState, matches: (TextureAtlasSprite) -> Boolean): Boolean {
        val table = snapshot?.table ?: return true
        val glowing = table.getOrNull(Block.getId(state)) ?: return false
        for (i in glowing.indices) if (matches(glowing[i])) return true
        return false
    }

    private fun stateSprites(
        state: BlockState,
        blocks: BlockStateModelSet,
        fluids: FluidStateModelSet,
        modelCache: IdentityHashMap<BlockStateModel, Set<TextureAtlasSprite>>,
        fluidCache: IdentityHashMap<FluidModel, Set<TextureAtlasSprite>>,
        random: RandomSource,
    ): Set<TextureAtlasSprite> {
        val sprites = LinkedHashSet<TextureAtlasSprite>()
        if (state.renderShape == RenderShape.MODEL) sprites += modelSprites(blocks.get(state), modelCache, random)
        val fluid: FluidState = state.fluidState
        if (!fluid.isEmpty) sprites += fluidSprites(fluid, fluids, fluidCache)
        return sprites
    }

    private fun modelSprites(
        model: BlockStateModel,
        cache: IdentityHashMap<BlockStateModel, Set<TextureAtlasSprite>>,
        random: RandomSource,
    ): Set<TextureAtlasSprite> = cache.getOrPut(model) {
        val sprites = LinkedHashSet<TextureAtlasSprite>()
        val parts = ArrayList<BlockStateModelPart>()
        for (seed in 0L until VARIANT_SEEDS) {
            parts.clear()
            random.setSeed(seed)
            model.collectParts(random, parts)
            for (part in parts) for (side in SIDES) for (quad in part.getQuads(side)) {
                sprites += quad.materialInfo().sprite()
            }
        }
        sprites
    }

    private fun fluidSprites(
        fluid: FluidState,
        fluids: FluidStateModelSet,
        cache: IdentityHashMap<FluidModel, Set<TextureAtlasSprite>>,
    ): Set<TextureAtlasSprite> = cache.getOrPut(fluids.get(fluid)) {
        val model = fluids.get(fluid)
        LinkedHashSet<TextureAtlasSprite>(3).apply {
            model.stillMaterial()?.let { add(it.sprite()) }
            model.flowingMaterial()?.let { add(it.sprite()) }
            model.overlayMaterial()?.let { add(it.sprite()) }
        }
    }
}
