package me.snowmii.lumina.mixin.level;

import me.snowmii.lumina.engine.geometry.FeatureCapture;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.layers.CustomHeadLayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

@Mixin(CustomHeadLayer.class)
public class CustomHeadLayerMixin {
    @ModifyVariable(method = "submit(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;ILnet/minecraft/client/renderer/entity/state/LivingEntityRenderState;FF)V",
        at = @At("HEAD"), argsOnly = true)
    private SubmitNodeCollector lumina$headAttachmentCollector(SubmitNodeCollector collector) {
        return FeatureCapture.headAttachmentCollector(collector);
    }
}
