package me.snowmii.lumina.mixin.level;

import com.llamalad7.mixinextras.sugar.Local;
import me.snowmii.lumina.Lumina;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseEntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(BaseEntityBlock.class)
public abstract class BaseEntityBlockEventMixin {
    @Inject(method = "triggerEvent", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
            target = "Lnet/minecraft/world/level/block/entity/BlockEntity;triggerEvent(II)Z"))
    private void lumina$wakeBlockEntity(BlockState state, Level level, BlockPos pos, int type, int data,
                                        CallbackInfoReturnable<Boolean> callback, @Local BlockEntity blockEntity) {
        if (level.isClientSide()) Lumina.luminaRenderer.markBlockEntityDirty(blockEntity);
    }
}
