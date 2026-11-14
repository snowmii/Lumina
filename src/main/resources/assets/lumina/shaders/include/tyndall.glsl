#ifndef LUMINA_TYNDALL_GLSL
#define LUMINA_TYNDALL_GLSL

bool luminaTyndallEnabled() { return (samplingInfo.z & 32) != 0; }

float luminaTyndallDensity() { return uintBitsToFloat(uint(samplingInfo.z) & 0xffffff00u); }
float luminaWaterTyndallDensity() { return skyColor.w > 0.0 ? skyColor.w : 0.08; }

const float LUMINA_HAZE_RANGE = 32.0;

float luminaHazeBudget(float remaining) { return max(remaining - traceParams.x + LUMINA_HAZE_RANGE, 0.0); }

vec3 luminaMediumTransmittance(float distance, float remaining, bool water) {
    distance = max(distance, 0.0);
    if (!water) return vec3(luminaTyndallEnabled() ? exp(-luminaTyndallDensity() * min(distance, luminaHazeBudget(remaining))) : 1.0);
    float scattering = luminaTyndallEnabled() ? luminaWaterTyndallDensity() : 0.0;
    return exp(-(LUMINA_WATER_ABSORPTION + scattering) * distance);
}

float luminaTyndallPhase(float cosTheta, bool water) {
    cosTheta = clamp(cosTheta, -1.0, 1.0);
    if (water) return luminaMiePhase(cosTheta, 0.85);
    return mix(luminaMiePhase(cosTheta, 0.68), LUMINA_ISOTROPIC_PHASE, 0.25);
}

vec3 luminaSampleTyndallPhase(vec3 forward, bool water, inout uint seed, out float pdf) {
    float u = luminaNextFloat(seed);
    float cosTheta;
    if (!water && u >= 0.75) {
        cosTheta = 1.0 - 2.0 * ((u - 0.75) / 0.25);
    } else {
        float g = water ? 0.85 : 0.68;
        if (!water) u /= 0.75;
        float q = (1.0 - g * g) / (1.0 - g + 2.0 * g * u);
        cosTheta = clamp((1.0 + g * g - q * q) / (2.0 * g), -1.0, 1.0);
    }
    float sinTheta = sqrt(max(1.0 - cosTheta * cosTheta, 0.0));
    float phi = 2.0 * LUMINA_PI * luminaNextFloat(seed);
    vec3 t, b;
    luminaOrthonormalBasis(forward, t, b);
    pdf = luminaTyndallPhase(cosTheta, water);
    return normalize(sinTheta * (t * cos(phi) + b * sin(phi)) + forward * cosTheta);
}

vec3 luminaSampleTyndallSegment(float distance, float scattering, bool water, inout uint seed, out float t) {
    vec3 absorption = water ? LUMINA_WATER_ABSORPTION : vec3(0.0);
    float rate = scattering + min(absorption.r, min(absorption.g, absorption.b));
    float depth = rate * distance;
    float u = luminaNextFloat(seed);
    if (depth < 0.001) {
        t = u * distance;
        return (scattering * distance) * exp(-(absorption + scattering) * t);
    }
    float fraction = 1.0 - exp(-depth);
    float x = u * fraction;
    t = min((x < 0.001 ? x * (1.0 + 0.5 * x) : -log(1.0 - x)) / rate, distance);
    return (scattering * fraction / rate) * exp(-(absorption + (scattering - rate)) * t);
}

float luminaTyndallFreeFlight(float scattering, inout uint seed) {
    float u = luminaNextFloat(seed);
    return (u < 0.001 ? u * (1.0 + 0.5 * u) : -log(1.0 - u)) / scattering;
}

struct LuminaVolumeReservoir {
    float weight;
    vec3 color, position, direction;
    float remaining;
    bool water;
};

bool luminaConsiderVolumeSegment(inout LuminaVolumeReservoir reservoir, vec3 origin, vec3 direction,
    float distance, float remaining, bool water, vec3 throughput, inout uint seed) {
    float scattering = water ? luminaWaterTyndallDensity() : luminaTyndallDensity();
    if (!water) distance = min(distance, luminaHazeBudget(remaining));
    if (!(distance > 0.0) || !(scattering > 0.0)) return false;
    float t;
    vec3 contribution = throughput * luminaSampleTyndallSegment(distance, scattering, water, seed, t);
    float w = luminaLuminance(contribution);
    if (!(w > 0.0) || !luminaFinite(contribution)) return false;
    reservoir.weight += w;
    if (luminaNextFloat(seed) * reservoir.weight < w) {
        reservoir.color = contribution / w;
        reservoir.position = origin + direction * t;
        reservoir.direction = direction;
        reservoir.remaining = max(remaining - t, 0.001);
        reservoir.water = water;
        return true;
    }
    return false;
}

#endif
