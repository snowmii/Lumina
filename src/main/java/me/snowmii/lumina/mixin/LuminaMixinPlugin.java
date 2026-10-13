package me.snowmii.lumina.mixin;

import net.fabricmc.loader.api.FabricLoader;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;

public final class LuminaMixinPlugin implements IMixinConfigPlugin {
    @Override public boolean shouldApplyMixin(String target, String mixin) {
        return !mixin.startsWith("me.snowmii.lumina.mixin.sodium.") || FabricLoader.getInstance().isModLoaded("sodium");
    }
}
