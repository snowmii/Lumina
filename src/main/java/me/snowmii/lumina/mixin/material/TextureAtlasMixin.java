package me.snowmii.lumina.mixin.material;

import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.engine.material.atlas.PbrMaterialAtlases;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.data.AtlasIds;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(TextureAtlas.class)
public abstract class TextureAtlasMixin {
    @Inject(method = "cycleAnimationFrames", at = @At("TAIL"))
    private void lumina$tickPbrAtlases(CallbackInfo ci) {
        if ((Object) this == Minecraft.getInstance().getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS)
            && !Lumina.luminaRenderer.isReferenceFrozen()) {
            PbrMaterialAtlases.tick();
        }
    }
}
