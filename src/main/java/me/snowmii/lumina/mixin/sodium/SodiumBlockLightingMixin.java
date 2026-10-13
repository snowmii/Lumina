package me.snowmii.lumina.mixin.sodium;

import me.snowmii.lumina.LuminaConfig;
import net.caffeinemc.mods.sodium.client.model.light.LightMode;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.pipeline.BlockRenderer;
import net.caffeinemc.mods.sodium.client.render.model.AbstractBlockRenderContext;
import net.caffeinemc.mods.sodium.client.render.model.MutableQuadViewImpl;
import net.caffeinemc.mods.sodium.client.render.model.SodiumShadeMode;
import org.spongepowered.asm.mixin.Mixin;
import java.util.Arrays;

@Mixin(value = BlockRenderer.class, remap = false)
public abstract class SodiumBlockLightingMixin extends AbstractBlockRenderContext {
    @Override
    protected void shadeQuad(MutableQuadViewImpl quad, LightMode lightMode, boolean emissive, SodiumShadeMode shadeMode) {
        if (LuminaConfig.INSTANCE.getEnabled()) {
            Arrays.fill(quadLightData.br, 1.0f);
            // Lumina supplies terrain lighting. Avoid Sodium's light/AO neighborhood
            // sampling while retaining its tint, model, face-culling and meshing paths.
        } else {
            super.shadeQuad(quad, lightMode, emissive, shadeMode);
        }
    }
}
