package me.snowmii.lumina.frame;

import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;

public interface HdrPipelineAccess {
    void lumina$setRgba16fVariant(VulkanRenderPipeline variant);

    VulkanRenderPipeline lumina$rgba16fVariant();
}
