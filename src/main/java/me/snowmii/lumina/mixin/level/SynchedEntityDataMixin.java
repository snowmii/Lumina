package me.snowmii.lumina.mixin.level;

import me.snowmii.lumina.scene.VersionedEntityData;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

@Mixin(SynchedEntityData.class)
public abstract class SynchedEntityDataMixin implements VersionedEntityData {
    @Unique
    private int lumina$version;

    @Override
    public int lumina$version() {
        return lumina$version;
    }

    @Inject(
        method = "set(Lnet/minecraft/network/syncher/EntityDataAccessor;Ljava/lang/Object;Z)V",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/network/syncher/SynchedEntityData$DataItem;setValue(Ljava/lang/Object;)V")
    )
    private <T> void lumina$onSet(EntityDataAccessor<T> accessor, T value, boolean force, CallbackInfo ci) {
        lumina$version++;
    }

    @Inject(method = "assignValues", at = @At("TAIL"))
    private void lumina$onAssignValues(List<SynchedEntityData.DataValue<?>> values, CallbackInfo ci) {
        lumina$version++;
    }
}
