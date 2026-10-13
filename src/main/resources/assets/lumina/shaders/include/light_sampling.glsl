#ifndef LUMINA_LIGHT_SAMPLING_GLSL
#define LUMINA_LIGHT_SAMPLING_GLSL

float luminaPrimarySkyExposure(float layerAndSky) {
    return clamp(fract(layerAndSky) / 0.25, 0.0, 1.0);
}

float luminaPowerHeuristic(float q, float competitor) {
    float scale = max(q, competitor);
    if (!(scale > 0.0)) return 1.0;
    float a = q / scale, b = competitor / scale;
    return a * a / (a * a + b * b);
}

float luminaSunPdfSolidAngle(vec3 direction) {
    if (!(celestialParams.x > 0.0) || sunDirection.y <= 0.0) return 0.0;
    float radius = celestialParams.z > 1.0e-5 ? celestialParams.z : 0.00465;
    if (dot(normalize(direction), normalize(sunDirection.xyz)) < cos(radius)) return 0.0;
    float sinHalf = sin(radius * 0.5);
    return 1.0 / (4.0 * LUMINA_BSDF_PI * sinHalf * sinHalf);
}

bool luminaSunActive() {
    return celestialParams.x > 0.0 && sunDirection.y > 0.0;
}

/**
 * One sun NEE sample, picked with probability [select] (1: always traced alongside the BSDF continuation).
 * [score]: luminance of the unweighted estimate, the value learned light lists train on.
 */
vec3 luminaSunNee(vec3 position, vec3 normal, vec3 geometricNormal,
    vec3 outgoing, LuminaSurface material, float maxDistance,
    float bsdfSampleCount, float select, out float score, inout uint seed) {
    score = 0.0;
    if (!luminaSunActive() || luminaExactDelta(material) || !(select > 0.0)) return vec3(0.0);
    float radius = celestialParams.z > 1.0e-5 ? celestialParams.z : 0.00465;
    vec3 direction = luminaSampleSunDirection(normalize(sunDirection.xyz), radius, seed);
    float cosine = max(dot(normal, direction), 0.0);
    if (cosine <= 0.0 || dot(geometricNormal, direction) <= 1.0e-4) return vec3(0.0);
    float qSun = luminaSunPdfSolidAngle(direction);
    if (!(qSun > 0.0)) return vec3(0.0);
    float qBsdf = bsdfSampleCount * luminaBsdfPdf(material, normal, outgoing, direction);
    vec3 bsdf = luminaEvaluateBsdf(material, normal, outgoing, direction);
    if (!luminaFinite(bsdf) || dot(bsdf, bsdf) <= 1.0e-16) return vec3(0.0);
    vec3 transmission;
    if (!luminaTraceSunVisibility(luminaOffsetRayOrigin(position, geometricNormal, direction),
        direction, maxDistance, transmission)) return vec3(0.0);
    vec3 unweighted = luminaSunDiskRadiance(direction, sunDirection.xyz, celestialParams.x, radius)
        * transmission * cosine * bsdf / qSun;
    score = luminaLuminance(unweighted);
    vec3 estimate = unweighted * (luminaPowerHeuristic(select * qSun, qBsdf) / select);
    return luminaFinite(estimate) ? estimate : vec3(0.0);
}

/** One fresh sun NEE sample in addition to the ordinary BSDF continuation. */
vec3 luminaDirectSunAtVertex(vec3 position, vec3 normal, vec3 geometricNormal,
    vec3 outgoing, LuminaSurface material, float maxDistance,
    float bsdfSampleCount, inout uint seed) {
    float score;
    return luminaSunNee(position, normal, geometricNormal, outgoing, material, maxDistance,
        bsdfSampleCount, 1.0, score, seed);
}
#endif
