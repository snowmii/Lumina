#ifndef LUMINA_SHADING_NORMAL_GLSL
#define LUMINA_SHADING_NORMAL_GLSL

vec3 luminaAdaptShadingNormal(vec3 normal, vec3 geometricNormal, vec3 outgoing) {
    return dot(normal, geometricNormal) < -1.0e-5 ? geometricNormal : normal;
}

vec3 luminaOrientShadingNormalToView(vec3 normal, vec3 geometricNormal, vec3 outgoing) {
    if (dot(normal, geometricNormal) < -1.0e-5) {
        return geometricNormal;
    }
    float nDotVg = dot(geometricNormal, outgoing);
    if (nDotVg <= 1.0e-4) {
        return normal;
    }
    float minCos = min(0.02, 0.5 * nDotVg);
    float nDotV = dot(normal, outgoing);
    if (nDotV >= minCos) {
        return normal;
    }
    float blend = clamp((minCos - nDotV) / max(nDotVg - nDotV, 1.0e-5), 0.0, 1.0);
    return normalize(mix(normal, geometricNormal, blend));
}

#endif
