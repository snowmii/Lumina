package me.snowmii.lumina.mixin.terrain;

import me.snowmii.lumina.scene.terrain.TerrainBlockRules;
import me.snowmii.lumina.session.LuminaRenderState;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.CrossCollisionBlock;
import net.minecraft.world.level.block.IronBarsBlock;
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
    private void lumina$skipRenderingBetweenGlassPanes(BlockState state, BlockState neighbor, Direction dir, CallbackInfoReturnable<Boolean> cir) {
        if (!LuminaRenderState.buildingForRays() || !TerrainBlockRules.isGlassPane(state) || !neighbor.is(state.getBlock()) || dir.getAxis().isHorizontal()) return;
        cir.setReturnValue((!state.getValue(NORTH) || neighbor.getValue(NORTH))
            && (!state.getValue(SOUTH) || neighbor.getValue(SOUTH))
            && (!state.getValue(EAST) || neighbor.getValue(EAST))
            && (!state.getValue(WEST) || neighbor.getValue(WEST)));
    }
}
