package me.snowmii.lumina.scene.features;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.rendertype.RenderType;

public interface VertexBuilderOverride {
    VertexConsumer lumina$vertexBuilder(RenderType type);
}
