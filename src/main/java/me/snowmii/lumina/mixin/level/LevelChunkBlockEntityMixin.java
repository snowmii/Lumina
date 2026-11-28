package me.snowmii.lumina.mixin.level;

import me.snowmii.lumina.Lumina;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelChunk.class)
public abstract class LevelChunkBlockEntityMixin {
    @Inject(method = "setBlockEntity", at = @At("TAIL"))
    private void lumina$registerBlockEntity(BlockEntity blockEntity, CallbackInfo callback) {
        LevelChunk chunk = (LevelChunk) (Object) this;
        if (chunk.getLevel().isClientSide()) Lumina.luminaRenderer.registerBlockEntity(blockEntity);
    }

    @Inject(method = "removeBlockEntity", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
            target = "Lnet/minecraft/world/level/block/entity/BlockEntity;setRemoved()V"))
    private void lumina$removeBlockEntity(BlockPos pos, CallbackInfo callback) {
        LevelChunk chunk = (LevelChunk) (Object) this;
        if (chunk.getLevel().isClientSide()) Lumina.luminaRenderer.removeBlockEntity(pos);
    }
}
