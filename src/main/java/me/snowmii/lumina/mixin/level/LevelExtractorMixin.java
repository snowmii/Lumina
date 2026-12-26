package me.snowmii.lumina.mixin.level;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.setting.FloatingTextMode;
import me.snowmii.lumina.setting.LuminaConfig;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import net.minecraft.client.renderer.WorldBorderRenderer;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.client.renderer.state.level.WeatherRenderState;
import net.minecraft.client.renderer.state.level.WorldBorderRenderState;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelExtractor.class)
public abstract class LevelExtractorMixin {
    @Shadow @Final private Minecraft minecraft;
    @Unique private static final ObjectArrayList<SectionRenderDispatcher.RenderSection> LUMINA$EMPTY_SECTIONS = new ObjectArrayList<>(0);

    @WrapOperation(
        method = "extract",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/LevelRenderer;visibleSections()Lit/unimi/dsi/fastutil/objects/ObjectArrayList;"
        )
    )
    private ObjectArrayList<SectionRenderDispatcher.RenderSection> lumina$skipSectionCompileExtractWhenTracing(
        LevelRenderer instance, Operation<ObjectArrayList<SectionRenderDispatcher.RenderSection>> original
    ) {
        return Lumina.session.skipsWorldRaster() ? LUMINA$EMPTY_SECTIONS : original.call(instance);
    }

    @WrapWithCondition(
        method = "extract",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/WeatherEffectRenderer;extractRenderState(Lnet/minecraft/client/multiplayer/ClientLevel;FLnet/minecraft/world/phys/Vec3;Lnet/minecraft/client/renderer/state/level/WeatherRenderState;)V"
        )
    )
    private boolean lumina$skipWeatherExtractWhenTracing(
        WeatherEffectRenderer instance, ClientLevel level, float partialTick, Vec3 camPos, WeatherRenderState state
    ) {
        return !Lumina.session.skipsWorldRaster();
    }

    @WrapWithCondition(
        method = "extract",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/SkyRenderer;extractRenderState(Lnet/minecraft/client/multiplayer/ClientLevel;FLnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/state/level/SkyRenderState;)V"
        )
    )
    private boolean lumina$skipSkyExtractWhenTracing(
        SkyRenderer instance, ClientLevel level, float partialTick, Camera camera, SkyRenderState state
    ) {
        return !Lumina.session.skipsWorldRaster();
    }

    @WrapWithCondition(
        method = "extract",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/WorldBorderRenderer;extract(Lnet/minecraft/world/level/border/WorldBorder;FLnet/minecraft/world/phys/Vec3;DLnet/minecraft/client/renderer/state/level/WorldBorderRenderState;)V"
        )
    )
    private boolean lumina$skipWorldBorderExtractWhenTracing(
        WorldBorderRenderer instance, WorldBorder border, float partialTick, Vec3 camPos, double renderDist, WorldBorderRenderState state
    ) {
        return !Lumina.session.skipsWorldRaster();
    }

    @Inject(method = "extractVisibleBlockEntities", at = @At("HEAD"), cancellable = true)
    private void lumina$skipBlockEntitiesWhenTracing(Camera camera, float partialTick, LevelRenderState state, CallbackInfo ci) {
        if (Lumina.session.skipsWorldRaster()) ci.cancel();
    }

    @Inject(method = "extractVisibleEntities", at = @At("HEAD"), cancellable = true)
    private void lumina$skipEntitiesWhenRaytracedText(Camera camera, Frustum frustum, DeltaTracker deltaTracker, LevelRenderState state, CallbackInfo ci) {
        if (!Lumina.session.skipsWorldRaster() || LuminaConfig.INSTANCE.getFloatingTextMode() != FloatingTextMode.RAYTRACED) return;
        double scale = Mth.clamp(minecraft.options.getEffectiveRenderDistance() / 8.0, 1.0, 2.5)
            * minecraft.options.entityDistanceScaling().get();
        Entity.setViewScale(scale);
        state.lastEntityRenderStateCount = 0;
        ci.cancel();
    }

    @WrapOperation(
        method = "extractVisibleEntities",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/extract/LevelExtractor;isEntityVisible(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/client/renderer/culling/Frustum;DDDFJ)Z"
        )
    )
    private boolean lumina$onlyOverlayEntitiesWhenTracing(
        LevelExtractor instance, Entity entity, Frustum frustum, double camX, double camY, double camZ, float partialTick, long fadeMs,
        Operation<Boolean> original
    ) {
        if (Lumina.session.skipsWorldRaster() &&
            !(entity instanceof Display.TextDisplay || entity instanceof Player || entity.shouldShowName() || entity.hasCustomName())) {
            return false;
        }
        return original.call(instance, entity, frustum, camX, camY, camZ, partialTick, fadeMs);
    }
}
