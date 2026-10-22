#ifndef LUMINA_HEIGHT_FOG_GLSL
#define LUMINA_HEIGHT_FOG_GLSL

// World-anchored air medium: extinction sigma0 at and below the base height, decaying
// exponentially above it. Optical depth along a ray and its inverse are closed form, so
// shafts stay fixed in the world and distance sampling stays analytic.
// ponytail: fixed sea-level base and scale height; expose knobs if worlds need other profiles.
const float LUMINA_FOG_BASE_HEIGHT = 63.0;
const float LUMINA_FOG_SCALE_HEIGHT = 48.0;

float luminaTyndallDensity() {
    return uintBitsToFloat(uint(samplingInfo.z) & 0xffffff00u);
}

float luminaWaterTyndallDensity() {
    return skyColor.w > 0.0 ? skyColor.w : 0.08;
}

// Height above the fog base; ray space is relative to the current section.
float luminaFogHeight(vec3 position) {
    return float(sceneData.y) * 16.0 + position.y - LUMINA_FOG_BASE_HEIGHT;
}

float luminaFogRelativeDensity(float height) {
    return exp(-max(height, 0.0) / LUMINA_FOG_SCALE_HEIGHT);
}

float luminaOneMinusExp(float x) {
    return abs(x) < 1.0e-3 ? x * (1.0 - 0.5 * x) : 1.0 - exp(-x);
}

float luminaLog1p(float x) {
    return abs(x) < 1.0e-3 ? x * (1.0 - 0.5 * x) : log(1.0 + x);
}

// Rays this flat see constant density; path and inverse share the cutoff so sampling stays exact.
const float LUMINA_FOG_FLAT = 1.0e-4;

// Optical depth over sigma0 along origin + direction * [0, distance], from height h0 and direction.y = dy.
float luminaFogPath(float h0, float dy, float distance) {
    if (abs(dy) < LUMINA_FOG_FLAT) return luminaFogRelativeDensity(h0) * distance;
    float h1 = h0 + dy * distance;
    float lo = min(h0, h1), hi = max(h0, h1);
    float below = max(min(hi, 0.0) - lo, 0.0);
    float a = max(lo, 0.0);
    float above = hi > 0.0 ? LUMINA_FOG_SCALE_HEIGHT * exp(-a / LUMINA_FOG_SCALE_HEIGHT)
        * luminaOneMinusExp((hi - a) / LUMINA_FOG_SCALE_HEIGHT) : 0.0;
    return (below + above) / abs(dy);
}

// Distance at which luminaFogPath reaches depth; negative when the column never holds that much.
float luminaFogPathInverse(float h0, float dy, float depth) {
    if (abs(dy) < LUMINA_FOG_FLAT) return depth / luminaFogRelativeDensity(h0);
    const float H = LUMINA_FOG_SCALE_HEIGHT;
    float column = depth * abs(dy);
    float h1;
    if (dy > 0.0) {
        float below = max(-h0, 0.0);
        if (column <= below) {
            h1 = h0 + column;
        } else {
            float a = max(h0, 0.0);
            float x = (column - below) / (H * exp(-a / H));
            if (x >= 1.0) return -1.0;
            h1 = a - H * luminaLog1p(-x);
        }
    } else {
        float above = h0 > 0.0 ? H * luminaOneMinusExp(h0 / H) : 0.0;
        if (h0 > 0.0 && column <= above) h1 = h0 - H * luminaLog1p(column * exp(h0 / H) / H);
        else h1 = min(h0, 0.0) - (column - above);
    }
    return (h1 - h0) / dy;
}

vec3 luminaTyndallTransmittance(vec3 origin, vec3 direction, float distance, bool water) {
    if (distance <= 0.0) return vec3(1.0);
    if (water) {
        vec3 extinction = LUMINA_WATER_ABSORPTION + vec3(luminaWaterTyndallDensity());
        return exp(-extinction * distance);
    }
    return vec3(exp(-luminaTyndallDensity() * luminaFogPath(luminaFogHeight(origin), direction.y, distance)));
}

#endif
