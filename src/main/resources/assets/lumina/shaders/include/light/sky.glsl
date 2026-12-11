#ifndef LUMINA_LIGHT_SKY_GLSL
#define LUMINA_LIGHT_SKY_GLSL

#include "core/math.glsl"
#include "core/settings.glsl"

#ifdef SKY_CACHE_WRITE
layout(std430, set = 0, binding = 22) writeonly buffer SkyCache { vec4 skyCacheRadiance[]; };
#else
layout(std430, set = 0, binding = 22) readonly buffer SkyCache { vec4 skyCacheRadiance[]; };
#endif

const ivec2 SKY_CACHE_SIZE = ivec2(256, 129);
const int SKY_CACHE_TRANSMITTANCE = 256 * 129;
const float HORIZON_OFFSET = -0.07;

#ifndef SKY_CACHE_WRITE
vec3 skyEnvironment(vec3 dir) {
    vec3 rd = normalize(dir), sDir = sunDirection.xyz;
    float h = length(rd.xz), sh = length(sDir.xz), halfPi = 0.5 * PI;
    float relCos = (h > 1.0e-5 && sh > 1.0e-5) ? dot(rd.xz, sDir.xz) / (h * sh) : 1.0;
    float elev = h < 1.0e-5 ? halfPi : asin(clamp(rd.y, -1.0, 1.0));
    vec2 coord = vec2(acos(clamp(relCos, -1.0, 1.0)) * INV_PI,
        sqrt(clamp(elev - HORIZON_OFFSET, 0.0, halfPi - HORIZON_OFFSET) / (halfPi - HORIZON_OFFSET))) * vec2(SKY_CACHE_SIZE - 1);
    ivec2 lo = ivec2(floor(coord)), hi = min(lo + 1, SKY_CACHE_SIZE - 1);
    vec2 w = fract(coord);
    vec3 sky = mix(
        mix(skyCacheRadiance[lo.y * 256 + lo.x].rgb, skyCacheRadiance[lo.y * 256 + hi.x].rgb, w.x),
        mix(skyCacheRadiance[hi.y * 256 + lo.x].rgb, skyCacheRadiance[hi.y * 256 + hi.x].rgb, w.x), w.y
    );
    if (rd.y < HORIZON_OFFSET) {
        float t = clamp((HORIZON_OFFSET - rd.y) / 0.6, 0.0, 1.0);
        sky = mix(sky, sky * vec3(0.171875, 0.1775, 0.16625), t * t * (3.0 - 2.0 * t));
    }
    return sky;
}

float sunDiskSolidAngle() { float sh = sin(0.5 * celestialParams.z); return max(4.0 * PI * sh * sh, 1.0e-7); }

vec3 celestialDiskRadiance(vec3 dir, bool sun) {
    vec3 rd = normalize(dir);
    float r = celestialParams.z, intensity = sun ? celestialParams.x : celestialParams.y, cosD = cos(r);
    float fade = smoothstep(HORIZON_OFFSET - 0.002, HORIZON_OFFSET + 0.002, rd.y);
    float cosA = dot(rd, normalize(sunDirection.xyz)) * (sun ? 1.0 : -1.0);
    if (r <= 1.0e-5 || intensity <= 1.0e-5 || fade <= 0.0 || cosA < cosD) return vec3(0.0);
    if (sun) {
        float limb = 0.4 + 0.6 * sqrt(max(0.0, 1.0 - max(0.0, 1.0 - cosA * cosA) / max(1.0 - cosD * cosD, 1.0e-8)));
        return skyCacheRadiance[SKY_CACHE_TRANSMITTANCE].rgb * (intensity * fade * limb) / (sunDiskSolidAngle() * 0.8);
    }
    return skyCacheRadiance[SKY_CACHE_TRANSMITTANCE + 1].rgb * (intensity * fade) * (20.0 * vec3(0.85, 0.92, 1.1));
}

vec3 sunRadiance(vec3 dir) { return celestialDiskRadiance(dir, true); }
vec3 moonRadiance(vec3 dir) { return celestialDiskRadiance(dir, false); }
vec3 sampleSky(vec3 dir) { return skyEnvironment(dir) + sunRadiance(dir) + moonRadiance(dir); }
#endif

#endif
