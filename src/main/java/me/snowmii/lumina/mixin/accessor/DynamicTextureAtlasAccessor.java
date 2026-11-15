package me.snowmii.lumina.mixin.accessor;

import java.util.List;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(TextureAtlas.class)
public interface DynamicTextureAtlasAccessor {
    @Accessor("sprites") List<TextureAtlasSprite> lumina$getSprites();
}
