package me.snowmii.lumina.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import me.snowmii.lumina.engine.geometry.DynamicGeometryCapture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import me.snowmii.lumina.LuminaConfig;
import me.snowmii.lumina.LuminaFrameProfiler;
import me.snowmii.lumina.PrimarySurfaceMode;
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

    @org.spongepowered.asm.mixin.Unique
    private me.snowmii.lumina.vk.Profiler.Scope graphSetupScope;

    @WrapOperation(method = "render", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher;prepareFrame(Lnet/minecraft/client/renderer/SubmitNodeStorage;)Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;"))
    private FeatureRenderDispatcher.PreparedFrame lumina$captureWorld(
        FeatureRenderDispatcher dispatcher, SubmitNodeStorage submits,
        Operation<FeatureRenderDispatcher.PreparedFrame> original
    ) {
        DynamicGeometryCapture.begin(Minecraft.getInstance().gameRenderer.gameRenderState().levelRenderState.cameraRenderState.pos);
        try (var ignored = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.WORLD_PREPARE)) {
            FeatureRenderDispatcher.PreparedFrame frame;
            try (var prep = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.FEATURE_PREPARE)) {
                frame = original.call(dispatcher, submits);
            }
            var packing = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.DYNAMIC_PACK);
            try {
                DynamicGeometryCapture.finish();
            } finally {
                packing.close();
            }
            return frame;
        } finally {
            DynamicGeometryCapture.end();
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

    @Inject(
        method = {
            "addSkyPass",
            "executeSolid",
            "executeClassicTransparency",
            "executeOit",
            "executeOitWaterMask",
            "executeSeeThrough",
            "executeAlwaysOnTop",
            "executeOutline"
        },
        at = @At("HEAD"),
        cancellable = true
    )
    private void lumina$skipWorldRasterPassesInRayTracedMode(CallbackInfo ci) {
        if (LuminaConfig.INSTANCE.getEnabled()
            && LuminaConfig.INSTANCE.getPrimarySurfaceMode() == PrimarySurfaceMode.RAY_TRACED) {
            ci.cancel();
        }
    }
}
