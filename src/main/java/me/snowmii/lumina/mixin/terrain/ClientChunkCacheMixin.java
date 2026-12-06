package me.snowmii.lumina.mixin.terrain;

import me.snowmii.lumina.Lumina;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientChunkCache.class)
public abstract class ClientChunkCacheMixin {
    @Shadow
    @Final
    private ClientLevel level;

    @Inject(method = "updateViewRadius", at = @At("TAIL"))
    private void lumina$dropOutOfRangeColumns(int viewRange, CallbackInfo ci) {
        Lumina.luminaRenderer.dropUnloadedColumns(level);
    }
}
