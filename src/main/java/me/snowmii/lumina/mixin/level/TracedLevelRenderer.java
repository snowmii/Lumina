package me.snowmii.lumina.mixin.level;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;

public interface TracedLevelRenderer {
    void lumina$renderTracedWorld();
    void lumina$drawWorldOverlays(RenderTarget target, CameraRenderState camera, GpuBufferSlice fog);
    void lumina$submitBlockDestroyAnimation(PoseStack pose, SubmitNodeCollector collector, LevelRenderState state);
}
