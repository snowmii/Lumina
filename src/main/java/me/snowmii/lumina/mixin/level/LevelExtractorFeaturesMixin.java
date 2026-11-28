package me.snowmii.lumina.mixin.level;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.engine.geometry.FeatureCapture;
import net.minecraft.client.Camera;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;

@Mixin(LevelExtractor.class)
public abstract class LevelExtractorFeaturesMixin {
    @Shadow private ClientLevel level;

    @WrapWithCondition(method = "extract", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/extract/LevelExtractor;extractVisibleBlockEntities(Lnet/minecraft/client/Camera;FLnet/minecraft/client/renderer/state/level/LevelRenderState;)V"))
    private boolean lumina$extractRasterBlockEntities(LevelExtractor extractor, Camera camera, float partialTicks,
            LevelRenderState state) {
        return !Lumina.skipsWorldRaster();
    }

    @WrapWithCondition(method = "extract", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/extract/LevelExtractor;extractBlockDestroyAnimation(Lnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/state/level/LevelRenderState;)V"))
    private boolean lumina$extractRasterBlockCracks(LevelExtractor extractor, Camera camera, LevelRenderState state) {
        return !Lumina.skipsWorldRaster();
    }

    @WrapOperation(method = "isEntityVisible", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/entity/EntityRenderDispatcher;shouldRender(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/client/renderer/culling/Frustum;DDDF)Z"))
    private boolean lumina$entityShouldRender(
            EntityRenderDispatcher instance, Entity entity, Frustum frustum, double camX, double camY, double camZ,
            float partialTicks, Operation<Boolean> original
    ) {
        Frustum effective = Lumina.skipsWorldRaster() ? FeatureCapture.ALL_VISIBLE : frustum;
        return original.call(instance, entity, effective, camX, camY, camZ, partialTicks);
    }

    @WrapOperation(method = "isEntityVisible", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/LevelRenderer;isSectionCompiledAndVisible(Lnet/minecraft/core/BlockPos;J)Z"))
    private boolean lumina$entityColumnLoaded(
            LevelRenderer renderer, BlockPos position, long fadeMillis, Operation<Boolean> original
    ) {
        if (!Lumina.skipsWorldRaster()) return original.call(renderer, position, fadeMillis);
        return level.getChunkSource().hasChunk(
                SectionPos.blockToSectionCoord(position.getX()),
                SectionPos.blockToSectionCoord(position.getZ()));
    }

    @ModifyExpressionValue(method = "extractVisibleEntities", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/Camera;isDetached()Z"))
    private boolean lumina$includeViewer(boolean detached) {
        return detached || Lumina.skipsWorldRaster();
    }

    @ModifyExpressionValue(method = "extractVisibleEntities", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/extract/LevelExtractor;isEntityVisible(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/client/renderer/culling/Frustum;DDDFJ)Z"))
    private boolean lumina$viewerIsVisible(boolean visible, @Local(argsOnly = true) Camera camera, @Local Entity entity) {
        return visible || (Lumina.skipsWorldRaster() && !camera.isDetached() && entity == camera.entity());
    }

    @ModifyExpressionValue(method = "extractVisibleEntities", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/multiplayer/ClientLevel;entitiesForRendering()Ljava/lang/Iterable;"))
    private Iterable<Entity> lumina$beginEntityExtraction(Iterable<Entity> entities) {
        FeatureCapture.beginEntityExtraction();
        return entities;
    }

    @WrapOperation(method = "extractVisibleEntities", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/extract/LevelExtractor;extractEntity(Lnet/minecraft/world/entity/Entity;F)Lnet/minecraft/client/renderer/entity/state/EntityRenderState;"))
    private EntityRenderState lumina$extractOrSkipSettled(
            LevelExtractor instance, Entity entity, float partialTicks, Operation<EntityRenderState> original,
            @Local(argsOnly = true) Camera camera
    ) {
        boolean traced = Lumina.skipsWorldRaster();
        if (traced && Lumina.luminaRenderer.tryKeepSettledEntity(entity, camera, partialTicks)) {
            return FeatureCapture.extractedState(entity);
        }
        EntityRenderState state = original.call(instance, entity, partialTicks);
        if (traced) FeatureCapture.rememberEntity(state, entity, true);
        return state;
    }

    @WrapWithCondition(method = "extractVisibleEntities", at = @At(value = "INVOKE",
            target = "Ljava/util/List;add(Ljava/lang/Object;)Z"))
    private boolean lumina$addExtractedEntity(List<EntityRenderState> list, Object state) {
        return state != null;
    }
}
