package me.snowmii.lumina.mixin.accessor;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(EntityRenderer.class)
public interface EntityRendererInvoker {
    @Invoker("submitNameDisplay")
    void lumina$submitNameDisplay(EntityRenderState state, PoseStack pose, SubmitNodeCollector collector,
                                  CameraRenderState camera);

    @Invoker("getBlockLightLevel")
    int lumina$getBlockLightLevel(Entity entity, BlockPos pos);
}
