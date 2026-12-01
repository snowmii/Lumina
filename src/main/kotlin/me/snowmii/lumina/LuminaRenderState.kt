package me.snowmii.lumina

import com.mojang.blaze3d.systems.RenderSystem
import me.snowmii.lumina.engine.material.EmissiveSprites
import net.minecraft.client.resources.model.geometry.BakedQuad
import net.minecraft.world.level.block.state.BlockState

object LuminaRenderState {
    private const val EMISSION_MASK = 0xF

    private class State {
        var buildingForRays: Boolean = false
        var blockState: BlockState? = null
        var lightEmission: Int = 0
        var quadEmits: Boolean = true
    }

    private val state = ThreadLocal.withInitial(::State)

    /** True while geometry is being built for the ray tracer rather than for vanilla's raster. */
    @JvmStatic
    fun buildingForRays(): Boolean =
        (RenderSystem.isOnRenderThread() && Lumina.skipsWorldRaster()) || state.get().buildingForRays

    fun <T> buildForRays(build: () -> T): T {
        val current = state.get()
        current.buildingForRays = true
        try {
            return build()
        } finally {
            current.buildingForRays = false
        }
    }

    @JvmStatic
    fun setBlockState(blockState: BlockState) {
        val current = state.get()
        current.blockState = blockState
        current.lightEmission = blockState.lightEmission
    }

    @JvmStatic
    fun lightEmission(): Int = state.get().lightEmission

    @JvmStatic
    fun clearBlockState() {
        val current = state.get()
        current.blockState = null
        current.lightEmission = 0
    }

    @JvmStatic
    fun quadEmission(emissionLevel: Int): Int {
        val current = state.get()
        val blockEmission = if (current.quadEmits) current.lightEmission else 0
        return maxOf(emissionLevel, blockEmission)
    }

    @JvmStatic
    fun setQuad(quad: BakedQuad?) {
        val current = state.get()
        val block = current.blockState
        current.quadEmits = when {
            block == null || quad == null -> true
            current.lightEmission == 0 -> !EmissiveSprites.isInitialized
            else -> EmissiveSprites.isEmissive(block, quad.materialInfo().sprite())
        }
    }

    @JvmStatic
    fun clearQuad() {
        state.get().quadEmits = true
    }

    @JvmStatic
    fun packEmission(packedLight: Int, emission: Int): Int =
        (packedLight and EMISSION_MASK.inv()) or emission.coerceIn(0, EMISSION_MASK)
}
