#ifndef LUMINA_MATERIAL_DIELECTRIC_GLSL
#define LUMINA_MATERIAL_DIELECTRIC_GLSL

#include "material/bsdf.glsl"

// Outcome of a ray meeting a dielectric interface: refracted direction, Fresnel reflectance, TIR, indices of refraction and radiance scale.
struct InterfaceEvent {
    vec3 refracted;
    float reflectance;
    bool totalInternal;
    vec2 ior;
    float radianceScale;
};

// Unpolarised Fresnel reflectance via Snell's law; 1 on total internal reflection.
float dielectricFresnel(float cosIncident, float n1, float n2) {
    float eta = n1 / max(n2, 1.0e-4);
    float sinT2 = eta * eta * max(1.0 - cosIncident * cosIncident, 0.0);
    if (sinT2 >= 1.0) return 1.0;
    float cosT = sqrt(max(1.0 - sinT2, 0.0));
    float rs = (n1 * cosIncident - n2 * cosT) / max(n1 * cosIncident + n2 * cosT, 1.0e-8);
    float rp = (n1 * cosT - n2 * cosIncident) / max(n1 * cosT + n2 * cosIncident, 1.0e-8);
    return clamp(0.5 * (rs * rs + rp * rp), 0.0, 1.0);
}

// Reflectance of a thin parallel slab including inter-reflections: 2R/(1+R).
float slabReflectance(float r) {
    return 2.0 * r / (1.0 + r);
}

// Glass transmittance from the texture colour: absorption = -log(color) scaled by alpha, attenuated over dist.
vec3 glassBeerLambert(vec3 linearColor, float alpha, float dist) {
    vec3 absorption = max(-log(max(linearColor, vec3(1.0e-4))), vec3(0.0)) * clamp(alpha, 0.0, 1.0);
    return exp(-absorption * max(dist, 0.0));
}

// Next ray origin after an interface; when exiting to air offset against the direction.
vec3 dielectricStepOrigin(vec3 position, vec3 geometric, vec3 direction, bool exitedToAir) {
    return offsetRayOrigin(position, geometric, exitedToAir ? -direction : direction);
}

// Determine IORs on each side (water, glass, submerged, front/back), refract (panes pass straight through), and compute reflectance. Radiance scales by (n1/n2)^2.
InterfaceEvent computeInterfaceEvent(
    vec3 direction,
    vec3 normal,
    bool water,
    bool back,
    bool submerged,
    bool pane,
    float glassIor
) {
    float outside = submerged ? WATER_IOR : 1.0;
    float n1 = water ? (back ? WATER_IOR : 1.0) : (back ? glassIor : outside);
    float n2 = water ? (back ? 1.0 : WATER_IOR) : (back ? outside : glassIor);
    InterfaceEvent ev;
    ev.refracted = pane ? direction : refract(direction, normal, n1 / n2);
    ev.totalInternal = dot(ev.refracted, ev.refracted) <= 0.0;
    float cosI = clamp(dot(-direction, normal), 0.0, 1.0);
    float fresnel = ev.totalInternal ? 1.0 : dielectricFresnel(cosI, pane ? outside : n1, pane ? glassIor : n2);
    ev.reflectance = pane ? slabReflectance(fresnel) : fresnel;
    if (!ev.totalInternal) ev.refracted = normalize(ev.refracted);
    ev.ior = pane ? vec2(outside) : vec2(n1, n2);
    ev.radianceScale = (ev.ior.x / ev.ior.y) * (ev.ior.x / ev.ior.y);
    return ev;
}

#endif
