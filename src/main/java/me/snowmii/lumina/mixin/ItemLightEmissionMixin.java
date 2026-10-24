package me.snowmii.lumina.mixin;

import me.snowmii.lumina.LuminaConfig;
import me.snowmii.lumina.engine.geometry.DynamicGeometryCapture;
import net.minecraft.client.renderer.item.ItemModelResolver;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.world.entity.ItemOwner;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Held and dropped block items (torches, lanterns, glowstone) emit their block's light in the ray scene. */
@Mixin(ItemModelResolver.class)
public abstract class ItemLightEmissionMixin {
    @Inject(method = "updateForTopItem", at = @At("TAIL"))
    private void lumina$recordEmission(
        ItemStackRenderState output, ItemStack item, ItemDisplayContext displayContext,
        @Nullable Level level, @Nullable ItemOwner owner, int seed, CallbackInfo ci
    ) {
        int emission = 0;
        if (LuminaConfig.INSTANCE.getEnabled() && LuminaConfig.INSTANCE.getDynamicGeometryTracing()
            && item.getItem() instanceof BlockItem blockItem) {
            emission = blockItem.getBlock().defaultBlockState().getLightEmission();
        }
        output.setData(DynamicGeometryCapture.ITEM_EMISSION, emission > 0 ? emission : null);
    }
}
