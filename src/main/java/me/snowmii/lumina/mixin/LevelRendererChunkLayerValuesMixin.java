package me.snowmii.lumina.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(LevelRenderer.class)
public abstract class LevelRendererChunkLayerValuesMixin {
    @Unique
    private static ChunkSectionLayer[] lumina$chunkLayerValues;

    @WrapOperation(
        method = "extractSectionDrawGroups",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/chunk/ChunkSectionLayer;values()[Lnet/minecraft/client/renderer/chunk/ChunkSectionLayer;"
        )
    )
    private ChunkSectionLayer[] lumina$reuseChunkLayerValues(Operation<ChunkSectionLayer[]> original) {
        if (lumina$chunkLayerValues == null) {
            lumina$chunkLayerValues = original.call();
        }
        return lumina$chunkLayerValues;
    }
}
