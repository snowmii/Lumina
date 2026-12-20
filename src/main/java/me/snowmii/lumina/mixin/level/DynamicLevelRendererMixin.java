package me.snowmii.lumina.mixin.level;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.debug.LuminaFrameProfiler;
import me.snowmii.lumina.display.WorldOverlays;
import me.snowmii.lumina.frame.DLSSIntegration;
import me.snowmii.lumina.frame.WorldOverlayRenderer;
import me.snowmii.lumina.mixin.accessor.EntityRendererInvoker;
import me.snowmii.lumina.setting.FloatingTextMode;
import me.snowmii.lumina.setting.LuminaConfig;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.entity.state.TextDisplayEntityRenderState;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.gizmos.SimpleGizmoCollector;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

@Mixin(LevelRenderer.class)
public abstract class DynamicLevelRendererMixin implements WorldOverlayRenderer {
    @Shadow
    @Final
    private GameRenderer gameRenderer;
    @Shadow
    @Final
    private FeatureRenderDispatcher featureRenderDispatcher;
    @Shadow
    @Final
    private SubmitNodeStorage submitNodeStorage;
    @Shadow
    @Final
    private LevelRenderState levelRenderState;
    @Shadow
    private boolean currentFrameRendersEntityOutline;
    @Shadow
    @Final
    private SimpleGizmoCollector renderThreadGizmos;
    @Unique
    private FeatureRenderDispatcher.@Nullable PreparedFrame lumina$overlayFrame;
    @Unique
    private @Nullable GpuBufferSlice lumina$overlayProjection;
    @Unique
    private boolean lumina$hasOnTopGizmos;

    @Unique
    private static void lumina$submitFloatingText(
        LevelRenderer levelRenderer, PoseStack pose, LevelRenderState state, SubmitNodeCollector collector
    ) {
        var camera = state.cameraRenderState;
        var dispatch = levelRenderer.entityRenderDispatcher();
        for (EntityRenderState entity : state.entityRenderStates) {
            boolean textDisplay = entity instanceof TextDisplayEntityRenderState;
            if (!textDisplay && (entity.nameTagAttachment == null ||
                (entity.nameTag == null && entity.scoreText == null))) continue;
            var renderer = dispatch.getRenderer(entity);
            var offset = renderer.getRenderOffset(entity);
            pose.pushPose();
            try {
                pose.translate(entity.x - camera.pos.x + offset.x, entity.y - camera.pos.y + offset.y,
                    entity.z - camera.pos.z + offset.z);
                if (textDisplay) {
                    renderer.submit(entity, pose, collector, camera);
                } else {
                    ((EntityRendererInvoker) renderer).lumina$submitNameDisplay(entity, pose, collector, camera);
                }
            } finally {
                pose.popPose();
            }
        }
    }

    @Shadow
    private void executeSeeThrough(FeatureRenderDispatcher.PreparedFrame frame, RenderTarget target) {
        throw new AssertionError();
    }

    @Override
    public void lumina$renderTracedWorld() {
        lumina$closeOverlayFrame();
        RenderSystem.isRenderingLevel = true;
        try {
            submitNodeStorage.setUseImprovedTransparency(gameRenderer.useImprovedTransparency());
            try (var ignored = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.WORLD_FEATURES)) {
                lumina$submitOverlays();
            }
            try (var ignored = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.WORLD_PREPARE)) {
                lumina$prepareOverlays();
            }
            currentFrameRendersEntityOutline = false;
            lumina$reportPlayerSectionReady();
        } finally {
            RenderSystem.isRenderingLevel = false;
        }
    }

    @Unique
    private void lumina$submitOverlays() {
        var pose = new PoseStack();
        if (LuminaConfig.INSTANCE.getFloatingTextMode() == FloatingTextMode.RASTERIZED) {
            lumina$submitFloatingText((LevelRenderer) (Object) this, pose, levelRenderState, submitNodeStorage);
        }
        lumina$hasOnTopGizmos = WorldOverlays.submitGizmos(renderThreadGizmos, submitNodeStorage, levelRenderState.cameraRenderState);
    }

    @Unique
    private void lumina$prepareOverlays() {
        var view = RenderSystem.getModelViewStack();
        view.pushMatrix().mul(levelRenderState.cameraRenderState.viewRotationMatrix);
        FeatureRenderDispatcher.PreparedFrame frame;
        try {
            frame = featureRenderDispatcher.prepareFrame(submitNodeStorage);
        } finally {
            view.popMatrix();
        }
        if (frame.isEmpty()) {
            frame.close();
            return;
        }
        lumina$overlayFrame = frame;
        lumina$overlayProjection = Lumina.dlssLoaded ? DLSSIntegration.worldOverlayProjection() : null;
        Lumina.luminaRenderer.requestOverlayDepth();
    }

    @Unique
    private void lumina$reportPlayerSectionReady() {
        var callback = levelRenderState.playerCompiledSectionCallback;
        if (callback != null && Lumina.luminaRenderer.isSectionTraceable(levelRenderState.cameraRenderState.blockPos)) {
            callback.run();
        }
    }

    @Override
    public void lumina$drawWorldOverlays(RenderTarget target, CameraRenderState camera, GpuBufferSlice fog) {
        var frame = lumina$overlayFrame;
        var projection = lumina$overlayProjection;
        lumina$overlayFrame = null;
        lumina$overlayProjection = null;
        if (frame == null) return;
        WorldOverlays.draw(
            frame,
            target,
            camera,
            fog,
            projection,
            lumina$hasOnTopGizmos,
            () -> Lumina.luminaRenderer.copyOverlayDepth(target),
            Lumina.dlssLoaded ? DLSSIntegration::renderNativeSeeThrough : null,
            this::executeSeeThrough
        );
    }

    @Unique
    private void lumina$closeOverlayFrame() {
        if (lumina$overlayFrame != null) lumina$overlayFrame.close();
        lumina$overlayFrame = null;
        lumina$overlayProjection = null;
    }
}
