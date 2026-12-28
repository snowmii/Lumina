package me.snowmii.lumina.scene.features;

import net.minecraft.client.renderer.rendertype.TextureTransform;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;

public interface RenderSetupAccess {
    @Nullable Identifier lumina$textureLocation(String name);
    TextureTransform lumina$textureTransform();
    boolean lumina$useLightmap();
}
