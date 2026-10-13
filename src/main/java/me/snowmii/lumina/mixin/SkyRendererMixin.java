package me.snowmii.lumina.mixin;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.api.textures.GpuTexture;
import me.snowmii.lumina.LuminaConfig;
import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.Pipelines;
import me.snowmii.lumina.Skylight;
import me.snowmii.lumina.SkylightFrame;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.world.level.dimension.DimensionType;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Optional;

@Mixin(SkyRenderer.class)
public abstract class SkyRendererMixin {
    private static final Vector4f WHITE_COLOR = new Vector4f(1.0f, 1.0f, 1.0f, 1.0f);
    private static final Vector3f ZERO_VEC3 = new Vector3f();
    private static final Vector4f CLEAR_COLOR = new Vector4f();

    @Inject(method = "render", at = @At("HEAD"))
    private void lumina$renderAtmosphereSky(GpuBufferSlice fog, SkyRenderState state, CallbackInfo ci) {
        if (!LuminaConfig.INSTANCE.getEnabled()) return;
        if (state.skybox != DimensionType.Skybox.OVERWORLD) return;

        RenderTarget activeTarget = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        GpuTextureView activeColor = activeTarget.getColorTextureView();
        GpuTexture mainColor = activeTarget.getColorTexture();
        if (mainColor == null || activeColor == null) return;

        SkylightFrame skylight = Skylight.INSTANCE.forFrame(Lumina.luminaRenderer.getFrameIndex(), state.sunAngle);

        Matrix4f textureMat = new Matrix4f();
        Vector3f sunDir = skylight.getSunDirection();
        Vector3f moonDir = skylight.getMoonDirection();
        textureMat.set(
            sunDir.x(), sunDir.y(), sunDir.z(), skylight.getSunIntensity(),
            moonDir.x(), moonDir.y(), moonDir.z(), skylight.getMoonIntensity(),
            skylight.getDiskAngularRadiusRadians(), 0.0f, 0.0f, 0.0f,
            0.0f, 0.0f, 0.0f, 1.0f
        );

        RenderSystem.setShaderFog(fog);
        GpuBufferSlice dynamicTransforms = RenderSystem.getDynamicUniforms().writeTransform(
            RenderSystem.getModelViewMatrixCopy(),
            WHITE_COLOR,
            ZERO_VEC3,
            textureMat
        );

        GpuTextureView colorTexture = Lumina.luminaRenderer.skyColorTarget(activeColor.getWidth(0), activeColor.getHeight(0));
        // Raster draws accumulate over transparent black; the HDR sky is composed
        // underneath them in scene-color preservation before RR/final tonemapping.
        RenderSystem.getDevice().createCommandEncoder().clearColorTexture(mainColor, CLEAR_COLOR);

        try (RenderPass renderPass = RenderSystem.getDevice()
                .createCommandEncoder()
                .createRenderPass(() -> "Lumina atmosphere sky", colorTexture, Optional.empty())) {
            renderPass.setPipeline(RenderSystem.getCompiledPipeline(Pipelines.ATMOSPHERE_SKY));
            RenderSystem.bindDefaultUniforms(renderPass);
            renderPass.setUniform("DynamicTransforms", dynamicTransforms);
            renderPass.draw(3, 1, 0, 0);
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
        // Vanilla's sun is (-sin(angle), cos(angle), 0); yaw -azimuth matches Skylight.
        rotated.rotate(Skylight.skyRotation());
        return rotated;
    }
}
