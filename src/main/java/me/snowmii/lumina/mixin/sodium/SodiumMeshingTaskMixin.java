package me.snowmii.lumina.mixin.sodium;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import me.snowmii.lumina.Lumina;
import me.snowmii.lumina.LuminaRenderState;
import me.snowmii.lumina.compat.sodium.SodiumSectionCapture;
import me.snowmii.lumina.engine.geometry.GeometryCapture;
import me.snowmii.lumina.engine.geometry.GeometryStore;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildContext;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.tasks.ChunkBuilderMeshingTask;
import net.caffeinemc.mods.sodium.client.util.task.CancellationToken;
import net.caffeinemc.mods.sodium.client.world.LevelSlice;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(value = ChunkBuilderMeshingTask.class, remap = false)
public abstract class SodiumMeshingTaskMixin {
    @WrapOperation(method = "execute(Lnet/caffeinemc/mods/sodium/client/render/chunk/compile/ChunkBuildContext;Lnet/caffeinemc/mods/sodium/client/util/task/CancellationToken;)Lnet/caffeinemc/mods/sodium/client/render/chunk/compile/ChunkBuildOutput;",
        at = @At(value = "INVOKE", target = "Lnet/caffeinemc/mods/sodium/client/world/LevelSlice;getBlockState(III)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState lumina$blockEmission(LevelSlice slice, int x, int y, int z, Operation<BlockState> original) {
        BlockState state = original.call(slice, x, y, z);
        LuminaRenderState.setLightEmission(state.getLightEmission());
        return state;
    }

    @WrapMethod(method = "execute(Lnet/caffeinemc/mods/sodium/client/render/chunk/compile/ChunkBuildContext;Lnet/caffeinemc/mods/sodium/client/util/task/CancellationToken;)Lnet/caffeinemc/mods/sodium/client/render/chunk/compile/ChunkBuildOutput;")
    private ChunkBuildOutput lumina$capture(ChunkBuildContext context, CancellationToken cancellation, Operation<ChunkBuildOutput> original) {
        var section = ((ChunkBuilderMeshingTask) (Object) this).getRenderSection().getPosition();
        boolean captureWanted = Lumina.luminaRenderer.wantsSectionCapture(section);
        long epoch = GeometryStore.INSTANCE.epoch();
        long revision = GeometryCapture.reserveRevision();
        if (captureWanted) Lumina.luminaRenderer.markSectionCaptureStarted(section, revision);
        try {
            ChunkBuildOutput output = original.call(context, cancellation);
            if (output != null && captureWanted && !cancellation.isCancelled()) {
                SodiumSectionCapture.capture(output, context.cache.getWorldSlice(), epoch, revision,
                    capture -> Lumina.luminaRenderer.captureSection(section, capture));
            }
            return output;
        } finally {
            LuminaRenderState.clearLightEmission();
        }
    }
}
