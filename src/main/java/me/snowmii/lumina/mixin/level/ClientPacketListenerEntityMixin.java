package me.snowmii.lumina.mixin.level;

import com.llamalad7.mixinextras.sugar.Local;
import me.snowmii.lumina.Lumina;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundAnimatePacket;
import net.minecraft.network.protocol.game.ClientboundEntityEventPacket;
import net.minecraft.network.protocol.game.ClientboundHurtAnimationPacket;
import net.minecraft.network.protocol.game.ClientboundMapItemDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityLinkPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
public abstract class ClientPacketListenerEntityMixin {
    @Inject(method = "handleSetEntityData", at = @At("TAIL"))
    private void lumina$wakeFromData(ClientboundSetEntityDataPacket packet, CallbackInfo callback) {
        Lumina.luminaRenderer.markEntityDirty(packet.id());
    }

    @Inject(method = "handleSetEquipment", at = @At("TAIL"))
    private void lumina$wakeFromEquipment(ClientboundSetEquipmentPacket packet, CallbackInfo callback) {
        Lumina.luminaRenderer.markEntityDirty(packet.getEntity());
    }

    @Inject(method = "handleUpdateAttributes", at = @At("TAIL"))
    private void lumina$wakeFromAttributes(ClientboundUpdateAttributesPacket packet, CallbackInfo callback) {
        Lumina.luminaRenderer.markEntityDirty(packet.getEntityId());
    }

    @Inject(method = "handleEntityEvent", at = @At("TAIL"))
    private void lumina$wakeFromEvent(ClientboundEntityEventPacket packet, CallbackInfo callback, @Local Entity entity) {
        if (entity != null) Lumina.luminaRenderer.markEntityDirty(entity.getId());
    }

    @Inject(method = "handleMapItemData", at = @At("TAIL"))
    private void lumina$wakeFromMapData(ClientboundMapItemDataPacket packet, CallbackInfo callback) {
        Lumina.luminaRenderer.markMapFramesDirty(packet.mapId());
    }

    @Inject(method = "handleAnimate", at = @At("TAIL"))
    private void lumina$wakeFromAnimation(ClientboundAnimatePacket packet, CallbackInfo callback) {
        Lumina.luminaRenderer.markEntityDirty(packet.getId());
    }

    @Inject(method = "handleHurtAnimation", at = @At("TAIL"))
    private void lumina$wakeFromHurt(ClientboundHurtAnimationPacket packet, CallbackInfo callback) {
        Lumina.luminaRenderer.markEntityDirty(packet.id());
    }

    @Inject(method = "handleEntityLinkPacket", at = @At("TAIL"))
    private void lumina$wakeFromLeash(ClientboundSetEntityLinkPacket packet, CallbackInfo callback) {
        Lumina.luminaRenderer.markEntityDirty(packet.getSourceId());
        Lumina.luminaRenderer.markEntityDirty(packet.getDestId());
    }

    @Inject(method = "handleSetEntityPassengersPacket", at = @At("TAIL"))
    private void lumina$wakeFromPassengers(ClientboundSetPassengersPacket packet, CallbackInfo callback) {
        Lumina.luminaRenderer.markEntityDirty(packet.getVehicle());
        for (int passenger : packet.getPassengers()) Lumina.luminaRenderer.markEntityDirty(passenger);
    }
}
