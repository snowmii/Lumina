package me.snowmii.lumina;

import me.snowmii.lumina.engine.material.EmissiveSprites;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Vector3fc;

public final class LuminaRenderState {
    private static final ThreadLocal<Integer> LIGHT_EMISSION = ThreadLocal.withInitial(() -> 0);
    private static final ThreadLocal<Integer> CURRENT_NORMAL = ThreadLocal.withInitial(() -> 0);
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
        if (quad == null) {
            CURRENT_NORMAL.set(0);
            return;
        }
        Vector3fc p0 = quad.position0();
        Vector3fc p1 = quad.position1();
        Vector3fc p2 = quad.position2();
        float ux = p1.x() - p0.x();
        float uy = p1.y() - p0.y();
        float uz = p1.z() - p0.z();
        float vx = p2.x() - p0.x();
        float vy = p2.y() - p0.y();
        float vz = p2.z() - p0.z();
        float nx = uy * vz - uz * vy;
        float ny = uz * vx - ux * vz;
        float nz = ux * vy - uy * vx;
        float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (len > 1e-6f) {
            nx /= len;
            ny /= len;
            nz /= len;
        } else if (quad.direction() != null) {
            Vector3fc dir = quad.direction().getUnitVec3f();
            nx = dir.x();
            ny = dir.y();
            nz = dir.z();
        } else {
            CURRENT_NORMAL.set(0);
            return;
        }
        CURRENT_NORMAL.set(packNormalOct(nx, ny, nz));
    }

    public static void clearQuad() {
        CURRENT_NORMAL.remove();
        QUAD_EMITS.remove();
    }

    public static int packNormalOct(float nx, float ny, float nz) {
        float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (len < 1e-6f) return 0;
        nx /= len;
        ny /= len;
        nz /= len;
        float denom = Math.abs(nx) + Math.abs(ny) + Math.abs(nz);
        float px = nx / denom;
        float py = ny / denom;
        if (nz < 0.0f) {
            float sx = px >= 0.0f ? 1.0f : -1.0f;
            float sy = py >= 0.0f ? 1.0f : -1.0f;
            float newPx = (1.0f - Math.abs(py)) * sx;
            float newPy = (1.0f - Math.abs(px)) * sy;
            px = newPx;
            py = newPy;
        }
        int rawX = Math.round((px * 0.5f + 0.5f) * 254.0f) + 1;
        int rawY = Math.round((py * 0.5f + 0.5f) * 254.0f) + 1;
        return ((rawY & 0xFF) << 8) | (rawX & 0xFF);
    }

    public static int packEmission(int packedLight, int emission) {
        int clampedEmission = Math.max(0, Math.min(15, emission));
        return (packedLight & ~0xF) | clampedEmission;
    }

    public static int packEmissionAndNormal(int packedLight, int emission, float nx, float ny, float nz) {
        return packEmissionAndNormal(packedLight, emission, packNormalOct(nx, ny, nz));
    }

    public static int packEmissionAndNormal(int packedLight, int emission, int packedNormal) {
        int clampedEmission = Math.max(0, Math.min(15, emission));
        int blockLight = (packedLight & 0xF0) | clampedEmission;
        int skyLight = (packedLight >>> 16) & 0xF0;

        int rawX = packedNormal & 0xFF;
        int rawY = (packedNormal >>> 8) & 0xFF;

        blockLight |= (rawX << 8);
        skyLight |= (rawY << 8);
        return (skyLight << 16) | (blockLight & 0xFFFF);
    }

    public static int packEmissionAndNormal(int packedLight, int emission) {
        return packEmissionAndNormal(packedLight, emission, CURRENT_NORMAL.get());
    }
}
