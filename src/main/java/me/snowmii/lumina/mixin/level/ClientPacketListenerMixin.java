package me.snowmii.lumina.mixin.level;

import me.snowmii.lumina.Lumina;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundBlockEventPacket;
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
        Lumina.session.markBlockEntityChanged(level, packet.getPos());
    }

    @Inject(method = "handleBlockEvent", at = @At("TAIL"))
    private void lumina$onBlockEvent(ClientboundBlockEventPacket packet, CallbackInfo ci) {
        Lumina.session.markBlockEvent(level, packet.getPos());
    }
}
