package me.snowmii.lumina.mixin.level;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import me.snowmii.lumina.session.LuminaRenderState;
import me.snowmii.lumina.setting.FloatingTextMode;
import me.snowmii.lumina.setting.LuminaConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(EntityRenderer.class)
public abstract class EntityRendererEmissionMixin {
    @Shadow @Final protected EntityRenderDispatcher entityRenderDispatcher;

    @Inject(method = "getBlockLightLevel", at = @At("HEAD"), cancellable = true)
    private void lumina$ownGlowOnly(Entity entity, BlockPos pos, CallbackInfoReturnable<Integer> cir) {
        if (LuminaRenderState.seesOnlyOwnLight()) cir.setReturnValue(0);
    }

    @Inject(method = "getSkyLightLevel", at = @At("HEAD"), cancellable = true)
    private void lumina$ownGlowOnlySky(Entity entity, BlockPos pos, CallbackInfoReturnable<Integer> cir) {
        if (LuminaRenderState.seesOnlyOwnLight()) cir.setReturnValue(0);
    }

    @Inject(method = "extractShadow", at = @At("HEAD"), cancellable = true)
    private void lumina$skipShadowWhileCapturing(EntityRenderState state, Minecraft minecraft, Level level, CallbackInfo ci) {
        if (LuminaRenderState.seesOnlyOwnLight()) {
            state.shadowPieces.clear();
            ci.cancel();
        }
    }

    @WrapWithCondition(
        method = "extractRenderState",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/entity/EntityRenderer;extractNameTags(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/client/renderer/entity/state/EntityRenderState;F)V"
        )
    )
    private boolean lumina$skipNameTagsWhenRasterized(EntityRenderer<?, ?> instance, Entity entity, EntityRenderState state, float partialTick) {
        if (!LuminaRenderState.seesOnlyOwnLight() || LuminaConfig.INSTANCE.getFloatingTextMode() != FloatingTextMode.RASTERIZED) return true;
        if (entityRenderDispatcher.camera != null) state.distanceToCameraSq = entityRenderDispatcher.distanceToSqr(entity);
        return false;
    }
}
