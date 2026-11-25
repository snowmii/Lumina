package me.snowmii.lumina.mixin.level;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.gizmos.DrawableGizmoPrimitives;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.ParticlesRenderState;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.debug.LuminaFrameProfiler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelRenderer.class)
public abstract class DynamicLevelRendererMixin {
    @WrapOperation(
        method = "render",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/LevelRenderer;submitFeatures(Lnet/minecraft/client/renderer/state/level/LevelRenderState;Lnet/minecraft/client/renderer/SubmitNodeCollector;Z)V"
        )
    )
    private void lumina$probeSubmitFeatures(
        LevelRenderer instance,
        net.minecraft.client.renderer.state.level.LevelRenderState state,
        net.minecraft.client.renderer.SubmitNodeCollector collector,
        boolean outline,
        Operation<Void> original
    ) {
        try (var ignored = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.WORLD_FEATURES)) {
            original.call(instance, state, collector, outline);
        }
    }

    @WrapWithCondition(method = "submitFeatures", at = {
        @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/LevelRenderer;submitEntities(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/state/level/LevelRenderState;Lnet/minecraft/client/renderer/SubmitNodeCollector;)V"),
        @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/LevelRenderer;submitBlockEntities(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/state/level/LevelRenderState;Lnet/minecraft/client/renderer/SubmitNodeCollector;)V")
    })
    private boolean lumina$rasterSubmitsEntities(
        LevelRenderer instance, PoseStack poseStack,
        net.minecraft.client.renderer.state.level.LevelRenderState state, SubmitNodeCollector collector
    ) {
        return !Lumina.skipsWorldRaster();
    }

    @WrapWithCondition(method = "submitFeatures", at = {
        @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/LevelRenderer;submitBlockDestroyAnimation(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/LevelRenderState;)V"),
        @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/LevelRenderer;submitBlockOutline(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/LevelRenderState;)V")
    })
    private boolean lumina$rasterSubmitsBlockOverlays(
        LevelRenderer instance, PoseStack poseStack, SubmitNodeCollector collector,
        net.minecraft.client.renderer.state.level.LevelRenderState state
    ) {
        return !Lumina.skipsWorldRaster();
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
        return !Lumina.skipsWorldRaster();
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
                return original.call(dispatcher, submits);
            }
        } finally {
            graphSetupScope = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.WORLD_GRAPH_SETUP);
        }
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
