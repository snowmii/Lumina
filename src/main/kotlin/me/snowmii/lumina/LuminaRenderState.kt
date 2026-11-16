package me.snowmii.lumina

import me.snowmii.lumina.engine.material.EmissiveSprites
import net.minecraft.client.resources.model.geometry.BakedQuad
import net.minecraft.world.level.block.state.BlockState

object LuminaRenderState {
    private const val EMISSION_MASK = 0xF
    private val lightEmission = ThreadLocal.withInitial { 0 }
    private val terrainState = ThreadLocal<BlockState>()
    private val quadEmits = ThreadLocal.withInitial { true }

    @JvmStatic
    fun setBlockState(state: BlockState) {
        terrainState.set(state)
        lightEmission.set(state.lightEmission)
    }

    @JvmStatic
    fun lightEmission(): Int = lightEmission.get()

    @JvmStatic
    fun clearBlockState() {
        terrainState.remove()
        lightEmission.remove()
    }

    @JvmStatic
    fun quadEmission(emissionLevel: Int): Int =
        if (quadEmits.get()) maxOf(emissionLevel, lightEmission.get()) else 0

    @JvmStatic
    fun terrainEmitsAt(u: Float, v: Float): Boolean {
        val state = terrainState.get()
        return state == null || EmissiveSprites.isEmissive(state, u, v)
    }

    @JvmStatic
    fun setQuad(quad: BakedQuad?) {
        val state = terrainState.get()
        quadEmits.set(state == null || quad == null || EmissiveSprites.isEmissive(state, quad.materialInfo().sprite()))
    }

    @JvmStatic
    fun clearQuad() {
        quadEmits.remove()
    }

    @JvmStatic
    fun packEmission(packedLight: Int, emission: Int): Int =
        (packedLight and EMISSION_MASK.inv()) or emission.coerceIn(0, EMISSION_MASK)
}
