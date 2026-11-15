package me.snowmii.lumina.mixin.level;

import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.debug.LuminaAccelDebugRenderer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.debug.DebugRenderer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

@Mixin(DebugRenderer.class)
public abstract class DebugRendererMixin {
	@Shadow
	@Final
	private List<DebugRenderer.SimpleDebugRenderer> renderers;

	@Inject(method = "refreshRendererList", at = @At("TAIL"))
	private void lumina$addAccelDebugRenderer(final CallbackInfo ci) {
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft.debugEntries.isCurrentlyEnabled(Lumina.BLAS_TLAS_DEBUG)) {
			this.renderers.add(new LuminaAccelDebugRenderer());
		}
	}
}
