package me.snowmii.lumina.mixin.material;

import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.engine.material.EmissiveSprites;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.FluidStateModelSet;
import net.minecraft.client.resources.model.ModelManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ModelManager.class)
public abstract class ModelManagerMixin {
    @Shadow
    private BlockStateModelSet blockStateModelSet;
    @Shadow
    private FluidStateModelSet fluidStateModelSet;

    @Inject(method = "apply", at = @At("RETURN"))
    private void lumina$indexEmissiveSprites(CallbackInfo ci) {
        EmissiveSprites.rebuild(blockStateModelSet, fluidStateModelSet);
        Lumina.luminaRenderer.invalidateGeometryEpoch();
    }
}
