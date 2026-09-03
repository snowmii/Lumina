#ifndef LUMINA_SKYLIGHT_GLSL
#define LUMINA_SKYLIGHT_GLSL

vec3 luminaSkyDomeRadiance(vec3 direction, vec3 skyColor) {
    float elevation = max(normalize(direction).y, 0.0);
    return max(skyColor, vec3(0.0)) * elevation;
}

// Uniform upper-hemisphere irradiance, normalized by pi.
vec3 luminaSkyDomeIrradiance(vec3 normal, vec3 skyColor) {
    float exposure = 0.5 + 0.5 * clamp(normalize(normal).y, -1.0, 1.0);
    return max(skyColor, vec3(0.0)) * exposure;
}

#endif
