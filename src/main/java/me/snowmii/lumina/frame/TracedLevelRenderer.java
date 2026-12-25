package me.snowmii.lumina.frame;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import net.minecraft.client.renderer.state.level.CameraRenderState;

public interface TracedLevelRenderer {
    void lumina$renderTracedWorld();
    void lumina$drawWorldOverlays(RenderTarget target, CameraRenderState camera, GpuBufferSlice fog);
}
