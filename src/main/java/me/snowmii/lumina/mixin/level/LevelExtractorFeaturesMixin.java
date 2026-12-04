package me.snowmii.lumina.mixin.level;

import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.setting.LuminaConfig;
import me.snowmii.lumina.setting.SelfMode;
import me.snowmii.lumina.engine.geometry.EntityCaptureRole;
import me.snowmii.lumina.engine.geometry.FeatureCapture;
import me.snowmii.lumina.engine.geometry.SelfEmissionProbe;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.debug.DebugScreenEntries;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.debug.DebugRenderer;
import net.minecraft.client.renderer.debug.GameTestBlockHighlightRenderer;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelExtractor.class)
public abstract class LevelExtractorFeaturesMixin {
    @Shadow @Final private Minecraft minecraft;
    @Shadow @Final private LevelRenderer levelRenderer;
    @Shadow @Final private LevelRenderState levelRenderState;
    @Shadow @Final public DebugRenderer debugRenderer;
    @Shadow @Final public GameTestBlockHighlightRenderer gameTestBlockHighlightRenderer;
    @Shadow private ClientLevel level;
    @Shadow private int lastViewDistance;
    @Shadow private boolean shouldResetLevelRenderData;
    @Shadow private boolean shouldResetChunkLayerSampler;
    @Shadow private boolean shouldResetSkyRenderer;

    @Shadow public abstract void allChanged();

    @Shadow private void extractPlayerState(
        Camera camera, DeltaTracker deltaTracker, float partialTicks, PlayerRenderState state
    ) {
        throw new AssertionError();
    }

    @Shadow private void extractGizmos() {
        throw new AssertionError();
    }

    @Shadow private void drainTransientBlockQueue() {
        throw new AssertionError();
    }

    @Inject(method = "extract", at = @At("HEAD"), cancellable = true)
    private void lumina$extractRayTracedLevel(
        DeltaTracker deltaTracker, Camera camera, float worldPartialTicks, CallbackInfo ci
    ) {
        if (!Lumina.skipsWorldRaster()) return;
        levelRenderState.worldPartialTicks = worldPartialTicks;
        if (minecraft.options.getEffectiveRenderDistance() != lastViewDistance) allChanged();
        if (shouldResetLevelRenderData) {
            levelRenderer.resetLevelRenderData();
            shouldResetLevelRenderData = false;
        }
        levelRenderState.reset();
        shouldResetChunkLayerSampler = false;
        shouldResetSkyRenderer = false;
        if (level != null) levelRenderState.gameTime = level.getGameTime();
        extractPlayerState(camera, deltaTracker, worldPartialTicks, levelRenderState.playerRenderState);
        var pos = camera.position();
        var frustum = camera.getCullFrustum();
        levelRenderer.blockEntityRenderDispatcher().prepare(pos);
        levelRenderer.entityRenderDispatcher().prepare(camera, minecraft.crosshairPickEntity);
        drainTransientBlockQueue();
        lumina$extractTracedEntities(camera, frustum, deltaTracker);
        SelfEmissionProbe.probingZeroAmbient = true;
        try {
            minecraft.particleEngine.extract(
                levelRenderState.particlesRenderState, new Frustum(frustum).offset(-3.0f), camera, worldPartialTicks
            );
        } finally {
            SelfEmissionProbe.probingZeroAmbient = false;
        }
        debugRenderer.emitGizmos(frustum, pos.x, pos.y, pos.z, deltaTracker.getGameTimeDeltaPartialTick(false));
        gameTestBlockHighlightRenderer.emitGizmos();
        levelRenderState.render3dCrosshair =
            minecraft.debugEntries.isCurrentlyEnabled(DebugScreenEntries.THREE_DIMENSIONAL_CROSSHAIR);
        var connection = minecraft.getConnection();
        if (connection != null) {
            levelRenderState.playerCompiledSectionCallback = connection.getPlayerCompiledSectionCallback();
        }
        levelRenderState.shouldShowEntityOutlines = false;
        extractGizmos();
        ci.cancel();
    }

    @Unique
    private void lumina$extractTracedEntities(Camera camera, Frustum frustum, DeltaTracker deltaTracker) {
        var dispatcher = levelRenderer.entityRenderDispatcher();
        var tickRates = level.tickRateManager();
        var cameraPos = camera.position();
        Entity viewer = camera.isDetached() ? null : camera.entity();
        boolean drawsViewer = viewer != null &&
            (LuminaConfig.INSTANCE.getSelfMode() != SelfMode.HIDDEN || viewer != minecraft.player);
        lumina$applyEntityViewScale();
        FeatureCapture.beginEntityExtraction(viewer);
        for (Entity entity : level.entitiesForRendering()) {
            if (entity instanceof LocalPlayer && entity != camera.entity()) continue;
            EntityCaptureRole role = FeatureCapture.entityCaptureRole(entity);
            if (role == EntityCaptureRole.SKIP) continue;
            float partialTicks = deltaTracker.getGameTimeDeltaPartialTick(!tickRates.isEntityFrozen(entity));
            boolean shown = entity == viewer
                ? drawsViewer || (entity instanceof LivingEntity living && living.isSleeping())
                : lumina$inTracedView(entity, role, frustum, cameraPos, partialTicks);
            if (!shown) continue;
            if (entity.tickCount == 0) {
                entity.xOld = entity.getX();
                entity.yOld = entity.getY();
                entity.zOld = entity.getZ();
            }
            EntityRenderState state = (entity == viewer && entity == minecraft.player && entity.tickCount != 0)
                ? levelRenderState.playerRenderState.avatarRenderState : null;
            if (state == null) state = dispatcher.extractEntity(entity, partialTicks);
            float selfEmission = SelfEmissionProbe.entitySelfEmission(dispatcher, entity, partialTicks);
            FeatureCapture.rememberEntity(state, entity, role, selfEmission);
            levelRenderState.entityRenderStates.add(state);
        }
        levelRenderState.lastEntityRenderStateCount = levelRenderState.entityRenderStates.size();
    }

    @Unique
    private boolean lumina$inTracedView(
        Entity entity, EntityCaptureRole role, Frustum frustum, Vec3 cameraPos, float partialTicks
    ) {
        Frustum cull = role == EntityCaptureRole.RAYTRACE ? FeatureCapture.ALL_VISIBLE : frustum;
        boolean inView = levelRenderer.entityRenderDispatcher()
            .shouldRender(entity, cull, cameraPos.x, cameraPos.y, cameraPos.z, partialTicks)
            || (minecraft.player != null && entity.hasIndirectPassenger(minecraft.player));
        return inView && (level.isOutsideBuildHeight(entity.blockPosition().getY())
            || Lumina.luminaRenderer.isFeatureReachable(entity.getBoundingBox()));
    }

    // Same scale as LevelExtractor.extractVisibleEntities (Minecraft 26.3): render distance / 8 chunks,
    // clamped to [1, 2.5], times the Entity Distance option.
    @Unique
    private void lumina$applyEntityViewScale() {
        var options = minecraft.options;
        Entity.setViewScale(
            Mth.clamp(options.getEffectiveRenderDistance() / 8.0, 1.0, 2.5) * options.entityDistanceScaling().get()
        );
    }
}
