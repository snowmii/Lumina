package me.snowmii.lumina.mixin;

import me.snowmii.lumina.LuminaConfig;
import net.minecraft.client.renderer.Lightmap;
import net.minecraft.client.renderer.state.LightmapRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Lightmap.class)
public abstract class LightmapMixin {
    @Inject(method = "render", at = @At("HEAD"))
    private void lightDisable(LightmapRenderState renderState, CallbackInfo ci) {
        if (!LuminaConfig.INSTANCE.getEnabled()) return;
        renderState.blockFactor = 0.0f;
        renderState.skyFactor = 0.0f;
    }
}
