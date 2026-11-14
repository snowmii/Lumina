package me.snowmii.lumina.mixin;

import me.snowmii.lumina.Lumina;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientLevel.class)
public abstract class ClientLevelBlockUpdateMixin {
    @Inject(method = "setBlocksDirty", at = @At("HEAD"))
    private void lumina$batchBlockUpdate(BlockPos pos, BlockState previous, BlockState current, CallbackInfo ci) {
        if (previous != current) Lumina.luminaRenderer.markBlockChanged((ClientLevel) (Object) this, pos, previous, current);
    }
}
