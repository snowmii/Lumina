package me.snowmii.lumina.mixin.terrain;

import me.snowmii.lumina.LuminaConfig;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.HalfTransparentBlock;
import net.minecraft.world.level.block.TintedGlassBlock;
import net.minecraft.world.level.block.TransparentBlock;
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
    private void lumina$skipRenderingBetweenGlass(
        BlockState state, BlockState neighborState, Direction direction, CallbackInfoReturnable<Boolean> cir
    ) {
        if (!LuminaConfig.INSTANCE.getEnabled()) return;
        if (state.getBlock() instanceof TransparentBlock && neighborState.getBlock() instanceof TransparentBlock) {
            if (!(state.getBlock() instanceof TintedGlassBlock) && !(neighborState.getBlock() instanceof TintedGlassBlock)) {
                cir.setReturnValue(true);
            }
        }
    }
}
