package me.snowmii.lumina.mixin.accessor;

import me.snowmii.lumina.scene.features.TextureBindingAccess;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(targets = "net.minecraft.client.renderer.rendertype.RenderSetup$TextureBinding")
public abstract class TextureBindingMixin implements TextureBindingAccess {
    @Shadow public abstract Identifier location();

    @Override
    public Identifier lumina$location() {
        return location();
    }
}
