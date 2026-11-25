package me.snowmii.lumina.mixin.terrain;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.snowmii.lumina.engine.accel.HardwareRaySceneKt;
import me.snowmii.lumina.engine.accel.LoadedChunkRevision;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.atomic.AtomicLong;

@Mixin(ClientChunkCache.class)
public abstract class ClientChunkCacheMixin implements LoadedChunkRevision {
    @Unique
    private static final int LUMINA$MAX_CHANGED_COLUMNS = 4096;
    @Unique
    private static final long[] LUMINA$NO_COLUMNS = new long[0];

    @Unique
    private final AtomicLong lumina$loadedChunksRevision = new AtomicLong();
    @Unique
    private final LongOpenHashSet lumina$changedColumns = new LongOpenHashSet();

    @Override
    public long lumina$getLoadedChunksRevision() {
        return lumina$loadedChunksRevision.get();
    }

    @Override
    public long[] lumina$takeChangedColumns() {
        synchronized (lumina$changedColumns) {
            if (lumina$changedColumns.isEmpty()) return LUMINA$NO_COLUMNS;
            long[] columns = lumina$changedColumns.toLongArray();
            lumina$changedColumns.clear();
            return columns;
        }
    }

    @Unique
    private void lumina$markColumnChanged(int x, int z) {
        synchronized (lumina$changedColumns) {
            if (lumina$changedColumns.size() >= LUMINA$MAX_CHANGED_COLUMNS) {
                lumina$changedColumns.clear();
                lumina$loadedChunksRevision.incrementAndGet();
            } else {
                lumina$changedColumns.add(HardwareRaySceneKt.columnKey(x, z));
            }
        }
    }

    @Inject(method = {"updateViewCenter", "updateViewRadius"}, at = @At("TAIL"))
    private void lumina$invalidateLoadedColumns(CallbackInfo ci) {
        lumina$loadedChunksRevision.incrementAndGet();
    }

    @Inject(method = "drop", at = @At("TAIL"))
    private void lumina$markDroppedColumn(ChunkPos pos, CallbackInfo ci) {
        lumina$markColumnChanged(pos.x(), pos.z());
    }

    @Inject(method = "replaceWithPacketData", at = @At("RETURN"))
    private void lumina$markLoadedColumn(CallbackInfoReturnable<LevelChunk> cir) {
        LevelChunk chunk = cir.getReturnValue();
        if (chunk != null) lumina$markColumnChanged(chunk.getPos().x(), chunk.getPos().z());
    }
}
