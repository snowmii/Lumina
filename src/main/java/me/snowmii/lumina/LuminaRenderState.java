package me.snowmii.lumina;

public final class LuminaRenderState {
    private static final ThreadLocal<Integer> LIGHT_EMISSION = ThreadLocal.withInitial(() -> 0);

    private LuminaRenderState() {}

    public static void setLightEmission(int level) {
        LIGHT_EMISSION.set(level);
    }

    public static int lightEmission() {
        return LIGHT_EMISSION.get();
    }

    public static void clearLightEmission() {
        LIGHT_EMISSION.remove();
    }
}
