package me.snowmii.lumina.mixin.accessor;

import me.snowmii.lumina.scene.features.RenderSetupAccess;
import me.snowmii.lumina.scene.features.TextureBindingAccess;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.TextureTransform;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Map;

@Mixin(RenderSetup.class)
public abstract class RenderSetupMixin implements RenderSetupAccess {
    @Shadow @Final Map<?, ?> textures;
    @Shadow @Final TextureTransform textureTransform;
    @Shadow @Final boolean useLightmap;

    @Override
    public @Nullable Identifier lumina$textureLocation(String name) {
        var binding = textures.get(name);
        return binding == null ? null : ((TextureBindingAccess) binding).lumina$location();
    }

    @Override
    public TextureTransform lumina$textureTransform() {
        return textureTransform;
    }

    @Override
    public boolean lumina$useLightmap() {
        return useLightmap;
    }
}
