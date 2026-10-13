package me.snowmii.lumina.mixin;

import me.snowmii.lumina.engine.accel.LoadedChunkRevision;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Changes to both storage contents and view bounds invalidate loaded-column snapshots. */
@Mixin(ClientChunkCache.class)
public abstract class ClientChunkCacheMixin implements LoadedChunkRevision {
    @Unique
    private final AtomicLong lumina$loadedChunksRevision = new AtomicLong();

    @Override
    public long lumina$getLoadedChunksRevision() {
        return lumina$loadedChunksRevision.get();
    }

    @Inject(method = {"drop", "updateViewCenter", "updateViewRadius"}, at = @At("TAIL"))
    private void lumina$invalidateLoadedColumns(CallbackInfo ci) {
        lumina$loadedChunksRevision.incrementAndGet();
    }

    @Inject(method = "replaceWithPacketData", at = @At("RETURN"))
    private void lumina$invalidateLoadedColumnsAfterLoad(CallbackInfoReturnable<LevelChunk> cir) {
        lumina$loadedChunksRevision.incrementAndGet();
    }
}
