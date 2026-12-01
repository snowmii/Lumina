package me.snowmii.lumina.mixin.terrain;

import me.snowmii.lumina.LuminaRenderState;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.HalfTransparentBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(HalfTransparentBlock.class)
public abstract class HalfTransparentBlockMixin extends Block {
    public HalfTransparentBlockMixin(Properties properties) {
        super(properties);
    }

    @Inject(method = "skipRendering", at = @At("HEAD"), cancellable = true)
    private void lumina$skipRenderingAgainstFullFace(
        BlockState state, BlockState neighborState, Direction direction, CallbackInfoReturnable<Boolean> cir
    ) {
        if (!LuminaRenderState.buildingForRays()) return;
        if (neighborState.canOcclude() && Block.isFaceFull(neighborState.getFaceOcclusionShape(direction.getOpposite()), direction.getOpposite())) {
            cir.setReturnValue(true);
        }
    }
}
