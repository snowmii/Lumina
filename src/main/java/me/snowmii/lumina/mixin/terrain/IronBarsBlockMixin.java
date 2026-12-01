package me.snowmii.lumina.mixin.terrain;

import me.snowmii.lumina.LuminaRenderState;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CrossCollisionBlock;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.StainedGlassPaneBlock;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(IronBarsBlock.class)
public abstract class IronBarsBlockMixin extends CrossCollisionBlock {
    public IronBarsBlockMixin(BlockBehaviour.Properties properties) {
        super(2.0F, 16.0F, 2.0F, 16.0F, 16.0F, properties);
    }

    @Inject(method = "skipRendering", at = @At("HEAD"), cancellable = true)
    private void lumina$skipRenderingBetweenGlassPanes(
        BlockState state, BlockState neighborState, Direction direction, CallbackInfoReturnable<Boolean> cir
    ) {
        if (!LuminaRenderState.buildingForRays()) return;
        boolean isPane = state.is(Blocks.GLASS_PANE) || state.getBlock() instanceof StainedGlassPaneBlock;
        boolean isNeighborPane = neighborState.is(Blocks.GLASS_PANE) || neighborState.getBlock() instanceof StainedGlassPaneBlock;
        if (isPane && isNeighborPane) {
            if (!direction.getAxis().isHorizontal()) {
                cir.setReturnValue(true);
                return;
            }
            if (state.getValue(PROPERTY_BY_DIRECTION.get(direction)) &&
                neighborState.getValue(PROPERTY_BY_DIRECTION.get(direction.getOpposite()))) {
                cir.setReturnValue(true);
            }
        }
    }
}
