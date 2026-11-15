package me.snowmii.lumina.mixin.accessor;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.texture.SpriteContents;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(SpriteContents.class)
public interface SpriteContentsAccessor {
    @Accessor("originalImage")
    NativeImage lumina$getOriginalImage();

    @Accessor("byMipLevel")
    void lumina$setMipLevels(NativeImage[] mipLevels);

    @Accessor("byMipLevel")
    NativeImage[] lumina$getMipLevels();
}
