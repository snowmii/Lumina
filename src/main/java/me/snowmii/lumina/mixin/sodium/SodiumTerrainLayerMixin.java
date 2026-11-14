package me.snowmii.lumina.mixin.sodium;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import me.snowmii.lumina.LuminaConfig;
import me.snowmii.lumina.engine.material.TerrainLayerRule;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.pipeline.BlockRenderer;
import net.caffeinemc.mods.sodium.client.render.model.AbstractBlockRenderContext;
import net.caffeinemc.mods.sodium.client.render.model.MutableQuadViewImpl;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(value = BlockRenderer.class, remap = false)
public abstract class SodiumTerrainLayerMixin extends AbstractBlockRenderContext {
    @WrapOperation(
        method = "processQuad(Lnet/caffeinemc/mods/sodium/client/render/model/MutableQuadViewImpl;)V",
        at = @At(
            value = "INVOKE",
            target = "Lnet/caffeinemc/mods/sodium/client/render/model/MutableQuadViewImpl;getRenderType()Lnet/minecraft/client/renderer/chunk/ChunkSectionLayer;"
        )
    )
    private ChunkSectionLayer lumina$terrainLayer(MutableQuadViewImpl quad, Operation<ChunkSectionLayer> original) {
        ChunkSectionLayer layer = original.call(quad);
        if (!LuminaConfig.INSTANCE.getEnabled()) return layer;
        return TerrainLayerRule.layer(state, layer);
    }
}
