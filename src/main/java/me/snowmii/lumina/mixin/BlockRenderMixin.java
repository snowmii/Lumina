package me.snowmii.lumina.mixin;

import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ModelBlockRenderer.class)
public class BlockRenderMixin {
    @Mutable
    @Final
    @Shadow private boolean ambientOcclusion;

    @Inject(method = "tesselateBlock", at = @At("HEAD"))
    private void lumina$disableAo(
        BlockQuadOutput output, float x, float y, float z, BlockAndTintGetter level, BlockPos pos,
        BlockState blockState, BlockStateModel model, long seed, CallbackInfo ci
    ) {
        ambientOcclusion = false;
        // Do not force cull=false: glass/cutout faces against solids and lamps stay in the
        // translucent mesh, shade nearly black, and read as broken dark faces on the glass.
    }
}
