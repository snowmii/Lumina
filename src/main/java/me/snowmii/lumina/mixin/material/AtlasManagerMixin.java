package me.snowmii.lumina.mixin.material;

import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.debug.MemoryLog;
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
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

@Mixin(AtlasManager.class)
public abstract class AtlasManagerMixin {
    @Unique private ResourceManager lumina$resourceManager;

    @Inject(method = "reload", at = @At("HEAD"))
    private void lumina$captureResourceManager(PreparableReloadListener.SharedState currentReload, Executor taskExecutor, PreparableReloadListener.PreparationBarrier barrier, Executor reloadExecutor, CallbackInfoReturnable<CompletableFuture<Void>> cir) {
        lumina$resourceManager = currentReload.resourceManager();
        MemoryLog.mark("atlas.reload.begin");
    }

    @Inject(method = "updateSpriteMaps", at = @At("HEAD"))
    private void lumina$beginAtlasReload(AtlasManager.PendingStitchResults pending, CallbackInfo ci) {
        Lumina.session.beginResourceReload();
    }

    @Inject(method = "updateSpriteMaps", at = @At("TAIL"))
    private void lumina$uploadPbrAtlases(AtlasManager.PendingStitchResults pending, CallbackInfo ci) {
        ResourceManager resources = lumina$resourceManager;
        if (resources == null) return;
        SpriteLoader.Preparations blocks = pending.get(AtlasIds.BLOCKS).join();
        Lumina.session.onResourceReload(resources, blocks, () -> kotlin.Unit.INSTANCE);
        MemoryLog.mark("atlas.apply.end");
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void lumina$closePbrAtlases(CallbackInfo ci) {
        Lumina.session.closeResourceAtlases();
        lumina$resourceManager = null;
    }
}
