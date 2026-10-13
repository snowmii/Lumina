package me.snowmii.lumina.mixin.sodium;

import me.snowmii.lumina.LuminaConfig;
import me.snowmii.lumina.LuminaRenderState;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexEncoder;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.impl.CompactChunkVertex;
import org.lwjgl.system.MemoryUtil;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = CompactChunkVertex.class, remap = false)
public abstract class SodiumCompactVertexMixin {
    @Inject(method = "getEncoder", at = @At("RETURN"), cancellable = true)
    private void lumina$encodeEmission(CallbackInfoReturnable<ChunkVertexEncoder> cir) {
        ChunkVertexEncoder encoder = cir.getReturnValue();
        cir.setReturnValue((ptr, material, vertices, section) -> {
            if (!LuminaConfig.INSTANCE.getEnabled()) return encoder.write(ptr, material, vertices, section);
            // Preserve tint while removing baked AO/directional lighting for path transport.
            for (var vertex : vertices) vertex.ao = 1.0f;
            long end = encoder.write(ptr, material, vertices, section);
            int emission = Math.clamp(LuminaRenderState.lightEmission(), 0, 15);
            // Each packed position word uses 30 bits. Keep the 20-byte Sodium layout
            // and use the four otherwise unused bits for vanilla block emission.
            for (int vertex = 0; vertex < 4; vertex++) {
                long address = ptr + (long) vertex * CompactChunkVertex.STRIDE;
                MemoryUtil.memPutInt(address, (MemoryUtil.memGetInt(address) & 0x3fffffff) | ((emission & 3) << 30));
                MemoryUtil.memPutInt(address + 4, (MemoryUtil.memGetInt(address + 4) & 0x3fffffff) | ((emission >>> 2) << 30));
            }
            return end;
        });
    }
}
