package me.snowmii.lumina.mixin.level;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.ProjectionType;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import me.snowmii.lumina.FloatingTextMode;
import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.LuminaConfig;
import me.snowmii.lumina.debug.LuminaFrameProfiler;
import me.snowmii.lumina.engine.geometry.FeatureCapture;
import me.snowmii.lumina.frame.DLSSIntegration;
import me.snowmii.lumina.frame.WorldOverlayRenderer;
import me.snowmii.lumina.mixin.accessor.EntityRendererInvoker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.entity.state.TextDisplayEntityRenderState;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.gizmos.DrawableGizmoPrimitives;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.state.level.ParticlesRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelRenderer.class)
public abstract class DynamicLevelRendererMixin implements WorldOverlayRenderer {
    @Shadow private void executeSeeThrough(FeatureRenderDispatcher.PreparedFrame frame, RenderTarget target) {
        throw new AssertionError();
    }

    @Unique private boolean lumina$gatherOverlays;
    @Unique private FeatureRenderDispatcher.PreparedFrame lumina$overlayFrame;
    @Unique private GpuBufferSlice lumina$overlayProjection;

    @Override
    public void lumina$beginWorldOverlays() {
        lumina$gatherOverlays = true;
    }

    @Override
    public void lumina$endWorldOverlays() {
        var frame = lumina$overlayFrame;
        lumina$overlayFrame = null;
        lumina$overlayProjection = null;
        lumina$gatherOverlays = false;
        if (frame != null) frame.close();
    }

    @Override
    public void lumina$drawWorldOverlays(RenderTarget target, CameraRenderState camera, GpuBufferSlice fog) {
        var frame = lumina$overlayFrame;
        if (frame == null || target.getColorTextureView() == null || !Lumina.luminaRenderer.copyOverlayDepth(target)) return;
        var view = RenderSystem.getModelViewStack();
        var previousFog = RenderSystem.getShaderFog();
        var previousProjection = RenderSystem.getProjectionMatrixBuffer();
        var previousProjectionType = RenderSystem.getProjectionType();
        view.pushMatrix().mul(camera.viewRotationMatrix);
        RenderSystem.setShaderFog(fog);
        if (lumina$overlayProjection != null) {
            RenderSystem.setProjectionMatrix(lumina$overlayProjection, ProjectionType.PERSPECTIVE);
        }
        try {
            var descriptor = RenderPassDescriptor.builder(() -> "Lumina world overlays")
                .withColorAttachment(target.getColorTextureView())
                .withDepthAttachment(target.getDepthTextureView())
                .build();
            try (var pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(descriptor)) {
                RenderSystem.bindDefaultUniforms(pass);
                frame.executeSolid(pass);
                frame.executeTranslucent(pass);
                frame.executeTranslucentAfterTerrain(pass);
            }
            if (frame.hasAnySeeThrough() && (!Lumina.mcDlssLoaded || !DLSSIntegration.renderNativeSeeThrough(target, frame))) {
                executeSeeThrough(frame, target);
            }
        } finally {
            if (lumina$overlayProjection != null) RenderSystem.setProjectionMatrix(previousProjection, previousProjectionType);
            RenderSystem.setShaderFog(previousFog);
            view.popMatrix();
        }
    }

    @WrapOperation(
        method = "render",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/LevelRenderer;submitFeatures(Lnet/minecraft/client/renderer/state/level/LevelRenderState;Lnet/minecraft/client/renderer/SubmitNodeCollector;Z)V"
        )
    )
    private void lumina$probeSubmitFeatures(
        LevelRenderer instance,
        LevelRenderState state,
        net.minecraft.client.renderer.SubmitNodeCollector collector,
        boolean outline,
        Operation<Void> original
    ) {
        try (var ignored = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.WORLD_FEATURES)) {
            original.call(instance, state, collector, outline);
        }
    }

    @WrapOperation(method = "submitFeatures", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/LevelRenderer;submitEntities(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/state/level/LevelRenderState;Lnet/minecraft/client/renderer/SubmitNodeCollector;)V"))
    private void lumina$rasterSubmitsEntities(LevelRenderer instance, PoseStack pose, LevelRenderState state,
        SubmitNodeCollector collector, Operation<Void> original
    ) {
        if (!Lumina.skipsWorldRaster()) {
            original.call(instance, pose, state, collector);
        } else if (lumina$gatherOverlays && LuminaConfig.INSTANCE.getFloatingTextMode() == FloatingTextMode.RASTERIZED) {
            var camera = state.cameraRenderState;
            var liveCamera = Minecraft.getInstance().gameRenderer.mainCamera();
            var viewer = liveCamera.isDetached() ? null : liveCamera.entity();
            var dispatch = instance.entityRenderDispatcher();
            for (EntityRenderState entity : state.entityRenderStates) {
                boolean textDisplay = entity instanceof TextDisplayEntityRenderState;
                if (!textDisplay && (entity.nameTagAttachment == null || (entity.nameTag == null && entity.scoreText == null))) continue;
                if (viewer != null && FeatureCapture.sourceEntity(entity) == viewer) continue;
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
    }

    @WrapWithCondition(method = "submitFeatures", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/LevelRenderer;submitBlockEntities(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/state/level/LevelRenderState;Lnet/minecraft/client/renderer/SubmitNodeCollector;)V"))
    private boolean lumina$rasterSubmitsBlockEntities(LevelRenderer instance, PoseStack pose,
        LevelRenderState state, SubmitNodeCollector collector
    ) {
        return !Lumina.skipsWorldRaster();
    }

    @WrapWithCondition(method = "submitFeatures", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/LevelRenderer;submitBlockDestroyAnimation(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/LevelRenderState;)V"))
    private boolean lumina$submitBlockCracks(LevelRenderer instance, PoseStack pose, SubmitNodeCollector collector,
        LevelRenderState state
    ) {
        return !Lumina.skipsWorldRaster();
    }

    @WrapWithCondition(method = "submitFeatures", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/LevelRenderer;submitBlockOutline(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/LevelRenderState;)V"))
    private boolean lumina$submitBlockOutline(LevelRenderer instance, PoseStack pose,
        SubmitNodeCollector collector, LevelRenderState state
    ) {
        return !Lumina.skipsWorldRaster() || lumina$gatherOverlays;
    }

    @WrapWithCondition(method = "submitFeatures", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/state/level/ParticlesRenderState;submit(Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V"))
    private boolean lumina$rasterSubmitsParticles(
        ParticlesRenderState particles, SubmitNodeCollector collector, CameraRenderState camera
    ) {
        return !Lumina.skipsWorldRaster();
    }

    @WrapWithCondition(method = "submitFeatures", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/gizmos/DrawableGizmoPrimitives;submit(Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;Z)V"))
    private boolean lumina$rasterSubmitsGizmos(
        DrawableGizmoPrimitives primitives, SubmitNodeCollector collector, CameraRenderState camera, boolean onTop
    ) {
        return !Lumina.skipsWorldRaster() || (lumina$gatherOverlays && !onTop && !primitives.isEmpty());
    }

    @org.spongepowered.asm.mixin.Unique
    private me.snowmii.lumina.vk.Profiler.Scope graphSetupScope;

    @WrapOperation(method = "render", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher;prepareFrame(Lnet/minecraft/client/renderer/SubmitNodeStorage;)Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;"))
    private FeatureRenderDispatcher.PreparedFrame lumina$captureWorld(
        FeatureRenderDispatcher dispatcher, SubmitNodeStorage submits,
        Operation<FeatureRenderDispatcher.PreparedFrame> original
    ) {
        try (var ignored = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.WORLD_PREPARE)) {
            try (var prep = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.FEATURE_PREPARE)) {
                var frame = original.call(dispatcher, submits);
                if (lumina$gatherOverlays && !frame.isEmpty()) {
                    lumina$overlayFrame = frame;
                    lumina$overlayProjection = Lumina.mcDlssLoaded ? DLSSIntegration.worldOverlayProjection() : null;
                    Lumina.luminaRenderer.requestOverlayDepth();
                }
                return frame;
            }
        } finally {
            graphSetupScope = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.WORLD_GRAPH_SETUP);
        }
    }

    @WrapOperation(method = "render", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;close()V"))
    private void lumina$closePreparedFrame(FeatureRenderDispatcher.PreparedFrame frame, Operation<Void> original) {
        if (frame != lumina$overlayFrame) original.call(frame);
    }

    @WrapOperation(
        method = "render",
        at = {
            @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/LevelRenderer;prepareChunkRenders(Lorg/joml/Matrix4fc;Z)Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;"),
            @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/LevelRenderer;prepareChunkRendersIndirect(Lorg/joml/Matrix4fc;Z)Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;")
        }
    )
    private net.minecraft.client.renderer.chunk.ChunkSectionsToRender lumina$probePrepareChunks(
        LevelRenderer instance,
        org.joml.Matrix4fc matrix,
        boolean respectTranslucentOrder,
        Operation<net.minecraft.client.renderer.chunk.ChunkSectionsToRender> original
    ) {
        if (Lumina.skipsWorldRaster()) return null;
        try (var ignored = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.WORLD_CHUNKS)) {
            return original.call(instance, matrix, respectTranslucentOrder);
        }
    }

    @WrapOperation(
        method = "render",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder;execute(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder$Inspector;)V"
        )
    )
    private void lumina$probeExecuteFrameGraph(
        com.mojang.blaze3d.framegraph.FrameGraphBuilder instance,
        com.mojang.blaze3d.resource.GraphicsResourceAllocator allocator,
        com.mojang.blaze3d.framegraph.FrameGraphBuilder.Inspector inspector,
        Operation<Void> original
    ) {
        if (graphSetupScope != null) {
            graphSetupScope.close();
            graphSetupScope = null;
        }
        try (var ignored = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.WORLD_GRAPH)) {
            original.call(instance, allocator, inspector);
        }
    }

    @Inject(method = "render", at = @At("RETURN"))
    private void lumina$cleanupGraphSetupScope(CallbackInfo ci) {
        if (graphSetupScope != null) {
            graphSetupScope.close();
            graphSetupScope = null;
        }
    }

    @WrapWithCondition(method = "render", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/LevelRenderer;addMainPass(Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder;Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;Z)V"))
    private boolean lumina$renderWorldMainPass(
        LevelRenderer renderer, com.mojang.blaze3d.framegraph.FrameGraphBuilder graph,
        FeatureRenderDispatcher.PreparedFrame features, com.mojang.renderpearl.api.buffers.GpuBufferSlice fog,
        net.minecraft.client.renderer.chunk.ChunkSectionsToRender chunks, boolean flag
    ) {
        return chunks != null;
    }

    @Inject(method = "addSkyPass", at = @At("HEAD"), cancellable = true)
    private void lumina$skipRasterSky(CallbackInfo ci) {
        if (Lumina.skipsWorldRaster()) ci.cancel();
    }

    // Raster meshing is off in ray-traced mode, so vanilla's level-loading screen would wait for a
    // compiled raster section until its 30 s timeout. Report the camera section as ready once Lumina can trace it.
    @Inject(method = "isSectionCompiledAndVisible", at = @At("HEAD"), cancellable = true)
    private void lumina$sectionReadyForRayTracing(
        net.minecraft.core.BlockPos blockPos, long chunkFadeDuration,
        org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<Boolean> cir
    ) {
        if (Lumina.skipsWorldRaster()) {
            cir.setReturnValue(Lumina.luminaRenderer.isSectionTraceable(blockPos));
        }
    }
}
