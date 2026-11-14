#ifndef LUMINA_SHADING_NORMAL_GLSL
#define LUMINA_SHADING_NORMAL_GLSL

vec3 luminaAdaptShadingNormal(vec3 normal, vec3 geometricNormal, vec3 outgoing) {
    return dot(normal, geometricNormal) < -1.0e-5 ? geometricNormal : normal;
}

#endif
