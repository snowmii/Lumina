package me.snowmii.lumina.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import me.snowmii.lumina.LuminaConfig;
import me.snowmii.lumina.engine.geometry.DynamicGeometryCapture;
import me.snowmii.lumina.engine.render.ParticleFrustumScratch;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.world.entity.Entity;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LevelExtractor.class)
public abstract class LevelExtractorParticleFrustumMixin {
    @Unique
    private static final double LUMINA$SHADOW_ENTITY_RADIUS_SQ = 48.0 * 48.0;
    @Unique
    private static final double LUMINA$HIDDEN_BLOCK_ENTITY_RADIUS_SQ = 24.0 * 24.0;
    @Unique
    private static final int LUMINA$HIDDEN_BLOCK_ENTITY_CHUNKS = 2;
    /** Each extra block entity is rasterized and captured every frame; bound the per-frame cost. */
    @Unique
    private static final int LUMINA$MAX_HIDDEN_BLOCK_ENTITIES = 32;

    @Shadow @Final private LevelRenderer levelRenderer;
    @Shadow private @Nullable ClientLevel level;
    @Shadow @Final private LevelRenderState levelRenderState;

    @Unique
    private final LongOpenHashSet lumina$extractedBlockEntities = new LongOpenHashSet();

    /**
     * Block entities are extracted only from visible (frustum- and occlusion-culled) sections, so an
     * off-screen chest or sign left the TLAS and its shadow/bounce light changed as the camera moved.
     * Keep up to 32 within 24 blocks; ray tracing sees them regardless of view.
     */
    @Inject(
        method = "extract",
        at = @At(value = "INVOKE", shift = At.Shift.AFTER,
            target = "Lnet/minecraft/client/renderer/extract/LevelExtractor;extractVisibleBlockEntities(Lnet/minecraft/client/Camera;FLnet/minecraft/client/renderer/state/level/LevelRenderState;)V")
    )
    private void lumina$extractHiddenNearbyBlockEntities(
        DeltaTracker deltaTracker, Camera camera, float worldPartialTicks, CallbackInfo ci
    ) {
        if (!LuminaConfig.INSTANCE.getEnabled() || !LuminaConfig.INSTANCE.getDynamicGeometryTracing() || level == null) return;
        var states = levelRenderState.blockEntityRenderStates;
        lumina$extractedBlockEntities.clear();
        for (BlockEntityRenderState state : states) lumina$extractedBlockEntities.add(state.blockPos.asLong());
        Vec3 cam = camera.position();
        int chunkX = SectionPos.blockToSectionCoord(cam.x), chunkZ = SectionPos.blockToSectionCoord(cam.z);
        int added = 0;
        for (int cx = chunkX - LUMINA$HIDDEN_BLOCK_ENTITY_CHUNKS; cx <= chunkX + LUMINA$HIDDEN_BLOCK_ENTITY_CHUNKS; cx++) {
            for (int cz = chunkZ - LUMINA$HIDDEN_BLOCK_ENTITY_CHUNKS; cz <= chunkZ + LUMINA$HIDDEN_BLOCK_ENTITY_CHUNKS; cz++) {
                LevelChunk chunk = level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
                if (chunk == null) continue;
                for (BlockEntity blockEntity : chunk.getBlockEntities().values()) {
                    if (blockEntity.isRemoved()) continue;
                    BlockPos pos = blockEntity.getBlockPos();
                    double dx = pos.getX() + 0.5 - cam.x, dy = pos.getY() + 0.5 - cam.y, dz = pos.getZ() + 0.5 - cam.z;
                    if (dx * dx + dy * dy + dz * dz > LUMINA$HIDDEN_BLOCK_ENTITY_RADIUS_SQ) continue;
                    if (!lumina$extractedBlockEntities.add(pos.asLong())) continue;
                    BlockEntityRenderState state = levelRenderer.blockEntityRenderDispatcher()
                        .tryExtractRenderState(blockEntity, worldPartialTicks, null, false);
                    if (state == null) continue;
                    states.add(state);
                    if (++added >= LUMINA$MAX_HIDDEN_BLOCK_ENTITIES) return;
                }
            }
        }
    }

    /**
     * Vanilla skips the first-person camera entity. Extract it for the ray scene only, so the player's body
     * casts shadows and shows in reflections; its submits never reach the raster target.
     */
    @Inject(
        method = "extract",
        at = @At(value = "INVOKE", shift = At.Shift.AFTER,
            target = "Lnet/minecraft/client/renderer/extract/LevelExtractor;extractVisibleEntities(Lnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/culling/Frustum;Lnet/minecraft/client/DeltaTracker;Lnet/minecraft/client/renderer/state/level/LevelRenderState;)V")
    )
    private void lumina$extractFirstPersonBody(
        DeltaTracker deltaTracker, Camera camera, float worldPartialTicks, CallbackInfo ci
    ) {
        DynamicGeometryCapture.setCaptureOnlyState(null);
        if (!LuminaConfig.INSTANCE.getEnabled() || !LuminaConfig.INSTANCE.getDynamicGeometryTracing()) return;
        if (camera.isDetached() || !(camera.entity() instanceof LivingEntity entity) || entity.isSleeping()) return;
        if (entity.isSpectator() || entity.isInvisible()) return;
        // As vanilla's extractVisibleEntities: worldPartialTicks pins to 1 while the game is frozen, which the player is not.
        boolean frozen = level != null && level.tickRateManager().isEntityFrozen(entity);
        float partialTicks = deltaTracker.getGameTimeDeltaPartialTick(!frozen);
        EntityRenderState state = levelRenderer.entityRenderDispatcher().extractEntity(entity, partialTicks);
        state.nameTag = null;
        state.shadowRadius = 0.0F;
        state.shadowPieces.clear();
        DynamicGeometryCapture.setCaptureOnlyState(state);
        levelRenderState.entityRenderStates.add(state);
    }

    @Unique
    private ParticleFrustumScratch lumina$particleFrustumScratch;

    @WrapOperation(
        method = "extract",
        at = @At(value = "NEW", target = "net/minecraft/client/renderer/culling/Frustum")
    )
    private Frustum lumina$reuseParticleFrustum(Frustum frustum, Operation<Frustum> original) {
        if (lumina$particleFrustumScratch == null) {
            lumina$particleFrustumScratch = new ParticleFrustumScratch();
        }

        if (lumina$particleFrustumScratch.current() == null) {
            return lumina$particleFrustumScratch.initialize(original.call(frustum));
        }
        return lumina$particleFrustumScratch.updateFrom(frustum);
    }

    @Inject(
        method = "isEntityVisible",
        at = @At("RETURN"),
        cancellable = true
    )
    private void lumina$preserveShadowCastingEntities(
        Entity entity,
        Frustum frustum,
        double camX,
        double camY,
        double camZ,
        float partialTicks,
        long frameId,
        CallbackInfoReturnable<Boolean> cir
    ) {
        if (cir.getReturnValue()) return;
        if (!LuminaConfig.INSTANCE.getEnabled() || !LuminaConfig.INSTANCE.getDynamicGeometryTracing()) return;
        if (entity == null || entity.isRemoved() || entity.isSpectator() || entity.isInvisible()) return;
        if (!entity.shouldRender(camX, camY, camZ)) return;
        double dx = entity.getX() - camX;
        double dy = entity.getY() - camY;
        double dz = entity.getZ() - camZ;
        if (dx * dx + dy * dy + dz * dz <= LUMINA$SHADOW_ENTITY_RADIUS_SQ) {
            cir.setReturnValue(true);
        }
    }
}
