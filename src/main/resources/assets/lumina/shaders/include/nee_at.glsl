#ifndef LUMINA_NEE_AT_GLSL
#define LUMINA_NEE_AT_GLSL

#include "nee_at_data.glsl"
#include "nee_at_visibility.glsl"

struct AtLightSample {
    uint light;
    vec3 direction;
    float distance;
    float radianceOverPdf;
    bool localSource;
    float globalPdf;
    vec2 emitterBarycentric;
    float solidAnglePdf;
};

float atSunTargetDirect() {
    float sunElevation = asin(clamp(sunDirection.y, -1.0, 1.0));
    float sunOverlap = luminaSunHorizonOverlap(sunElevation, LUMINA_HORIZON_OFFSET, celestialParams.z);
    return sunOverlap > 0.0 ? max(celestialParams.x * sunOverlap, 1e-8) : 0.0;
}
#ifndef LUMINA_TAKER_SHARED_AT_CACHE
float atSunTarget() { return atSunTargetDirect(); }
#endif

float atEndpointWeight(uint light, float solidAnglePdf, float bsdfPdf, float continuationPdf, uint tile,
    bool localAvailable) {
    if (!(bsdfPdf > 0.0) || light >= atCount() || !atEnabled()) return 1.0;
    float q = atSelectionSum(light, tile, localAvailable) * solidAnglePdf;
    return bsdfPdf / max(continuationPdf + q, 1e-30);
}

bool atSampleCandidateCore(uint light, vec3 position, vec3 geometricNormal, bool backSide, float maxDist2,
    float exposure, uint samplesBase, float sunTarget, out vec3 direction, out float radianceOverPdf,
    out float dist, out vec2 bary, out float solidAnglePdf, inout uint seed) {
    direction = vec3(0.0);
    radianceOverPdf = 0.0;
    dist = 0.0;
    bary = vec2(0.0);
    solidAnglePdf = 0.0;
    if (light < AT_DISTANT) {
        if (light == 0u) {
            if (!(sunTarget > 0.0)) return false;
            direction = luminaSampleSunDirection(sunDirection.xyz, celestialParams.z, seed);
            radianceOverPdf = sunTarget;
            solidAnglePdf = atSunPdf();
        } else {
            uvec2 envLeaf = atEnvLeaf(light - 1u);
            float envRadiance = uintBitsToFloat(envLeaf.y);
            if (!(envRadiance > 0.0)) return false;
            uvec3 n = atNode(envLeaf.x);
            vec2 rnd = vec2(luminaNextFloat(seed), luminaNextFloat(seed));
            direction = atSquareToSphere((vec2(n.yz) + rnd) / float(n.x));
            float n2 = float(n.x * n.x);
            radianceOverPdf = envRadiance * (4.0 * AT_PI / n2);
            solidAnglePdf = n2 / (4.0 * AT_PI);
        }
        return (backSide || dot(geometricNormal, direction) > 0.0) && radianceOverPdf > 0.0;
    }
    if (!(exposure > 0.0)) return false;
    uint b = samplesBase + (light - AT_DISTANT) * 4u;
    vec4 p0Max = atSamples[b];
    vec3 p0 = p0Max.xyz;
    vec3 scaledNormal = atSamples[b + 1u].xyz;
    float negDotN = dot(scaledNormal, position - p0);
    if (negDotN <= 0.0) return false;
    vec3 e1 = atSamples[b + 2u].xyz, e2 = atSamples[b + 3u].xyz;
    float r = sqrt(luminaNextFloat(seed));
    float u = r * (1.0 - luminaNextFloat(seed));
    float v = r - u;
    vec3 d = (p0 - position) + e1 * u + e2 * v;
    float distance2 = dot(d, d);
    if (distance2 <= 1e-8 || distance2 > maxDist2 || (!backSide && dot(geometricNormal, d) <= 0.0)) return false;
    float invDist = inversesqrt(distance2);
    dist = distance2 * invDist;
    direction = d * invDist;
    bary = vec2(u, v);
    float scaledAreaCos = negDotN * invDist;
    radianceOverPdf = scaledAreaCos * exposure * (invDist * invDist);
    solidAnglePdf = (p0Max.w * distance2) / max(scaledAreaCos, p0Max.w * 1e-20);
    return radianceOverPdf > 0.0;
}

bool atSampleCandidateEval(uint light, vec3 position, vec3 geometricNormal, bool backSide, float maxDist2,
    float exposure, uint samplesBase, float sunTarget, out vec3 direction, out float radianceOverPdf, inout uint seed) {
    float dist;
    vec2 bary;
    float solidAnglePdf;
    return atSampleCandidateCore(light, position, geometricNormal, backSide, maxDist2, exposure, samplesBase, sunTarget,
        direction, radianceOverPdf, dist, bary, solidAnglePdf, seed);
}

bool atSampleCandidate(uint light, vec3 position, vec3 geometricNormal, bool backSide, float remaining, float maxDist2,
    float exposure, uint samplesBase, float sunTarget, out AtLightSample candidate, inout uint seed) {
    candidate.light = light;
    candidate.distance = remaining;
    candidate.localSource = false;
    candidate.globalPdf = -1.0;
    float dist;
    bool ok = atSampleCandidateCore(light, position, geometricNormal, backSide, maxDist2, exposure, samplesBase,
        sunTarget, candidate.direction, candidate.radianceOverPdf, dist, candidate.emitterBarycentric,
        candidate.solidAnglePdf, seed);
    if (light >= AT_DISTANT) candidate.distance = dist;
    return ok;
}

bool atChooseLight(vec3 position, vec3 normal, vec3 geometricNormal, vec3 outgoing, LuminaSurface material,
    uint tile, float remaining, int count, int localCount, out AtLightSample chosen, out float ratio, inout uint seed) {
    chosen.light = AT_NONE;
    chosen.direction = vec3(0.0);
    chosen.distance = 0.0;
    chosen.radianceOverPdf = 0.0;
    chosen.localSource = false;
    chosen.globalPdf = -1.0;
    chosen.emitterBarycentric = vec2(0.0);
    chosen.solidAnglePdf = 0.0;
    ratio = 0.0;
    float maxDist = remaining + 0.002;
    if (!atEnabled() || luminaExactDelta(material) || remaining <= 0.0001) return false;
    LuminaBsdfVertex bsdfVertex = luminaPrepareBsdfVertex(material, normal, outgoing);
    if (bsdfVertex.pDiffuse <= 0.0 && bsdfVertex.specPdfScale <= 0.0) return false;
    int globalCount = count - localCount;
    float sum = 0.0, chosenWeight = 0.0;
    uint chosenLight = AT_NONE;
    uint chosenSeed = 0u;
    bool chosenLocal = false;
    float chosenSourcePdf = 0.0;
    float maxDist2 = maxDist * maxDist;
    float exposure = max(cameraOffset.w, 0.0);
    uint samplesBase = atHdr(27) / 4u;
    uint lightCount = atCount();
    float sunTarget = atSunTarget();
    uint globalTotal = globalCount > 0 ? atHdr(7) : 0u;
    uint globalProxyBase = globalTotal > 0u ? atHdr(6) : 0u;
    float invGlobalTotal = globalTotal > 0u ? 1.0 / float(globalTotal) : 0.0;
    LUMINA_PROFILE_BEGIN(candidates);
    for (int i = 0; i < count; ++i) {
        bool localSource = i >= globalCount;
        float sourcePdf;
        uint light;
        if (localSource) {
            light = atSampleLocal(tile, luminaNextFloat(seed), sourcePdf);
        } else {
            if (globalTotal == 0u) continue;
            uint b = globalProxyBase + min(uint(luminaNextFloat(seed) * float(globalTotal)), globalTotal - 1u) * 2u;
            light = at[b];
            sourcePdf = float(at[b + 1u]) * invGlobalTotal;
        }
        if (!(sourcePdf > 0.0) || light >= lightCount) continue;
        vec3 candidateDir;
        float candidateRadianceOverPdf;
        uint candidateSeed = seed;
        if (!atSampleCandidateEval(light, position, geometricNormal, bsdfVertex.tTrans > 0.0, maxDist2, exposure,
            samplesBase, sunTarget, candidateDir, candidateRadianceOverPdf, seed)) continue;
        float scatteringPdf = luminaBsdfPdfPrepared(bsdfVertex, normal, outgoing, candidateDir);
        if (!(scatteringPdf > 0.0)) continue;
        float weight = candidateRadianceOverPdf * scatteringPdf / sourcePdf;
        if (isnan(weight) || isinf(weight) || !(weight > 0.0)) continue;
        sum += weight;
        if (luminaNextFloat(seed) < weight / sum) {
            chosenLight = light;
            chosenSeed = candidateSeed;
            chosenLocal = localSource;
            chosenSourcePdf = sourcePdf;
            chosenWeight = weight;
        }
    }
    LUMINA_PROFILE_END(10, candidates);
    if (chosenLight != AT_NONE) {
        atSampleCandidate(chosenLight, position, geometricNormal, bsdfVertex.tTrans > 0.0, remaining, maxDist2, exposure,
            samplesBase, sunTarget, chosen, chosenSeed);
        chosen.localSource = chosenLocal;
        chosen.globalPdf = chosenSourcePdf;
    }
    ratio = sum / max(chosenWeight, 1e-30);
    return chosen.light != AT_NONE && chosenWeight > 0.0;
}

float atShadowDistance(float distance, float remaining) {
    return min(remaining, max(distance * 0.9995, distance - LUMINA_RAY_ORIGIN_MAX));
}

vec3 atShadowTransmittance(vec3 position, vec3 geometricNormal, AtLightSample chosen, float remaining) {
    vec3 origin = luminaOffsetRayOrigin(position, geometricNormal, chosen.direction);
    if (chosen.light < AT_DISTANT) {
        return atTransmittance(origin, chosen.direction, remaining);
    }
    vec3 toTarget = (position + chosen.direction * chosen.distance) - origin;
    float dist = length(toTarget);
    if (dist <= LUMINA_RAY_ORIGIN_EPSILON || dot(toTarget, chosen.direction) <= 0.0) {
        return vec3(1.0);
    }
    return atTransmittance(origin, toTarget / dist, atShadowDistance(dist, remaining));
}

vec3 atChosenEmitted(AtLightSample chosen, float sunTarget, float exposure) {
    if (chosen.light >= AT_DISTANT) return atEmitterRadiance(chosen.light, chosen.emitterBarycentric) * exposure;
    if (chosen.light > 0u) return atSky(chosen.direction);
    return luminaSunDiskRadiance(chosen.direction, sunDirection.xyz, sunTarget, celestialParams.z)
        * luminaCachedCelestialTransmittance(false);
}

vec3 atChosenEmitted(AtLightSample chosen) {
    return atChosenEmitted(chosen, atSunTarget(), max(cameraOffset.w, 0.0));
}

void atChosenPdfs(AtLightSample chosen, uint tile, int localCount, out float globalPdf, out float selectionSum) {
    if (chosen.localSource) {
        globalPdf = atGlobalPdf(chosen.light);
        float localPdf = localCount > 0 ? (chosen.globalPdf >= 0.0 ? chosen.globalPdf : atLocalPdf(tile, chosen.light)) : 0.0;
        selectionSum = globalPdf + localPdf;
    } else {
        globalPdf = chosen.globalPdf >= 0.0 ? chosen.globalPdf : atGlobalPdf(chosen.light);
        selectionSum = globalPdf + (localCount > 0 ? atLocalPdf(tile, chosen.light) : 0.0);
    }
}

vec3 atShadeChosenScored(AtLightSample chosen, float ratio, vec3 normal, vec3 geometricNormal, vec3 outgoing, LuminaSurface material,
    bool hasCompetitor, bool diffuseCompetes, uint tile, int count, int localCount, float invSpp, out float score) {
    score = 0.0;
    if (!luminaBsdfDirectionValid(material, normal, geometricNormal, chosen.direction)) return vec3(0.0);
    vec3 emitted = atChosenEmitted(chosen);
    LuminaBsdfLobes lobes = luminaEvaluateBsdfLobes(material, normal, outgoing, chosen.direction);
    vec3 scattering = lobes.diffuse + lobes.specular;
    if (emitted == vec3(0.0) || scattering == vec3(0.0)) return vec3(0.0);
    float chosenGlobalPdf, selectionSum;
    atChosenPdfs(chosen, tile, localCount, chosenGlobalPdf, selectionSum);
    float lightPdf = selectionSum * chosen.solidAnglePdf;
    float sourceCount = float(chosen.localSource ? localCount : count - localCount);
    float coefficient = ratio / max(sourceCount * lightPdf, 1e-30);
    if (hasCompetitor) {
        if (diffuseCompetes) {
            float competitorPdf = luminaBsdfMixturePdf(material, dot(normal, outgoing), lobes);
            scattering *= lightPdf / max(lightPdf + competitorPdf, 1e-30);
        } else {
            float mis = lightPdf / max(lightPdf + lobes.specularPdf, 1e-30);
            scattering = lobes.diffuse + lobes.specular * mis;
        }
    }
    vec3 direct = emitted * scattering * (coefficient * abs(dot(normal, chosen.direction)));
    float lum = luminaLuminance(max(direct, vec3(0.0)));
    if (lum > 0.0) {
        float minimumGlobalPdf = 1.0 / float(max(atHdr(7), max(atCount(), 12u)));
        score = lum * invSpp / pow(max(chosenGlobalPdf, minimumGlobalPdf), 0.65);
    }
    return direct;
}

vec3 atShadeChosen(AtLightSample chosen, float ratio, vec3 normal, vec3 geometricNormal, vec3 outgoing, LuminaSurface material,
    bool hasCompetitor, bool diffuseCompetes, uint tile, int count, int localCount, float invSpp, inout AtFeedback feedback,
    inout uint seed) {
    LUMINA_PROFILE_BEGIN(selectedShading);
    float score;
    vec3 direct = atShadeChosenScored(chosen, ratio, normal, geometricNormal, outgoing, material, hasCompetitor, diffuseCompetes,
        tile, count, localCount, invSpp, score);
    if (score > 0.0) atFeedbackAdd(feedback, chosen.light | AT_COHERENT, score, seed);
    LUMINA_PROFILE_END(11, selectedShading);
    return direct;
}

#endif
