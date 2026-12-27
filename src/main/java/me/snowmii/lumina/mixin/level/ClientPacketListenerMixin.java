package me.snowmii.lumina.mixin.level;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.session.LuminaRenderState;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.network.protocol.game.ClientboundAnimatePacket;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundBlockEventPacket;
import net.minecraft.network.protocol.game.ClientboundEntityEventPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityLinkPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
public abstract class ClientPacketListenerMixin {
    @Shadow private ClientLevel level;

    @Inject(method = "handleBlockEntityData", at = @At("TAIL"))
    private void lumina$onBlockEntityData(ClientboundBlockEntityDataPacket packet, CallbackInfo ci) {
        Lumina.session.blockEntityUpdated(packet.getPos());
    }

    @Inject(method = "handleBlockEvent", at = @At("TAIL"))
    private void lumina$onBlockEvent(ClientboundBlockEventPacket packet, CallbackInfo ci) {
        Lumina.session.blockEventReceived(packet.getPos());
    }

    @Inject(method = "handleSetEquipment", at = @At("TAIL"))
    private void lumina$onSetEquipment(ClientboundSetEquipmentPacket packet, CallbackInfo ci) {
        Lumina.session.entityMutated(packet.getEntity());
    }

    @Inject(method = "handleAnimate", at = @At("TAIL"))
    private void lumina$onAnimate(ClientboundAnimatePacket packet, CallbackInfo ci) {
        Lumina.session.entityMutated(packet.getId());
    }

    @Inject(method = "handleEntityEvent", at = @At("TAIL"))
    private void lumina$onEntityEvent(ClientboundEntityEventPacket packet, CallbackInfo ci) {
        Entity entity = level == null ? null : packet.getEntity(level);
        if (entity != null) Lumina.session.entityMutated(entity.getId());
    }

    @Inject(method = "handleSetEntityPassengersPacket", at = @At("TAIL"))
    private void lumina$onPassengers(ClientboundSetPassengersPacket packet, CallbackInfo ci) {
        Lumina.session.entityMutated(packet.getVehicle());
        for (int id : packet.getPassengers()) Lumina.session.entityMutated(id);
    }

    @Inject(method = "handleEntityLinkPacket", at = @At("TAIL"))
    private void lumina$onEntityLink(ClientboundSetEntityLinkPacket packet, CallbackInfo ci) {
        Lumina.session.entityMutated(packet.getSourceId());
        Lumina.session.entityMutated(packet.getDestId());
    }

    /** A picked up item keeps the look it had when it was taken until it reaches the player. */
    @WrapOperation(method = "handleTakeItemEntity", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/entity/EntityRenderDispatcher;extractEntity(Lnet/minecraft/world/entity/Entity;F)Lnet/minecraft/client/renderer/entity/state/EntityRenderState;"))
    private EntityRenderState lumina$ownGlowOnly(EntityRenderDispatcher dispatcher, Entity item, float partialTick, Operation<EntityRenderState> original) {
        return LuminaRenderState.runWithOwnLightOnly(Lumina.session.skipsWorldRaster(), () -> original.call(dispatcher, item, partialTick));
    }
}
