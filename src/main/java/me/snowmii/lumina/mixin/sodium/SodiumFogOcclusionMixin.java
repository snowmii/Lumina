package me.snowmii.lumina.mixin.sodium;

import me.snowmii.lumina.LuminaConfig;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = RenderSectionManager.class, remap = false)
public abstract class SodiumFogOcclusionMixin {
    @Shadow @Final private int renderDistance;

    @Inject(method = "getEffectiveRenderDistance", at = @At("HEAD"), cancellable = true)
    private void lumina$keepTerrainBeyondFog(CallbackInfoReturnable<Float> cir) {
        // Lumina omits raster fog; Sodium must not remove the terrain it would hide.
        if (LuminaConfig.INSTANCE.getEnabled()) {
            cir.setReturnValue(renderDistance * 16.0f);
        }
    }
}
