package me.snowmii.lumina.mixin.level;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.display.WorldOverlays;
import me.snowmii.lumina.session.TracedLevelRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.SectionOcclusionGraph;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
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
public abstract class LevelRendererMixin implements TracedLevelRenderer {
    @Shadow @Final private EntityRenderDispatcher entityRenderDispatcher;
    @Shadow @Final private FeatureRenderDispatcher featureRenderDispatcher;
    @Shadow @Final private SubmitNodeStorage submitNodeStorage;
    @Shadow @Final private LevelRenderState levelRenderState;
    @Shadow @Final private SectionOcclusionGraph sectionOcclusionGraph;
    @Shadow @Final private SimpleGizmoCollector renderThreadGizmos;
    @Shadow private boolean currentFrameRendersEntityOutline;
    @Unique private @Nullable WorldOverlays lumina$overlays;

    @Shadow private void executeSeeThrough(FeatureRenderDispatcher.PreparedFrame frame, RenderTarget target) { throw new AssertionError(); }
    @Shadow private void submitBlockDestroyAnimation(PoseStack pose, SubmitNodeCollector collector, LevelRenderState state) { throw new AssertionError(); }

    @Override
    public void lumina$renderTracedWorld() {
        if (lumina$overlays != null) lumina$overlays.close();
        lumina$overlays = null;
        currentFrameRendersEntityOutline = false;
        RenderSystem.isRenderingLevel = true;
        try {
            lumina$overlays = WorldOverlays.prepare(featureRenderDispatcher, submitNodeStorage, renderThreadGizmos, entityRenderDispatcher, levelRenderState);
        } finally {
            RenderSystem.isRenderingLevel = false;
        }
        lumina$tellVanillaWhatLoaded();
        var playerSectionReady = levelRenderState.playerCompiledSectionCallback;
        if (playerSectionReady != null && Lumina.session.isSectionTraceable(levelRenderState.cameraRenderState.blockPos)) playerSectionReady.run();
    }

    /** Vanilla is told only once which chunks came and went, and needs to know when it draws the world again. */
    @Unique
    private void lumina$tellVanillaWhatLoaded() {
        var chunks = levelRenderState.chunkLoadingRenderState;
        sectionOcclusionGraph.updateLoadedChunks(chunks.addedLoadedChunks, chunks.removedLoadedChunks);
        sectionOcclusionGraph.updateEmptySections(chunks.addedEmptySections, chunks.removedEmptySections);
    }

    @Override
    public void lumina$drawWorldOverlays(RenderTarget target, CameraRenderState camera, GpuBufferSlice fog) {
        try (var overlays = lumina$overlays) {
            lumina$overlays = null;
            if (overlays != null) overlays.draw(target, camera, fog, this::executeSeeThrough);
        }
    }

    @Override
    public void lumina$submitBlockDestroyAnimation(PoseStack pose, SubmitNodeCollector collector, LevelRenderState state) {
        submitBlockDestroyAnimation(pose, collector, state);
    }
}
