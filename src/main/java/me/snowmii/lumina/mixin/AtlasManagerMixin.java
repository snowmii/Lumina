package me.snowmii.lumina.mixin;

import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.engine.material.PbrMaterialAtlases;
import net.minecraft.client.renderer.texture.SpriteLoader;
import net.minecraft.client.resources.model.sprite.AtlasManager;
import net.minecraft.data.AtlasIds;
import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.ResourceManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(AtlasManager.class)
public abstract class AtlasManagerMixin {
    @Unique
    private ResourceManager lumina$resourceManager;

    @Inject(method = "reload", at = @At("HEAD"))
    private void lumina$captureResourceManager(
            PreparableReloadListener.SharedState state,
            java.util.concurrent.Executor taskExecutor,
            PreparableReloadListener.PreparationBarrier preparationBarrier,
            java.util.concurrent.Executor reloadExecutor,
            org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<java.util.concurrent.CompletableFuture<Void>> cir
    ) {
        lumina$resourceManager = state.resourceManager();
        Lumina.luminaRenderer.invalidateGeometryEpoch();
    }

    @Inject(method = "updateSpriteMaps", at = @At("HEAD"))
    private void lumina$drainRenderPearlBeforeAtlasReload(AtlasManager.PendingStitchResults pending, CallbackInfo ci) {
        PbrMaterialAtlases.close();
        Lumina.luminaRenderer.waitForRenderPearl();
    }

    @Inject(method = "updateSpriteMaps", at = @At("TAIL"))
    private void lumina$uploadPbrAtlases(AtlasManager.PendingStitchResults pending, CallbackInfo ci) {
        ResourceManager resources = lumina$resourceManager;
        if (resources == null) return;
        SpriteLoader.Preparations blocks = pending.get(AtlasIds.BLOCKS).join();
        PbrMaterialAtlases.reload(resources, blocks);
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void lumina$closePbrAtlases(CallbackInfo ci) {
        PbrMaterialAtlases.close();
        Lumina.luminaRenderer.waitForRenderPearl();
        lumina$resourceManager = null;
    }
}
