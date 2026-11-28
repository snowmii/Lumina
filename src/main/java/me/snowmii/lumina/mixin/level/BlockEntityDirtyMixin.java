package me.snowmii.lumina.mixin.level;

import me.snowmii.lumina.Lumina;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(BlockEntity.class)
public abstract class BlockEntityDirtyMixin {
    @Inject(method = {"loadWithComponents", "setBlockState"}, at = @At("TAIL"))
    private void lumina$wakeBlockEntity(CallbackInfo callback) {
        BlockEntity blockEntity = (BlockEntity) (Object) this;
        if (blockEntity.getLevel() instanceof ClientLevel) Lumina.luminaRenderer.markBlockEntityDirty(blockEntity);
    }
}
