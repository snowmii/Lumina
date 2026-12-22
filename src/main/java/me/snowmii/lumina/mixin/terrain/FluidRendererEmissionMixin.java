package me.snowmii.lumina.mixin.terrain;

import me.snowmii.lumina.materials.Emission;
import me.snowmii.lumina.session.LuminaRenderState;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(FluidRenderer.class)
public abstract class FluidRendererEmissionMixin {
    @Inject(method = "tesselate", at = @At("HEAD"))
    private void lumina$beginFluidEmission(BlockAndTintGetter level, BlockPos pos, FluidRenderer.Output output, BlockState blockState, FluidState fluidState, CallbackInfo ci) {
        if (LuminaRenderState.buildingForRays()) LuminaRenderState.setBlockState(fluidState.createLegacyBlock());
    }

    @Inject(method = "tesselate", at = @At("RETURN"))
    private void lumina$clearFluidEmission(BlockAndTintGetter level, BlockPos pos, FluidRenderer.Output output, BlockState blockState, FluidState fluidState, CallbackInfo ci) {
        LuminaRenderState.clearBlockState();
    }

    /** Vanilla draws water surfaces from both sides; to a ray each copy is one more boundary to cross. */
    @ModifyVariable(method = "addFace", at = @At("HEAD"), argsOnly = true)
    private boolean lumina$oneWaterSurface(boolean fromBehindToo) {
        return fromBehindToo && !LuminaRenderState.buildingWater();
    }

    @ModifyArg(method = "vertex", index = 7, at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/VertexConsumer;addVertex(FFFIFFIIFFF)V"))
    private int lumina$packFluidEmission(int lightCoords) {
        return LuminaRenderState.buildingForRays() ? Emission.packVertexLight(lightCoords, LuminaRenderState.lightEmission()) : lightCoords;
    }
}
