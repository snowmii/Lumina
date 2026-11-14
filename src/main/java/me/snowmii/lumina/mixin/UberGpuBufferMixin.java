package me.snowmii.lumina.mixin;

import com.mojang.blaze3d.vertex.UberGpuBuffer;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import java.util.Map;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(UberGpuBuffer.class)
public abstract class UberGpuBufferMixin {
    @Shadow @Final @Mutable
    private Map<Object, Object> allocationMap;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void lumina$useFlatAllocationMap(CallbackInfo ci) {
        allocationMap = new Object2ObjectOpenHashMap<>(256);
    }
}
