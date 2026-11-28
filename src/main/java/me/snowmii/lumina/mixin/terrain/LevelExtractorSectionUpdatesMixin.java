package me.snowmii.lumina.mixin.terrain;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectListIterator;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import me.snowmii.lumina.Lumina;
import net.minecraft.client.SectionUpdateTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.core.SectionPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(LevelExtractor.class)
public abstract class LevelExtractorSectionUpdatesMixin {
    @Shadow private SectionUpdateTracker sectionUpdateTracker;
    @Shadow private ClientLevel level;
    @Shadow private int lastViewDistance;
    @Unique private boolean lumina$rasterTrackingPaused;

    @WrapOperation(method = "extract", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/SectionUpdateTracker;repositionCamera(Lnet/minecraft/core/SectionPos;)V"))
    private void lumina$repositionRasterTracker(SectionUpdateTracker tracker, SectionPos section, Operation<Void> original) {
        if (Lumina.skipsWorldRaster()) {
            lumina$rasterTrackingPaused = true;
            return;
        }
        if (lumina$rasterTrackingPaused && level != null) {
            sectionUpdateTracker = new SectionUpdateTracker(level, lastViewDistance);
            tracker = sectionUpdateTracker;
            lumina$rasterTrackingPaused = false;
        }
        original.call(tracker, section);
    }

    @WrapOperation(method = "extract", at = @At(value = "INVOKE",
        target = "Lit/unimi/dsi/fastutil/objects/ObjectArrayList;iterator()Lit/unimi/dsi/fastutil/objects/ObjectListIterator;"))
    private ObjectListIterator<SectionRenderDispatcher.RenderSection> lumina$iterateRasterSections(
        ObjectArrayList<SectionRenderDispatcher.RenderSection> sections,
        Operation<ObjectListIterator<SectionRenderDispatcher.RenderSection>> original
    ) {
        return Lumina.skipsWorldRaster()
            ? ObjectLists.<SectionRenderDispatcher.RenderSection>emptyList().listIterator()
            : original.call(sections);
    }
}
