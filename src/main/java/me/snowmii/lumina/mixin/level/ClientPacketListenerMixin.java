package me.snowmii.lumina.mixin.level;

import me.snowmii.lumina.Lumina;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundBlockEventPacket;
import net.minecraft.network.protocol.game.ClientboundEntityEventPacket;
import net.minecraft.network.protocol.game.ClientboundMapItemDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityLinkPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
public abstract class ClientPacketListenerMixin {
    @Shadow
    private ClientLevel level;

    @Inject(method = "handleBlockEntityData", at = @At("TAIL"))
    private void lumina$onBlockEntityData(ClientboundBlockEntityDataPacket packet, CallbackInfo ci) {
        Lumina.luminaRenderer.markBlockEntityChanged(level, packet.getPos());
    }

    @Inject(method = "handleBlockEvent", at = @At("TAIL"))
    private void lumina$onBlockEvent(ClientboundBlockEventPacket packet, CallbackInfo ci) {
        Lumina.luminaRenderer.markBlockEvent(level, packet.getPos());
    }

    @Inject(method = "handleSetEntityData", at = @At("TAIL"))
    private void lumina$onSetEntityData(ClientboundSetEntityDataPacket packet, CallbackInfo ci) {
        Lumina.luminaRenderer.markEntityChanged(level, packet.id());
    }

    @Inject(method = "handleSetEquipment", at = @At("TAIL"))
    private void lumina$onSetEquipment(ClientboundSetEquipmentPacket packet, CallbackInfo ci) {
        Lumina.luminaRenderer.markEntityChanged(level, packet.getEntity());
    }

    @Inject(method = "handleEntityEvent", at = @At("TAIL"))
    private void lumina$onEntityEvent(ClientboundEntityEventPacket packet, CallbackInfo ci) {
        if (level == null) return;
        var entity = packet.getEntity(level);
        if (entity != null) Lumina.luminaRenderer.markEntityChanged(level, entity.getId());
    }

    @Inject(method = "handleSetEntityPassengersPacket", at = @At("TAIL"))
    private void lumina$onSetPassengers(ClientboundSetPassengersPacket packet, CallbackInfo ci) {
        Lumina.luminaRenderer.markEntityChanged(level, packet.getVehicle());
        for (int passenger : packet.getPassengers()) Lumina.luminaRenderer.markEntityChanged(level, passenger);
    }

    @Inject(method = "handleEntityLinkPacket", at = @At("TAIL"))
    private void lumina$onEntityLink(ClientboundSetEntityLinkPacket packet, CallbackInfo ci) {
        Lumina.luminaRenderer.markEntityChanged(level, packet.getSourceId());
        Lumina.luminaRenderer.markEntityChanged(level, packet.getDestId());
    }

    @Inject(method = "handleMapItemData", at = @At("TAIL"))
    private void lumina$onMapItemData(ClientboundMapItemDataPacket packet, CallbackInfo ci) {
        Lumina.luminaRenderer.markMapDataChanged(level, packet.mapId().id());
    }
}
