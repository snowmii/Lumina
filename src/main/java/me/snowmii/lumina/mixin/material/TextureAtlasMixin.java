package me.snowmii.lumina.mixin.material;

import me.snowmii.lumina.materials.BlockAtlasIngest;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.SpriteLoader;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.data.AtlasIds;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

@Mixin(TextureAtlas.class)
public abstract class TextureAtlasMixin {
    @Shadow private Identifier location;
    @Shadow private List<TextureAtlasSprite> sprites;

    @Inject(method = "upload", at = @At("TAIL"))
    private void lumina$recordAnimatedSprites(SpriteLoader.Preparations preparations, CallbackInfo ci) {
        BlockAtlasIngest.recordAtlasAnimations(location, sprites);
    }

    @Inject(method = "cycleAnimationFrames", at = @At("TAIL"))
    private void lumina$tickPbrAtlases(CallbackInfo ci) {
        if ((Object) this == Minecraft.getInstance().getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS)) {
            BlockAtlasIngest.tick();
        }
    }
}
