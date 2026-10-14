#ifndef LUMINA_PATH_GI_GLSL
#define LUMINA_PATH_GI_GLSL

#include "bsdf.glsl"
#include "skylight.glsl"
#include "sky_cache.glsl"
#include "giver_taker_gi.glsl"
#include "rt_query.glsl"

const float LUMINA_BLOCK_LIGHT_SCALE = 3.5;
const float LUMINA_GI_SKY_SCALE = 3.5;

struct PathState {
    vec3 origin;
    vec3 direction;
    vec3 throughput;
    int pathLength; // Completed SECONDARY scatters; primary launch is 0. [0,maxBounces) eligible.
    bool inMedium;
    bool mediumIsWater;
    float mediumIor;
    vec3 mediumColor;
    bool isSpecular;
    float previousBsdfPdf; // Zero for delta/dielectric events.
    // Learned block-light NEE at the vertex this ray left (learned_lights.glsl); lightBeta < 0: no emitter competitor.
    int lightEntry; // bit 30 (or -2 for global-only) marks a surface proposal at the source vertex
    float lightBeta;
    vec3 lightVertex;
    int lightTrainEntry;
    float lightTrainWeight;
    float neeChoice; // probability the vertex this ray left ran NEE at all (one-ray mode; else 1)
    float fireflyK;  // firefly filter scale: 1 at the camera, shrinks with each scatter's spread (luminaFireflyK)
    float sunSelect; // probability the vertex this ray left picked the sun for NEE (1: sun always sampled)
};

// Existing finite transport domain; endpoint emission and atmosphere remain eligible.
bool luminaEndpointOnly(PathState path, int maxBounces) {
    return path.pathLength >= maxBounces || path.pathLength >= 8;
}

void luminaResetMis(inout PathState path) {
    path.previousBsdfPdf = 0.0;
    path.lightBeta = -1.0;
    path.lightTrainEntry = -1;
    path.sunSelect = 1.0;
    path.neeChoice = 1.0;
}

float primaryDielectricWeight(float reflectance, float transmission, bool transmit) {
    return transmit ? clamp(transmission, 0.0, 1.0) * (1.0 - reflectance) : reflectance;
}

vec3 evaluateHitEmission(LuminaBounceHit hit, vec3 rayDirection, float blockLightIntensity) {
    if (!luminaHasBrightness(hit.emissionLevel)) return vec3(0.0);
    float effectiveIntensity = blockLightIntensity * LUMINA_BLOCK_LIGHT_SCALE;
    vec3 baseColor = luminaSrgbToLinear(clamp(hit.texel.rgb * hit.tint, vec3(0.0), vec3(1.0)));
    vec3 emitted = hit.blockMaterial ? baseColor * hit.emissionLevel * effectiveIntensity : vec3(0.0);
    if (dot(emitted, emitted) <= 1.0e-12) {
        emitted = luminaDirectBrightness(hit.texel, hit.emissionLevel, effectiveIntensity);
    }
    return emitted;
}

#include "light_sampling.glsl"

// RTXPT's realtime firefly filter (PathTracerHelpers.hlsli): a biased cap on what one path contributes, scaled by
// how much the path's ray cone has spread, so rare huge samples deep in a path never reach Ray Reconstruction.
// Threshold: celestialParams.w = strength x metered scene luminance (0 = off).
float luminaFireflyK(float k, float pdf) {
    if (!(pdf > 0.0)) return k;
    float angle = 0.6 * acos(max(-1.0, 1.0 - (1.0 / pdf) / (2.0 * LUMINA_BSDF_PI)));
    return max(1.0e-5, k * 32.0 / (32.0 + angle * angle));
}

vec3 luminaFireflyFilter(vec3 contribution, float k) {
    float threshold = celestialParams.w * k;
    float average = (contribution.r + contribution.g + contribution.b) / 3.0;
    return threshold > 0.0 && average > threshold ? contribution * (threshold / average) : contribution;
}

void luminaRememberMis(inout PathState path, LuminaBsdfSample event) {
    path.previousBsdfPdf = event.exactDelta ? 0.0 : event.pdf;
}

bool sampleSurfaceScattering(
    LuminaBounceHit hit,
    LuminaHitSurface hitSurface,
    LuminaBsdfSample bounceSample,
    int maxBounces,
    inout PathState path,
    inout uint seed
) {
    // Final allowed vertex retains one endpoint ray (sky, uncovered emission, delta).
    if (luminaEndpointOnly(path, maxBounces)) return false;

    vec3 hitGeometricNormal = hit.geometricNormal;
    if (dot(hitGeometricNormal, path.direction) > 0.0) {
        hitGeometricNormal = -hitGeometricNormal;
    }

    if (!(bounceSample.pdf > 1.0e-8)) return false;

    float bounceNDotL = max(dot(hitSurface.shadingNormal, bounceSample.direction), 0.0);
    if (bounceNDotL <= 1.0e-8) return false;
    if (dot(hitGeometricNormal, bounceSample.direction) <= 1.0e-4) return false;

    path.origin = luminaOffsetRayOrigin(hit.position, hitGeometricNormal, bounceSample.direction);
    path.direction = bounceSample.direction;
    path.throughput *= bounceSample.f * bounceNDotL / bounceSample.pdf;
    path.fireflyK = luminaFireflyK(path.fireflyK, bounceSample.pdf);
    luminaRememberMis(path, bounceSample);
    path.isSpecular = bounceSample.specular || (hitSurface.material.linearRoughness < 0.2);
    path.pathLength++;
    return true;
}

vec3 evaluateSkyTerminalRadiance(vec3 direction, vec3 sky, vec3 sunDir, vec4 celestial, float sunWeight) {
    float sunIntensity = celestial.x;
    float moonIntensity = celestial.y;
    float diskRadius = celestial.z > 1.0e-5 ? celestial.z : 0.00465;
    vec3 moonDir = -sunDir;
    vec3 scattering = luminaCachedSkyRadiance(direction, sunDir, sky);
    vec3 disks = luminaAtmosphereDisks(direction, sunDir, 0.0, moonDir, moonIntensity, diskRadius);
    vec3 sun = sunDir.y > 0.0
        ? luminaSunDiskRadiance(direction, sunDir, sunIntensity, diskRadius) : vec3(0.0);
    return (scattering + disks) * LUMINA_GI_SKY_SCALE + sun * sunWeight;
}

float luminaSunEmissionWeight(PathState path) {
    if (!(path.previousBsdfPdf > 0.0)) return 1.0;
    float qLight = path.sunSelect * luminaSunPdfSolidAngle(path.direction);
    return luminaPowerHeuristic(path.previousBsdfPdf, qLight);
}


float luminaPixelConeSpread(mat4 proj, vec2 size) {
    return max(2.0 / (abs(proj[0][0]) * size.x), 2.0 / (abs(proj[1][1]) * size.y));
}

vec3 sampleAdjacentViewPosition(sampler2D posTex, vec2 uv, vec3 fallbackCenter) {
    vec4 pos = texture(posTex, uv);
    return luminaFinite(pos.xyz) && pos.w > 0.0 ? pos.xyz : fallbackCenter;
}

vec3 reconstructViewNormalFromNeighborPositions(sampler2D posTex, vec2 uv, vec3 center) {
    vec2 texel = 1.0 / vec2(textureSize(posTex, 0));
    vec3 right = sampleAdjacentViewPosition(posTex, uv + vec2(texel.x, 0.0), center);
    vec3 left  = sampleAdjacentViewPosition(posTex, uv - vec2(texel.x, 0.0), center);
    vec3 up    = sampleAdjacentViewPosition(posTex, uv + vec2(0.0, texel.y), center);
    vec3 down  = sampleAdjacentViewPosition(posTex, uv - vec2(0.0, texel.y), center);
    return normalize(cross(right - left, up - down));
}

#endif
