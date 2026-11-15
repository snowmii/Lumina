package me.snowmii.lumina.mixin.level;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import me.snowmii.lumina.LuminaConfig;
import me.snowmii.lumina.frame.Skylight;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(SkyRenderer.class)
public abstract class SkyRendererMixin {

    @Inject(method = "render", at = @At("HEAD"), cancellable = true)
    private void lumina$renderAtmosphereSky(GpuBufferSlice fog, SkyRenderState state, CallbackInfo ci) {
        if (LuminaConfig.INSTANCE.getEnabled()) {
            ci.cancel();
        }
    }

    @Inject(method = "renderSkyDisc", at = @At("HEAD"), cancellable = true)
    private void lumina$suppressVanillaSkyDisc(CallbackInfo ci) {
        if (LuminaConfig.INSTANCE.getEnabled()) ci.cancel();
    }

    @Inject(method = "renderDarkDisc", at = @At("HEAD"), cancellable = true)
    private void lumina$suppressDarkDisc(CallbackInfo ci) {
        if (LuminaConfig.INSTANCE.getEnabled()) ci.cancel();
    }

    @Inject(method = "renderSunriseAndSunset", at = @At("HEAD"), cancellable = true)
    private void lumina$cancelSunriseAndSunset(CallbackInfo ci) {
        if (LuminaConfig.INSTANCE.getEnabled()) {
            ci.cancel();
        }
    }

    @Inject(method = "renderSun", at = @At("HEAD"), cancellable = true)
    private void lumina$suppressVanillaSun(CallbackInfo ci) {
        if (LuminaConfig.INSTANCE.getEnabled()) {
            ci.cancel();
        }
    }

    @Inject(method = "renderMoon", at = @At("HEAD"), cancellable = true)
    private void lumina$suppressVanillaMoon(CallbackInfo ci) {
        if (LuminaConfig.INSTANCE.getEnabled()) ci.cancel();
    }

    @ModifyVariable(method = {"renderSunMoonAndStars", "renderSunriseAndSunset"}, at = @At("HEAD"), argsOnly = true, ordinal = 0)
    private PoseStack lumina$rotateCelestials(PoseStack pose) {
        if (!LuminaConfig.INSTANCE.getEnabled()) return pose;
        PoseStack rotated = new PoseStack();
        rotated.mulPose(pose.last().pose());
        rotated.rotate(Skylight.skyRotation());
        return rotated;
    }
}
