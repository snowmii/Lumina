package me.snowmii.lumina.engine.material

import net.minecraft.client.renderer.block.BlockStateModelSet
import net.minecraft.client.renderer.block.FluidStateModelSet
import net.minecraft.client.renderer.block.dispatch.BlockStateModel
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import net.minecraft.core.Direction
import net.minecraft.util.RandomSource
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.MultifaceBlock
import net.minecraft.world.level.block.RenderShape
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.material.FluidState
import java.util.*

class StateSprites<K>(val emitting: Boolean, val sprites: Set<K>)

object EmissiveSpriteRule {
    fun <K> emissiveSprites(states: List<StateSprites<K>>): List<Set<K>> {
        val shared = HashSet<K>()
        for (state in states) if (!state.emitting) shared += state.sprites
        return states.map { state ->
            if (!state.emitting) {
                emptySet<K>()
            } else {
                val exclusive = state.sprites.filterTo(LinkedHashSet()) { it !in shared }
                if (exclusive.isEmpty()) state.sprites else exclusive
            }
        }
    }
}

object EmissiveSprites {
    private const val VARIANT_SEEDS = 16L
    private val SIDES: Array<Direction?> = arrayOf(null, *Direction.entries.toTypedArray())

    private class Entry(val sprites: Array<TextureAtlasSprite>, val glows: BooleanArray)

    @Volatile
    private var table: Array<Entry?>? = null
    @Volatile
    private var exclusiveEmission: IdentityHashMap<TextureAtlasSprite, Int>? = null

    val isInitialized: Boolean get() = table != null

    @JvmStatic
    fun rebuild(blocks: BlockStateModelSet, fluids: FluidStateModelSet) {
        val count = Block.BLOCK_STATE_REGISTRY.size()
        val modelCache = IdentityHashMap<BlockStateModel, Set<TextureAtlasSprite>>()
        val allSprites = ArrayList<Set<TextureAtlasSprite>>(count)
        val emitting = BooleanArray(count)
        val lightLevels = IntArray(count)
        for (id in 0 until count) {
            val state: BlockState? = Block.BLOCK_STATE_REGISTRY.byId(id)
            val emptyMultiface = state != null && state.block is MultifaceBlock &&
                Direction.entries.none { MultifaceBlock.hasFace(state, it) }
            allSprites += if (state == null || emptyMultiface) emptySet() else stateSprites(state, blocks, fluids, modelCache)
            val level = state?.lightEmission ?: 0
            lightLevels[id] = level
            emitting[id] = level > 0
        }
        val glowing = EmissiveSpriteRule.emissiveSprites(List(count) { StateSprites(emitting[it], allSprites[it]) })
        val nonEmittingSprites = HashSet<TextureAtlasSprite>()
        for (id in 0 until count) if (!emitting[id]) nonEmittingSprites += allSprites[id]
        val spriteEmission = IdentityHashMap<TextureAtlasSprite, Int>()
        val built = arrayOfNulls<Entry>(count)
        for (id in 0 until count) {
            if (glowing[id].isEmpty()) continue
            val sprites = allSprites[id].toTypedArray()
            built[id] = Entry(sprites, BooleanArray(sprites.size) { sprites[it] in glowing[id] })
            val level = lightLevels[id]
            for (sprite in glowing[id]) {
                if (sprite !in nonEmittingSprites) {
                    val prev = spriteEmission[sprite] ?: 0
                    if (level > prev) spriteEmission[sprite] = level
                }
            }
        }
        table = built
        exclusiveEmission = spriteEmission
    }

    @JvmStatic
    fun exclusiveSpriteEmission(sprite: TextureAtlasSprite?): Int {
        if (sprite == null) return 0
        return exclusiveEmission?.get(sprite) ?: 0
    }

    @JvmStatic
    fun isEmissive(state: BlockState, sprite: TextureAtlasSprite?): Boolean {
        val table = table ?: return true
        val entry = table.getOrNull(Block.getId(state)) ?: return false
        for (i in entry.sprites.indices) if (entry.sprites[i] === sprite) return entry.glows[i]
        return false
    }

    @JvmStatic
    fun isEmissive(state: BlockState, u: Float, v: Float): Boolean {
        val table = table ?: return true
        val entry = table.getOrNull(Block.getId(state)) ?: return false
        for (i in entry.sprites.indices) {
            val sprite = entry.sprites[i]
            if (u >= sprite.u0 && u <= sprite.u1 && v >= sprite.v0 && v <= sprite.v1) return entry.glows[i]
        }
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
            .mapNotNullTo(LinkedHashSet()) { it.sprite() }
    }
}
