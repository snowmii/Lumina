package me.snowmii.lumina.frame;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import net.minecraft.client.renderer.state.level.CameraRenderState;

public interface WorldOverlayRenderer {
    void lumina$beginWorldOverlays();

    void lumina$drawWorldOverlays(RenderTarget target, CameraRenderState camera, GpuBufferSlice fog);

    void lumina$endWorldOverlays();
}
