#ifndef LUMINA_SKY_CACHE_GLSL
#define LUMINA_SKY_CACHE_GLSL

// Filled every frame on the GPU by sky_cache_build.comp: azimuth relative to the sun x sqrt(elevation),
// then two entries of atmospheric transmittance toward the sun and the moon.
#ifdef LUMINA_SKY_CACHE_WRITE
layout(set = 0, binding = 22, std430) writeonly buffer LuminaSkyCache {
#else
layout(set = 0, binding = 22, std430) readonly buffer LuminaSkyCache {
#endif
    ivec4 skyCacheSize;
    vec4 skyCacheRadiance[];
};
const ivec2 LUMINA_SKY_CACHE_SIZE = ivec2(256, 129);
const int LUMINA_SKY_CACHE_TRANSMITTANCE = LUMINA_SKY_CACHE_SIZE.x * LUMINA_SKY_CACHE_SIZE.y;

#ifndef LUMINA_SKY_CACHE_WRITE
vec3 luminaCachedSkyRadiance(vec3 direction, vec3 sunDir) {
    vec3 rd = normalize(direction);
    float horizontal = length(rd.xz);
    float sunHorizontal = length(sunDir.xz);
    // Azimuth follows the current interpolated sun.
    float relativeCos = (horizontal > 1.0e-5 && sunHorizontal > 1.0e-5)
        ? dot(rd.xz, sunDir.xz) / (horizontal * sunHorizontal) : 1.0;
    const float LUMINA_HALF_PI = 0.5 * LUMINA_PI;
    float u = acos(clamp(relativeCos, -1.0, 1.0)) * (1.0 / LUMINA_PI);
    float elevation = horizontal < 1.0e-5 ? LUMINA_HALF_PI : asin(clamp(rd.y, -1.0, 1.0));
    float effElevation = clamp(elevation - LUMINA_HORIZON_OFFSET, 0.0, LUMINA_HALF_PI - LUMINA_HORIZON_OFFSET);
    float v = sqrt(effElevation / (LUMINA_HALF_PI - LUMINA_HORIZON_OFFSET));
    vec2 coordinate = vec2(u, v) * vec2(skyCacheSize.xy - 1);
    ivec2 lo = ivec2(floor(coordinate));
    ivec2 hi = min(lo + 1, skyCacheSize.xy - 1);
    vec2 weight = fract(coordinate);
    vec3 low = mix(skyCacheRadiance[lo.y * skyCacheSize.x + lo.x].rgb,
        skyCacheRadiance[lo.y * skyCacheSize.x + hi.x].rgb, weight.x);
    vec3 high = mix(skyCacheRadiance[hi.y * skyCacheSize.x + lo.x].rgb,
        skyCacheRadiance[hi.y * skyCacheSize.x + hi.x].rgb, weight.x);
    return luminaAtmosphereGroundTint(rd.y, mix(low, high, weight.y));
}

// Same transmittance the sky pass applies to the visible disks, so direct light reddens with the sky.
vec3 luminaCachedCelestialTransmittance(bool moon) {
    return skyCacheRadiance[LUMINA_SKY_CACHE_TRANSMITTANCE + (moon ? 1 : 0)].rgb;
}
#endif

#endif
