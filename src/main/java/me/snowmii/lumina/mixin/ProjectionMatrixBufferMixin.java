package me.snowmii.lumina.mixin;

import me.snowmii.lumina.Lumina;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ProjectionMatrixBuffer.class)
public abstract class ProjectionMatrixBufferMixin {
	@Inject(method = "getBuffer(Lorg/joml/Matrix4f;)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;", at = @At("HEAD"))
	private void lumina$captureLevelProjection(Matrix4f projectionMatrix, CallbackInfoReturnable<?> cir) {
		Lumina.luminaRenderer.captureProjection(projectionMatrix);
	}
}
