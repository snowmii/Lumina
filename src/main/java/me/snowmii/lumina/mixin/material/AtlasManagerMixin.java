package me.snowmii.lumina.mixin.material;

import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.debug.MemoryLog;
import me.snowmii.lumina.engine.gi.HardwarePathTracer;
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
        MemoryLog.mark("atlas.reload.begin");
    }

    @Inject(method = "updateSpriteMaps", at = @At("HEAD"))
    private void lumina$drainRenderPearlBeforeAtlasReload(AtlasManager.PendingStitchResults pending, CallbackInfo ci) {
        MemoryLog.mark("atlas.apply.begin");
        PbrMaterialAtlases.close();
        Lumina.luminaRenderer.waitForRenderPearl();
        Lumina.luminaRenderer.invalidateFeatureMeshes();
        HardwarePathTracer.clearTexturesAfterAtlasDrain();
        MemoryLog.mark("atlas.old_materials.wait_returned");
    }

    @Inject(method = "updateSpriteMaps", at = @At("TAIL"))
    private void lumina$uploadPbrAtlases(AtlasManager.PendingStitchResults pending, CallbackInfo ci) {
        ResourceManager resources = lumina$resourceManager;
        if (resources == null) return;
        MemoryLog.mark("atlas.vanilla.applied");
        Lumina.luminaRenderer.waitForRenderPearl();
        MemoryLog.mark("atlas.vanilla.wait_returned");
        SpriteLoader.Preparations blocks = pending.get(AtlasIds.BLOCKS).join();
        PbrMaterialAtlases.reload(resources, blocks);
        MemoryLog.mark("atlas.apply.end");
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void lumina$closePbrAtlases(CallbackInfo ci) {
        PbrMaterialAtlases.close();
        Lumina.luminaRenderer.waitForRenderPearl();
        HardwarePathTracer.clearTexturesAfterAtlasDrain();
        lumina$resourceManager = null;
    }
}
