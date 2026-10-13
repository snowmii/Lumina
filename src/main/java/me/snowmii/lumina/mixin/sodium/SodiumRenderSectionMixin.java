package me.snowmii.lumina.mixin.sodium;

import me.snowmii.lumina.Lumina;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = RenderSection.class, remap = false)
public abstract class SodiumRenderSectionMixin {
    @Inject(method = "delete", at = @At("HEAD"))
    private void lumina$unload(CallbackInfo ci) {
        Lumina.luminaRenderer.markSectionUncompiled(((RenderSection) (Object) this).getPosition().asLong());
    }
}
