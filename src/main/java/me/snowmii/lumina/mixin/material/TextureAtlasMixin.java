package me.snowmii.lumina.mixin.material;

import me.snowmii.lumina.engine.material.PbrMaterialAtlases;
import net.minecraft.client.renderer.texture.TextureAtlas;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(TextureAtlas.class)
public abstract class TextureAtlasMixin {
    @Shadow
    public abstract net.minecraft.resources.Identifier location();

    @Inject(method = "cycleAnimationFrames", at = @At("TAIL"))
    private void lumina$tickPbrAtlases(CallbackInfo ci) {
        if (TextureAtlas.LOCATION_BLOCKS.equals(location())) {
            PbrMaterialAtlases.tick();
        }
    }
}
