package me.snowmii.lumina.mixin;

import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(SectionRenderDispatcher.class)
public abstract class VanillaSectionBuffersMixin {
    @Inject(method = "getRenderSectionSlice", at = @At("HEAD"), cancellable = true)
    private void lumina$skipEmptyLayerLookup(
        SectionMesh mesh,
        ChunkSectionLayer layer,
        CallbackInfoReturnable<SectionRenderDispatcher.RenderSectionBufferSlice> cir
    ) {
        if (mesh.getSectionDraw(layer) == null) cir.setReturnValue(null);
    }
}
