#ifndef LUMINA_SKYLIGHT_GLSL
#define LUMINA_SKYLIGHT_GLSL

#include "include/atmosphere.glsl"

vec3 luminaSkyDomeRadiance(
    vec3 direction,
    vec3 sunDir,
    float sunIntensity,
    float moonIntensity,
    float diskRadius
) {
    vec3 moonDir = -sunDir;
    return luminaEvaluateAtmosphere(direction, sunDir, sunIntensity, moonDir, moonIntensity, diskRadius);
}

vec3 luminaSkyDomeRadiance(vec3 direction, vec3 skyColor) {
    vec3 baseSky = max(skyColor, vec3(0.0));
    float normY = normalize(direction).y;
    if (normY >= 0.0) {
        float elevation = clamp(normY, 0.0, 1.0);
        return baseSky * mix(0.75, 1.0, elevation);
    } else {
        float depth = clamp(-normY, 0.0, 1.0);
        return baseSky * mix(0.75, 0.35, depth);
    }
}

#endif
