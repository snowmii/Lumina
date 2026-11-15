package me.snowmii.lumina;

import me.snowmii.lumina.engine.material.EmissiveSprites;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.world.level.block.state.BlockState;

public final class LuminaRenderState {
    private static final ThreadLocal<Integer> LIGHT_EMISSION = ThreadLocal.withInitial(() -> 0);
    private static final ThreadLocal<BlockState> TERRAIN_STATE = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> QUAD_EMITS = ThreadLocal.withInitial(() -> true);

    private LuminaRenderState() {}

    public static void setBlockState(BlockState state) {
        TERRAIN_STATE.set(state);
        LIGHT_EMISSION.set(state.getLightEmission());
    }

    public static int lightEmission() {
        return LIGHT_EMISSION.get();
    }

    public static void clearBlockState() {
        TERRAIN_STATE.remove();
        LIGHT_EMISSION.remove();
    }

    public static int quadEmission(int emissionLevel) {
        return QUAD_EMITS.get() ? Math.max(emissionLevel, LIGHT_EMISSION.get()) : 0;
    }

    public static boolean terrainEmitsAt(float u, float v) {
        BlockState state = TERRAIN_STATE.get();
        return state == null || EmissiveSprites.isEmissive(state, u, v);
    }

    public static void setQuad(BakedQuad quad) {
        BlockState state = TERRAIN_STATE.get();
        QUAD_EMITS.set(state == null || quad == null || EmissiveSprites.isEmissive(state, quad.materialInfo().sprite()));
    }

    public static void clearQuad() {
        QUAD_EMITS.remove();
    }

    public static int packEmission(int packedLight, int emission) {
        int clampedEmission = Math.max(0, Math.min(15, emission));
        return (packedLight & ~0xF) | clampedEmission;
    }
}
