package me.snowmii.lumina.mixin.terrain;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import me.snowmii.lumina.LuminaRenderState;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ModelBlockRenderer.class)
public class BlockRenderMixin {
    @ModifyExpressionValue(method = "tesselateBlock", at = @At(value = "FIELD",
        target = "Lnet/minecraft/client/renderer/block/ModelBlockRenderer;ambientOcclusion:Z", opcode = Opcodes.GETFIELD))
    private boolean lumina$noBakedAoForRays(boolean ambientOcclusion) {
        return ambientOcclusion && !LuminaRenderState.buildingForRays();
    }

    @Inject(method = "tesselateBlock", at = @At("HEAD"))
    private void lumina$recordBlock(
        BlockQuadOutput output, float x, float y, float z, BlockAndTintGetter level, BlockPos pos,
        BlockState blockState, BlockStateModel model, long seed, CallbackInfo ci
    ) {
        if (LuminaRenderState.buildingForRays()) LuminaRenderState.setBlockState(blockState);
    }

    @Inject(method = "tesselateBlock", at = @At("RETURN"))
    private void lumina$clearBlock(
        BlockQuadOutput output, float x, float y, float z, BlockAndTintGetter level, BlockPos pos,
        BlockState blockState, BlockStateModel model, long seed, CallbackInfo ci
    ) {
        LuminaRenderState.clearBlockState();
    }
}
