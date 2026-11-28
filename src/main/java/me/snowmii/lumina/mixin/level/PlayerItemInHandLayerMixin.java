package me.snowmii.lumina.mixin.level;

import me.snowmii.lumina.engine.geometry.FeatureCapture;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.layers.PlayerItemInHandLayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

@Mixin(PlayerItemInHandLayer.class)
public class PlayerItemInHandLayerMixin {
    @ModifyArg(method = "renderItemHeldToEye", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/item/ItemStackRenderState;submit(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;III)V"),
        index = 1)
    private SubmitNodeCollector lumina$eyeItemCollector(SubmitNodeCollector collector) {
        return FeatureCapture.headAttachmentCollector(collector);
    }
}
