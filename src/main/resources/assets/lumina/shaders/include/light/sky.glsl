#ifndef LUMINA_LIGHT_SKY_GLSL
#define LUMINA_LIGHT_SKY_GLSL

#include "core/math.glsl"
#include "core/settings.glsl"

// Sky radiance table (texels by azimuth from the sun and warped elevation, then sun/moon
// transmittance), rebuilt by sky_cache_build only when the sky changes.
#ifdef SKY_CACHE_WRITE
layout(std430, set = 0, binding = 22) writeonly buffer SkyCache {
#else
layout(std430, set = 0, binding = 22) readonly buffer SkyCache {
#endif
    vec4 skyCacheRadiance[];
};
const ivec2 SKY_CACHE_SIZE = ivec2(256, 129);
const int SKY_CACHE_TRANSMITTANCE = SKY_CACHE_SIZE.x * SKY_CACHE_SIZE.y;

// Sky/ground parameters: horizon sits slightly below y=0; moon disk radiance is a fixed bluish tint.
const float HORIZON_OFFSET = -0.07;
const vec3 GROUND_ALBEDO = vec3(0.25, 0.28, 0.22);
const vec3 MOON_DISK_RADIANCE = 20.0 * vec3(0.85, 0.92, 1.1);

#ifndef SKY_CACHE_WRITE
// Sky dome radiance for a direction: bilinear lookup in the sky cache parameterised by azimuth relative to the sun (u) and sqrt-warped elevation (v), darkened below the horizon.
vec3 skyEnvironment(vec3 dir) {
    vec3 rd = normalize(dir);
    vec3 sunDir = sunDirection.xyz;
    float horizontal = length(rd.xz);
    float sunHorizontal = length(sunDir.xz);
    float relativeCos = (horizontal > 1.0e-5 && sunHorizontal > 1.0e-5)
        ? dot(rd.xz, sunDir.xz) / (horizontal * sunHorizontal) : 1.0;
    float halfPi = 0.5 * PI;
    float u = acos(clamp(relativeCos, -1.0, 1.0)) * INV_PI;
    float elevation = horizontal < 1.0e-5 ? halfPi : asin(clamp(rd.y, -1.0, 1.0));
    float effElevation = clamp(elevation - HORIZON_OFFSET, 0.0, halfPi - HORIZON_OFFSET);
    float v = sqrt(effElevation / (halfPi - HORIZON_OFFSET));
    vec2 coord = vec2(u, v) * vec2(SKY_CACHE_SIZE - 1);
    ivec2 lo = ivec2(floor(coord));
    ivec2 hi = min(lo + 1, SKY_CACHE_SIZE - 1);
    vec2 w = fract(coord);
    vec3 low = mix(skyCacheRadiance[lo.y * SKY_CACHE_SIZE.x + lo.x].rgb,
        skyCacheRadiance[lo.y * SKY_CACHE_SIZE.x + hi.x].rgb, w.x);
    vec3 high = mix(skyCacheRadiance[hi.y * SKY_CACHE_SIZE.x + lo.x].rgb,
        skyCacheRadiance[hi.y * SKY_CACHE_SIZE.x + hi.x].rgb, w.x);
    vec3 sky = mix(low, high, w.y);

    float groundEff = rd.y - HORIZON_OFFSET;
    if (groundEff < 0.0) {
        float t = clamp(-groundEff / 0.6, 0.0, 1.0);
        sky = mix(sky, sky * mix(vec3(1.0), GROUND_ALBEDO * 1.5, 0.5) * 0.25, t * t * (3.0 - 2.0 * t));
    }
    return sky;
}

float horizonFadeOf(vec3 dir) {
    return smoothstep(HORIZON_OFFSET - 0.002, HORIZON_OFFSET + 0.002, normalize(dir).y);
}

float sunDiskSolidAngle() {
    float sinHalf = sin(0.5 * celestialParams.z);
    return max(4.0 * PI * sinHalf * sinHalf, 1.0e-7);
}

// Analytic sun disk with limb darkening; zero outside the disk.
vec3 sunRadiance(vec3 dir) {
    float diskRadius = celestialParams.z;
    float sunIntensity = celestialParams.x;
    float cosDisk = cos(diskRadius);
    float cosSun = dot(normalize(dir), normalize(sunDirection.xyz));
    float fade = horizonFadeOf(dir);
    if (diskRadius <= 1.0e-5 || sunIntensity <= 1.0e-5 || fade <= 0.0 || cosSun < cosDisk) return vec3(0.0);
    float sin2Max = max(1.0 - cosDisk * cosDisk, 1.0e-8);
    float sin2 = max(0.0, 1.0 - cosSun * cosSun);
    float limb = 0.4 + 0.6 * sqrt(max(0.0, 1.0 - sin2 / sin2Max));
    vec3 sunTrans = skyCacheRadiance[SKY_CACHE_TRANSMITTANCE].rgb;
    return sunTrans * (sunIntensity * fade * limb) / (sunDiskSolidAngle() * 0.8);
}

vec3 moonRadiance(vec3 dir) {
    float diskRadius = celestialParams.z;
    float moonIntensity = celestialParams.y;
    float fade = horizonFadeOf(dir);
    float cosMoon = -dot(normalize(dir), normalize(sunDirection.xyz));
    if (diskRadius <= 1.0e-5 || moonIntensity <= 1.0e-5 || fade <= 0.0 || cosMoon < cos(diskRadius)) return vec3(0.0);
    vec3 moonTrans = skyCacheRadiance[SKY_CACHE_TRANSMITTANCE + 1].rgb;
    return moonTrans * (moonIntensity * fade) * MOON_DISK_RADIANCE;
}

vec3 sampleSky(vec3 dir) {
    return skyEnvironment(dir) + sunRadiance(dir) + moonRadiance(dir);
}
#endif

#endif
