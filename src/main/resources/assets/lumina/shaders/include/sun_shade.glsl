#ifndef LUMINA_SUN_SHADE_GLSL
#define LUMINA_SUN_SHADE_GLSL

const float LUMINA_SUN_IRRADIANCE = 3.14159265359;
const float LUMINA_SUN_MAX_DISTANCE = 48.0;

vec3 luminaSunLight(vec3 visibility, float nDotL, float sunIntensity) {
    if (nDotL <= 0.0 || sunIntensity <= 0.0) return vec3(0.0);
    return visibility * LUMINA_SUN_IRRADIANCE * sunIntensity * nDotL / LUMINA_SUN_IRRADIANCE;
}

vec3 luminaShadeSun(vec3 albedo, vec3 visibility, float nDotL, float sunIntensity) {
    vec3 sunLight = luminaSunLight(visibility, nDotL, sunIntensity);
    return albedo + albedo * sunLight;
}

#endif
