package me.snowmii.lumina.mixin.level;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import me.snowmii.lumina.engine.geometry.FeatureCapture;
import net.minecraft.client.renderer.PlayerSkinRenderCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(PlayerSkinRenderCache.class)
public abstract class PlayerSkinRenderCacheMixin {
    @ModifyExpressionValue(method = {"lookup", "createLookup"}, at = @At(value = "INVOKE",
            target = "Lcom/google/common/cache/LoadingCache;getUnchecked(Ljava/lang/Object;)Ljava/lang/Object;"))
    private Object lumina$observeSkinLookup(Object lookup) {
        FeatureCapture.observeSkinLookup(lookup);
        return lookup;
    }
}
