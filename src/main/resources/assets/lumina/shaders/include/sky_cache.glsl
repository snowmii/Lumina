#ifndef LUMINA_SKY_CACHE_GLSL
#define LUMINA_SKY_CACHE_GLSL

layout(set = 0, binding = 22, std430) readonly buffer LuminaSkyCache {
    ivec4 skyCacheSize;
    vec4 skyCacheRadiance[];
};

vec3 luminaCachedSkyRadiance(vec3 direction, vec3 sunDir, vec3 fallbackSky) {
    vec3 rd = normalize(direction);
    if (skyCacheSize.x == 0) return luminaSkyDomeRadiance(rd, fallbackSky);
    float horizontal = length(rd.xz);
    float sunHorizontal = length(sunDir.xz);
    // Azimuth follows the current interpolated sun, independently of CPU update frequency.
    float relativeCos = (horizontal > 1.0e-5 && sunHorizontal > 1.0e-5)
        ? dot(rd.xz, sunDir.xz) / (horizontal * sunHorizontal) : 1.0;
    const float LUMINA_HALF_PI = 0.5 * LUMINA_PI;
    float u = acos(clamp(relativeCos, -1.0, 1.0)) * (1.0 / LUMINA_PI);
    float elevation = horizontal < 1.0e-5 ? LUMINA_HALF_PI : asin(clamp(rd.y, 0.0, 1.0));
    float v = sqrt(elevation * (1.0 / LUMINA_HALF_PI));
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

#endif
