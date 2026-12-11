#ifndef LUMINA_MATERIAL_DIELECTRIC_GLSL
#define LUMINA_MATERIAL_DIELECTRIC_GLSL

#include "material/bsdf.glsl"

struct InterfaceEvent { vec3 refracted; float reflectance, radianceScale; bool totalInternal; vec2 ior; };

float dielectricFresnel(float cosI, float n1, float n2) {
    float eta = n1 / max(n2, 1.0e-4), sinT2 = eta * eta * max(1.0 - cosI * cosI, 0.0);
    if (sinT2 >= 1.0) return 1.0;
    float cosT = sqrt(max(1.0 - sinT2, 0.0));
    float rs = (n1 * cosI - n2 * cosT) / max(n1 * cosI + n2 * cosT, 1.0e-8);
    float rp = (n1 * cosT - n2 * cosI) / max(n1 * cosT + n2 * cosI, 1.0e-8);
    return clamp(0.5 * (rs * rs + rp * rp), 0.0, 1.0);
}

float slabReflectance(float r) { return 2.0 * r / (1.0 + r); }

vec3 glassBeerLambert(vec3 linearColor, float alpha, float dist) {
    return exp(-max(-log(max(linearColor, vec3(1.0e-4))), vec3(0.0)) * (clamp(alpha, 0.0, 1.0) * max(dist, 0.0)));
}

vec3 dielectricStepOrigin(vec3 pos, vec3 geom, vec3 dir, bool exitedToAir) {
    return offsetRayOrigin(pos, geom, exitedToAir ? -dir : dir);
}

InterfaceEvent computeInterfaceEvent(vec3 dir, vec3 normal, bool water, bool back, bool submerged, bool pane, float glassIor) {
    float outside = submerged ? WATER_IOR : 1.0;
    float n1 = water ? (back ? WATER_IOR : 1.0) : (back ? glassIor : outside);
    float n2 = water ? (back ? 1.0 : WATER_IOR) : (back ? outside : glassIor);
    vec3 refracted = pane ? dir : refract(dir, normal, n1 / n2);
    bool tir = dot(refracted, refracted) <= 0.0;
    float fresnel = tir ? 1.0 : dielectricFresnel(clamp(dot(-dir, normal), 0.0, 1.0), pane ? outside : n1, pane ? glassIor : n2);
    vec2 ior = pane ? vec2(outside) : vec2(n1, n2);
    float ratio = ior.x / ior.y;
    return InterfaceEvent(tir ? refracted : normalize(refracted), pane ? slabReflectance(fresnel) : fresnel, ratio * ratio, tir, ior);
}

#endif
