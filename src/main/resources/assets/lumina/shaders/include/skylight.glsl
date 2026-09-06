#ifndef LUMINA_SKYLIGHT_GLSL
#define LUMINA_SKYLIGHT_GLSL

vec3 luminaSkyDomeRadiance(vec3 direction, vec3 skyColor) {
    float elevation = max(normalize(direction).y, 0.0);
    return max(skyColor, vec3(0.0)) * elevation;
}

#endif
