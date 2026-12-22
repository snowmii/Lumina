package me.snowmii.lumina.mixin.level;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.debug.FrameInstrumentation;
import me.snowmii.lumina.display.WorldOverlays;
import me.snowmii.lumina.frame.WorldOverlayRenderer;
import me.snowmii.lumina.mixin.accessor.EntityRendererInvoker;
import me.snowmii.lumina.setting.FloatingTextMode;
import me.snowmii.lumina.setting.LuminaConfig;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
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
    @Shadow @Final private GameRenderer gameRenderer;
    @Shadow @Final private FeatureRenderDispatcher featureRenderDispatcher;
    @Shadow @Final private SubmitNodeStorage submitNodeStorage;
    @Shadow @Final private LevelRenderState levelRenderState;
    @Shadow private boolean currentFrameRendersEntityOutline;
    @Shadow @Final private SimpleGizmoCollector renderThreadGizmos;
    @Unique private FeatureRenderDispatcher.@Nullable PreparedFrame lumina$overlayFrame;
    @Unique private @Nullable GpuBufferSlice lumina$overlayProjection;
    @Unique private boolean lumina$hasOnTopGizmos;

    @Shadow private void executeSeeThrough(FeatureRenderDispatcher.PreparedFrame frame, RenderTarget target) { throw new AssertionError(); }

    @Override
    public void lumina$renderTracedWorld() {
        if (lumina$overlayFrame != null) { lumina$overlayFrame.close(); lumina$overlayFrame = null; }
        lumina$overlayProjection = null;
        RenderSystem.isRenderingLevel = true;
        try {
            submitNodeStorage.setUseImprovedTransparency(gameRenderer.useImprovedTransparency());
            try (var ignored = FrameInstrumentation.cpu(FrameInstrumentation.Zone.FEATURES)) {
                if (LuminaConfig.INSTANCE.getFloatingTextMode() == FloatingTextMode.RASTERIZED) {
                    var pose = new PoseStack();
                    var camera = levelRenderState.cameraRenderState;
                    var dispatch = ((LevelRenderer) (Object) this).entityRenderDispatcher();
                    for (EntityRenderState entity : levelRenderState.entityRenderStates) {
                        boolean text = entity instanceof TextDisplayEntityRenderState;
                        if (!text && (entity.nameTagAttachment == null || (entity.nameTag == null && entity.scoreText == null))) continue;
                        var renderer = dispatch.getRenderer(entity);
                        var offset = renderer.getRenderOffset(entity);
                        pose.pushPose();
                        try {
                            pose.translate(entity.x - camera.pos.x + offset.x, entity.y - camera.pos.y + offset.y, entity.z - camera.pos.z + offset.z);
                            if (text) renderer.submit(entity, pose, submitNodeStorage, camera);
                            else ((EntityRendererInvoker) renderer).lumina$submitNameDisplay(entity, pose, submitNodeStorage, camera);
                        } finally { pose.popPose(); }
                    }
                }
                lumina$hasOnTopGizmos = WorldOverlays.submitGizmos(renderThreadGizmos, submitNodeStorage, levelRenderState.cameraRenderState);
            }
            var view = RenderSystem.getModelViewStack();
            view.pushMatrix().mul(levelRenderState.cameraRenderState.viewRotationMatrix);
            FeatureRenderDispatcher.PreparedFrame frame;
            try { frame = featureRenderDispatcher.prepareFrame(submitNodeStorage); } finally { view.popMatrix(); }
            if (frame.isEmpty()) frame.close();
            else {
                lumina$overlayFrame = frame;
                lumina$overlayProjection = Lumina.session.worldOverlayProjection();
                Lumina.session.requestOverlayDepth();
            }
            currentFrameRendersEntityOutline = false;
            var callback = levelRenderState.playerCompiledSectionCallback;
            if (callback != null && Lumina.session.isSectionTraceable(levelRenderState.cameraRenderState.blockPos)) callback.run();
        } finally {
            RenderSystem.isRenderingLevel = false;
        }
    }

    @Override
    public void lumina$drawWorldOverlays(RenderTarget target, CameraRenderState camera, GpuBufferSlice fog) {
        var frame = lumina$overlayFrame; var projection = lumina$overlayProjection;
        lumina$overlayFrame = null; lumina$overlayProjection = null;
        if (frame == null) return;
        WorldOverlays.draw(frame, target, camera, fog, projection, lumina$hasOnTopGizmos,
            () -> Lumina.session.copyOverlayDepth(target),
            Lumina.session::renderNativeSeeThrough,
            this::executeSeeThrough);
    }
}
