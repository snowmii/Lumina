package me.snowmii.lumina

import me.snowmii.lumina.engine.material.Emission
import net.minecraft.client.resources.model.geometry.BakedQuad
import net.minecraft.world.level.block.state.BlockState

object LuminaRenderState {
    private class State {
        var buildingForRays: Boolean = false
        var blockState: BlockState? = null
        var lightEmission: Int = 0
        var quadEmission: Int = 0
    }

    private val state = ThreadLocal.withInitial(::State)

    @JvmStatic
    fun buildingForRays(): Boolean = state.get().buildingForRays

    fun <T> buildForRays(build: () -> T): T {
        val current = state.get()
        val previous = current.buildingForRays
        current.buildingForRays = true
        try {
            return build()
        } finally {
            current.buildingForRays = previous
        }
    }

    @JvmStatic
    fun setBlockState(blockState: BlockState) {
        val current = state.get()
        current.blockState = blockState
        current.lightEmission = blockState.lightEmission
        current.quadEmission = current.lightEmission
    }

    @JvmStatic
    fun lightEmission(): Int = state.get().lightEmission

    @JvmStatic
    fun clearBlockState() {
        val current = state.get()
        current.blockState = null
        current.lightEmission = 0
        current.quadEmission = 0
    }

    @JvmStatic
    fun quadEmission(): Int = state.get().quadEmission

    @JvmStatic
    fun setQuad(quad: BakedQuad?) {
        val current = state.get()
        current.quadEmission = if (quad == null) current.lightEmission
        else Emission.blockSpriteEmission(current.blockState, quad.materialInfo().sprite())
    }

    @JvmStatic
    fun clearQuad() {
        val current = state.get()
        current.quadEmission = current.lightEmission
    }
}
