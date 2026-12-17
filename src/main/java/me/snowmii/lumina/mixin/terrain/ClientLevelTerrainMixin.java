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
    private void lumina$blockChanged(BlockPos pos, BlockState previous, BlockState current, CallbackInfo ci) {
        if (previous != current) {
            Lumina.luminaRenderer.markBlockChanged(
                (ClientLevel) (Object) this, pos, previous.hasBlockEntity() || current.hasBlockEntity()
            );
        }
    }

    @Inject(method = "onChunkLoaded", at = @At("TAIL"))
    private void lumina$columnLoaded(ChunkPos pos, CallbackInfo ci) {
        Lumina.luminaRenderer.loadColumn((ClientLevel) (Object) this, pos.x(), pos.z());
    }

    @Inject(method = "unload", at = @At("HEAD"))
    private void lumina$columnUnloaded(LevelChunk chunk, CallbackInfo ci) {
        Lumina.luminaRenderer.unloadColumn((ClientLevel) (Object) this, chunk.getPos().x(), chunk.getPos().z());
    }
}
