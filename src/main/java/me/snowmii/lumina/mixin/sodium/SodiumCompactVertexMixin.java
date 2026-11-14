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
    private static final int COMPACT_POSITION_BITS_MASK = 0x3fffffff;
    private static final int PACKED_EMISSION_SHIFT = 30;

    @Inject(method = "getEncoder", at = @At("RETURN"), cancellable = true)
    private void lumina$encodeEmission(CallbackInfoReturnable<ChunkVertexEncoder> cir) {
        ChunkVertexEncoder encoder = cir.getReturnValue();
        cir.setReturnValue((ptr, material, vertices, section) -> {
            if (!LuminaConfig.INSTANCE.getEnabled()) return encoder.write(ptr, material, vertices, section);
            for (var vertex : vertices) vertex.ao = 1.0f;
            long end = encoder.write(ptr, material, vertices, section);
            float u = (vertices[0].u + vertices[1].u + vertices[2].u + vertices[3].u) * 0.25f;
            float v = (vertices[0].v + vertices[1].v + vertices[2].v + vertices[3].v) * 0.25f;
            int emission = LuminaRenderState.terrainEmitsAt(u, v) ? Math.clamp(LuminaRenderState.lightEmission(), 0, 15) : 0;
            for (int vertex = 0; vertex < 4; vertex++) {
                long address = ptr + (long) vertex * CompactChunkVertex.STRIDE;
                MemoryUtil.memPutInt(address, (MemoryUtil.memGetInt(address) & COMPACT_POSITION_BITS_MASK) | ((emission & 3) << PACKED_EMISSION_SHIFT));
                MemoryUtil.memPutInt(address + 4, (MemoryUtil.memGetInt(address + 4) & COMPACT_POSITION_BITS_MASK) | ((emission >>> 2) << PACKED_EMISSION_SHIFT));
            }
            return end;
        });
    }
}
