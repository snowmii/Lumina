package me.snowmii.lumina.mixin.sodium;

import me.snowmii.lumina.Lumina;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.viewport.Viewport;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = RenderSectionManager.class, remap = false)
public abstract class SodiumRasterMeshingMixin {
    @Inject(method = "updateChunks", at = @At("HEAD"), cancellable = true)
    private void lumina$deferRasterMeshing(Viewport viewport, boolean updateImmediately, CallbackInfo ci) {
        if (Lumina.skipsWorldRaster()) ci.cancel();
    }
}
