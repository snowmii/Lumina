package me.snowmii.lumina.mixin.terrain;

import me.snowmii.lumina.Lumina;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientLevel.class)
public abstract class ClientLevelTerrainMixin {
    @Inject(method = "setBlocksDirty", at = @At("HEAD"))
    private void lumina$blockChanged(BlockPos pos, BlockState prev, BlockState next, CallbackInfo ci) {
        if (prev != next) Lumina.session.markDirty(pos);
    }

    @Inject(method = "onChunkLoaded", at = @At("TAIL"))
    private void lumina$columnLoaded(ChunkPos pos, CallbackInfo ci) {
        Lumina.session.loadColumn((ClientLevel) (Object) this, pos);
    }

    @Inject(method = "unload", at = @At("HEAD"))
    private void lumina$columnUnloaded(LevelChunk chunk, CallbackInfo ci) {
        Lumina.session.onChunkUnload(chunk.getPos());
    }
}
