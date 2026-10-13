package me.snowmii.lumina.mixin;

import java.util.List;
import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.LuminaAccelDebugRenderer;
import me.snowmii.lumina.LuminaBlasTriangleDebugRenderer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.debug.DebugRenderer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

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
			if (minecraft.debugEntries.isCurrentlyEnabled(Lumina.BLAS_TRIANGLES_DEBUG)) {
				this.renderers.add(new LuminaBlasTriangleDebugRenderer());
			}
	}
}
