#ifndef LUMINA_SCENE_RADIANCE_GLSL
#define LUMINA_SCENE_RADIANCE_GLSL

// Inverts the Narkowicz ACES fit used by mc_dlss_tonemap.comp:
//   y = (x * (a * x + b)) / (x * (c * x + d) + e)
//   a = 2.51, b = 0.03, c = 2.43, d = 0.59, e = 0.14
// Using the positive root in numerically stable rational form:
//   x = (2 * e * y) / ((b - d * y) + sqrt((b - d * y)^2 + 4 * (a - c * y) * e * y))
vec3 luminaInverseAces(vec3 y) {
    vec3 clampedY = clamp(y, vec3(0.0), vec3(1.0));
    const float a = 2.51;
    const float b = 0.03;
    const float c = 2.43;
    const float d = 0.59;
    const float e = 0.14;

    vec3 bMinusDy = vec3(b) - d * clampedY;
    vec3 discr = bMinusDy * bMinusDy + 4.0 * (vec3(a) - c * clampedY) * (e * clampedY);
    vec3 denom = bMinusDy + sqrt(max(discr, vec3(0.0)));
    vec3 x = (2.0 * e * clampedY) / max(denom, vec3(1.0e-7));
    return mix(vec3(0.0), x, greaterThan(y, vec3(0.0)));
}

#ifndef LUMINA_SRGB_TO_LINEAR_DEFINED
#define LUMINA_SRGB_TO_LINEAR_DEFINED
vec3 luminaSrgbToLinear(vec3 color) {
    bvec3 cutoff = lessThanEqual(color, vec3(0.04045));
    vec3 low = color / 12.92;
    vec3 high = pow((color + 0.055) / 1.055, vec3(2.4));
    return mix(high, low, cutoff);
}
#endif

// Converts SDR raster color into HDR radiance during scene preservation.
vec3 luminaSceneRadiance(vec3 srgb) {
    vec3 clampedSrgb = clamp(srgb, vec3(0.0), vec3(1.0));
    vec3 linearColor = luminaSrgbToLinear(clampedSrgb);
    return luminaInverseAces(linearColor);
}

#endif
