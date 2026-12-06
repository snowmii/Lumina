package me.snowmii.lumina.mixin.level;

import me.snowmii.lumina.frame.FaceCamera;
import net.minecraft.client.Camera;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Camera.class)
public abstract class CameraFaceMixin {
    @Shadow
    private boolean detached;
    @Shadow
    private Entity entity;
    @Shadow
    private Vec3 position;
    @Shadow
    @Final
    private Vector3f forwards;
    @Shadow
    @Final
    private Vector3f up;

    @Shadow
    protected abstract void setPosition(Vec3 position);

    @Inject(method = "alignWithEntity", at = @At("TAIL"))
    private void lumina$lookFromFace(float partialTicks, CallbackInfo ci) {
        if (!detached && FaceCamera.applies(entity)) {
            setPosition(FaceCamera.eye(entity, position, forwards, up));
        }
    }
}
