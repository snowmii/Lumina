package me.snowmii.lumina.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import me.snowmii.lumina.LuminaConfig;
import me.snowmii.lumina.engine.render.ParticleFrustumScratch;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LevelExtractor.class)
public abstract class LevelExtractorParticleFrustumMixin {
    @Unique
    private static final double LUMINA$SHADOW_ENTITY_RADIUS_SQ = 48.0 * 48.0;

    @Unique
    private ParticleFrustumScratch lumina$particleFrustumScratch;

    @WrapOperation(
        method = "extract",
        at = @At(value = "NEW", target = "net/minecraft/client/renderer/culling/Frustum")
    )
    private Frustum lumina$reuseParticleFrustum(Frustum frustum, Operation<Frustum> original) {
        if (lumina$particleFrustumScratch == null) {
            lumina$particleFrustumScratch = new ParticleFrustumScratch();
        }

        if (lumina$particleFrustumScratch.current() == null) {
            return lumina$particleFrustumScratch.initialize(original.call(frustum));
        }
        return lumina$particleFrustumScratch.updateFrom(frustum);
    }

    @Inject(
        method = "isEntityVisible",
        at = @At("RETURN"),
        cancellable = true
    )
    private void lumina$preserveShadowCastingEntities(
        Entity entity,
        Frustum frustum,
        double camX,
        double camY,
        double camZ,
        float partialTicks,
        long frameId,
        CallbackInfoReturnable<Boolean> cir
    ) {
        if (cir.getReturnValue()) return;
        if (!LuminaConfig.INSTANCE.getEnabled() || !LuminaConfig.INSTANCE.getDynamicGeometryTracing()) return;
        if (entity == null || entity.isRemoved() || entity.isSpectator() || entity.isInvisible()) return;
        if (!entity.shouldRender(camX, camY, camZ)) return;
        double dx = entity.getX() - camX;
        double dy = entity.getY() - camY;
        double dz = entity.getZ() - camZ;
        if (dx * dx + dy * dy + dz * dz <= LUMINA$SHADOW_ENTITY_RADIUS_SQ) {
            cir.setReturnValue(true);
        }
    }
}
