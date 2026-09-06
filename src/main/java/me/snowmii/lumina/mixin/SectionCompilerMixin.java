package me.snowmii.lumina.mixin;

import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.engine.geometry.GeometryCapture;
import net.minecraft.client.renderer.SectionBufferBuilderPack;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import com.mojang.blaze3d.vertex.BufferBuilder;
import java.util.Map;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.core.SectionPos;
import com.mojang.blaze3d.vertex.VertexSorting;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(SectionCompiler.class)
public abstract class SectionCompilerMixin {
    @Inject(method = "getOrBeginLayer", at = @At("RETURN"))
    private void lumina$associateGeometryLayer(
        Map<ChunkSectionLayer, BufferBuilder> startedLayers,
        SectionBufferBuilderPack builders,
        ChunkSectionLayer layer,
        CallbackInfoReturnable<BufferBuilder> cir
    ) {
        GeometryCapture.associate(cir.getReturnValue(), layer);
    }

    @Inject(method = "compile", at = @At("HEAD"))
    private void lumina$beginGeometryCapture(
        SectionPos sectionPos,
        RenderSectionRegion region,
        VertexSorting vertexSorting,
        SectionBufferBuilderPack builders,
        CallbackInfoReturnable<SectionCompiler.Results> cir
    ) {
        long sourceRevision = GeometryCapture.begin();
        Lumina.luminaRenderer.markSectionCaptureStarted(sectionPos, sourceRevision);
    }

    @Inject(method = "compile", at = @At("RETURN"))
    private void lumina$captureHardwareRayScene(
        SectionPos sectionPos,
        RenderSectionRegion region,
        VertexSorting vertexSorting,
        SectionBufferBuilderPack builders,
        CallbackInfoReturnable<SectionCompiler.Results> cir
    ) {
        Lumina.luminaRenderer.captureSection(sectionPos, region, cir.getReturnValue(), GeometryCapture.finish());
    }
}
