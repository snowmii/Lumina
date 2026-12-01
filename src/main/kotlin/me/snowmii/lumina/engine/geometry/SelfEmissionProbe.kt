package me.snowmii.lumina.engine.geometry

import me.snowmii.lumina.mixin.accessor.EntityRendererInvoker
import net.minecraft.client.renderer.entity.DisplayRenderer
import net.minecraft.client.renderer.entity.EntityRenderDispatcher
import net.minecraft.core.BlockPos
import net.minecraft.util.LightCoordsUtil
import net.minecraft.world.entity.Entity

object SelfEmissionProbe {
    private const val MAX_SMOOTH_BLOCK = 240f
    private const val MAX_BLOCK_LIGHT = 15f

    @JvmField
    var probingZeroAmbient: Boolean = false

    @JvmStatic
    fun particleEmissionFromZeroAmbientLight(lightCoords: Int): Float =
        (LightCoordsUtil.smoothBlock(lightCoords) / MAX_SMOOTH_BLOCK).coerceIn(0f, 1f)

    @JvmStatic
    fun entitySelfEmission(dispatcher: EntityRenderDispatcher, entity: Entity, partialTick: Float): Float {
        val renderer = dispatcher.getRenderer(entity)
        if (renderer is DisplayRenderer<*, *, *>) return 0f
        val pos = BlockPos.containing(entity.getLightProbePosition(partialTick))
        probingZeroAmbient = true
        val selfBlock = try {
            (renderer as EntityRendererInvoker).`lumina$getBlockLightLevel`(entity, pos)
        } finally {
            probingZeroAmbient = false
        }
        return (selfBlock / MAX_BLOCK_LIGHT).coerceIn(0f, 1f)
    }
}
