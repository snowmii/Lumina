package me.snowmii.lumina.engine.material

import me.snowmii.lumina.engine.material.opacity.SparseAtlasTexels
import me.snowmii.lumina.mixin.accessor.EntityRendererInvoker
import net.fabricmc.fabric.api.client.renderer.v1.mesh.MutableQuadView
import net.minecraft.client.renderer.block.BlockStateModelSet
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
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil

internal const val ATLAS_EMISSION_MASKED = 128
internal const val ATLAS_EMISSION_AUTHORED = 64
internal const val ATLAS_EMISSION_VALUE_MASK = 63

object Emission {
    const val MAX_BLOCK_LIGHT = 15
    const val MAX_BLOCK_LIGHT_F = MAX_BLOCK_LIGHT.toFloat()
    const val MAX_SMOOTH_BLOCK_LIGHT = 240f
    const val VERTEX_LIGHT_MASK = 0xF
    private const val QUAD_COVERAGE_MAX_SAMPLES = 16
    private val DIFFUSE_RADIANCE_DIVISOR = MAX_BLOCK_LIGHT_F * PI.toFloat()

    @JvmField
    var probingZeroAmbient: Boolean = false

    @Volatile
    private var emissionAtlas = EmissionAtlas.EMPTY

    internal fun setAtlas(pixels: SparseAtlasTexels) {
        emissionAtlas = EmissionAtlas(pixels)
    }

    internal fun clearAtlas() {
        emissionAtlas = EmissionAtlas.EMPTY
    }

    /** Returns the quad's emissive coverage in `0..1`, or a negative value when it does not emit. */
    fun quadEmissiveCoverage(uvs: FloatArray, meshEmission: Int): Float {
        val atlas = emissionAtlas
        if (atlas.width == 0) return if (meshEmission > 0) 0f else -1f
        fun texels(a: Int, b: Int) = maxOf(
            abs(uvs[b * 2] - uvs[a * 2]) * atlas.width,
            abs(uvs[b * 2 + 1] - uvs[a * 2 + 1]) * atlas.height,
        )

        val ns = ceil(texels(0, 1)).toInt().coerceIn(1, QUAD_COVERAGE_MAX_SAMPLES)
        val nt = ceil(texels(0, 3)).toInt().coerceIn(1, QUAD_COVERAGE_MAX_SAMPLES)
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
        val emission = blockUvEmission(blockState, u, v, quad.emissive())
        for (i in 0 until 4) {
            quad.lightmap(i, packVertexLight(quad.lightmap(i), emission))
        }
    }

    @JvmStatic
    fun blockSpriteEmission(state: BlockState?, sprite: TextureAtlasSprite?, baseEmission: Int = 0): Int {
        val blockEmission = state?.lightEmission ?: 0
        if (blockEmission <= baseEmission) return baseEmission
        return if (EmissiveSprites.isEmissive(state!!, sprite)) blockEmission else baseEmission
    }

    @JvmStatic
    fun blockUvEmission(state: BlockState, u: Float, v: Float, quadEmissive: Boolean): Int {
        val baseEmission = if (quadEmissive) MAX_BLOCK_LIGHT else 0
        val blockEmission = state.lightEmission
        if (blockEmission <= baseEmission) return baseEmission
        return if (EmissiveSprites.isEmissive(state, u, v)) blockEmission else baseEmission
    }

    @JvmStatic
    fun bakedQuadEmission(info: BakedQuad.MaterialInfo): Int =
        maxOf(info.lightEmission(), EmissiveSprites.exclusiveSpriteEmission(info.sprite()))

    @JvmStatic
    fun displayBrightnessEmission(state: EntityRenderState): Float {
        if (state !is DisplayEntityRenderState) return 0f
        val override = state.renderState?.brightnessOverride() ?: -1
        if (override == -1) return 0f
        return maxOf(LightCoordsUtil.block(override), LightCoordsUtil.sky(override)) / DIFFUSE_RADIANCE_DIVISOR
    }

    private class EmissionAtlas(private val pixels: SparseAtlasTexels) {
        val width: Int get() = pixels.width
        val height: Int get() = pixels.height

        fun sample(u: Float, v: Float): Int {
            if (width == 0 || height == 0) return 0
            return pixels[(u * width).toInt().coerceIn(0, width - 1), (v * height).toInt().coerceIn(0, height - 1)]
        }

        companion object {
            val EMPTY = EmissionAtlas(SparseAtlasTexels(0, 0, 0))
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

    @Volatile
    private var table: Array<Array<TextureAtlasSprite>?>? = null

    @Volatile
    private var exclusiveEmission: IdentityHashMap<TextureAtlasSprite, Int>? = null

    @JvmStatic
    fun rebuild(blocks: BlockStateModelSet, fluids: FluidStateModelSet) {
        val count = Block.BLOCK_STATE_REGISTRY.size()
        val modelCache = IdentityHashMap<BlockStateModel, Set<TextureAtlasSprite>>()
        val states = ArrayList<StateSprites<TextureAtlasSprite>>(count)
        val nonEmitting = HashSet<TextureAtlasSprite>()
        val lightLevels = IntArray(count)
        for (id in 0 until count) {
            val state: BlockState? = Block.BLOCK_STATE_REGISTRY.byId(id)
            val emptyMultiface = state != null && state.block is MultifaceBlock &&
                Direction.entries.none { MultifaceBlock.hasFace(state, it) }
            val sprites = if (state == null || emptyMultiface) emptySet() else stateSprites(state, blocks, fluids, modelCache)
            val level = state?.lightEmission ?: 0
            lightLevels[id] = level
            val emitting = level > 0
            states += StateSprites(emitting, sprites)
            if (!emitting) nonEmitting += sprites
        }
        val glowing = EmissiveSpriteRule.emissiveSprites(states, nonEmitting)
        val spriteEmission = IdentityHashMap<TextureAtlasSprite, Int>()
        val built = arrayOfNulls<Array<TextureAtlasSprite>>(count)
        for (id in 0 until count) {
            val set = glowing[id]
            if (set.isEmpty()) continue
            built[id] = set.toTypedArray()
            val level = lightLevels[id]
            for (sprite in set) {
                if (sprite !in nonEmitting) {
                    val prev = spriteEmission[sprite] ?: 0
                    if (level > prev) spriteEmission[sprite] = level
                }
            }
        }
        table = built
        exclusiveEmission = spriteEmission
    }

    @JvmStatic
    fun exclusiveSpriteEmission(sprite: TextureAtlasSprite?): Int =
        if (sprite == null) 0 else exclusiveEmission?.get(sprite) ?: 0

    @JvmStatic
    fun isEmissive(state: BlockState, sprite: TextureAtlasSprite?): Boolean =
        glows(state) { it === sprite }

    @JvmStatic
    fun isEmissive(state: BlockState, u: Float, v: Float): Boolean =
        glows(state) { u >= it.u0 && u <= it.u1 && v >= it.v0 && v <= it.v1 }

    private inline fun glows(state: BlockState, matches: (TextureAtlasSprite) -> Boolean): Boolean {
        val table = table ?: return true
        val glowing = table.getOrNull(Block.getId(state)) ?: return false
        for (i in glowing.indices) if (matches(glowing[i])) return true
        return false
    }

    private fun stateSprites(
        state: BlockState,
        blocks: BlockStateModelSet,
        fluids: FluidStateModelSet,
        modelCache: IdentityHashMap<BlockStateModel, Set<TextureAtlasSprite>>,
    ): Set<TextureAtlasSprite> {
        val sprites = LinkedHashSet<TextureAtlasSprite>()
        if (state.renderShape == RenderShape.MODEL) sprites += modelSprites(blocks.get(state), modelCache)
        val fluid: FluidState = state.fluidState
        if (!fluid.isEmpty) sprites += fluidSprites(fluid, fluids)
        return sprites
    }

    private fun modelSprites(
        model: BlockStateModel,
        cache: IdentityHashMap<BlockStateModel, Set<TextureAtlasSprite>>,
    ): Set<TextureAtlasSprite> = cache.getOrPut(model) {
        val sprites = LinkedHashSet<TextureAtlasSprite>()
        val parts = ArrayList<BlockStateModelPart>()
        for (seed in 0L until VARIANT_SEEDS) {
            parts.clear()
            model.collectParts(RandomSource.create(seed), parts)
            for (part in parts) for (side in SIDES) for (quad in part.getQuads(side)) {
                sprites += quad.materialInfo().sprite()
            }
        }
        sprites
    }

    private fun fluidSprites(fluid: FluidState, fluids: FluidStateModelSet): Set<TextureAtlasSprite> {
        val model = fluids.get(fluid)
        return listOfNotNull(model.stillMaterial(), model.flowingMaterial(), model.overlayMaterial())
            .mapTo(LinkedHashSet()) { it.sprite() }
    }
}
