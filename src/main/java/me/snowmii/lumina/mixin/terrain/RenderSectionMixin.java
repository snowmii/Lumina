package me.snowmii.lumina.mixin.terrain;

import me.snowmii.lumina.Lumina;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(SectionRenderDispatcher.RenderSection.class)
public abstract class RenderSectionMixin {
    @Inject(method = "reset", at = @At("HEAD"))
    private void lumina$markConnectivityUnknown(CallbackInfo ci) {
        long sectionKey = ((SectionRenderDispatcher.RenderSection) (Object) this).getSectionNode();
        Lumina.luminaRenderer.markSectionUncompiled(sectionKey);
    }
}
