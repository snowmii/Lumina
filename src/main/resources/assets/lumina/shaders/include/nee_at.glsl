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
};

float atSunTargetDirect() {
    float sunElevation = asin(clamp(sunDirection.y, -1.0, 1.0));
    float sunOverlap = luminaSunHorizonOverlap(sunElevation, LUMINA_HORIZON_OFFSET, celestialParams.z);
    return sunOverlap > 0.0 ? max(celestialParams.x * sunOverlap, 1e-8) : 0.0;
}
#ifndef LUMINA_TAKER_SHARED_AT_CACHE
float atSunTarget() { return atSunTargetDirect(); }
#endif

float atSampleSolidAnglePdf(AtLightSample s) {
    if (s.light == 0u) return atSunPdf();
    if (s.light < AT_DISTANT) {
        uvec3 n = atNode(atEnvLeaf(s.light - 1u).x);
        return float(n.x * n.x) / (4.0 * AT_PI);
    }
    uint b = atHdr(27) / 4u + (s.light - AT_DISTANT) * 4u;
    vec3 e1 = atSamples[b + 2u].xyz;
    vec3 e2 = atSamples[b + 3u].xyz;
    float areaCos = -0.5 * dot(cross(e1, e2), s.direction);
    return areaCos > 0.0 ? (s.distance * s.distance) / max(areaCos, 1e-20) : 0.0;
}

float atEndpointWeight(uint light, float solidAnglePdf, float bsdfPdf, float continuationPdf, uint tile,
    bool localAvailable) {
    if (!(bsdfPdf > 0.0) || light >= atCount() || !atEnabled()) return 1.0;
    float q = atSelectionSum(light, tile, localAvailable) * solidAnglePdf;
    return bsdfPdf / max(continuationPdf + q, 1e-30);
}

bool atSampleCandidate(uint light, vec3 position, vec3 geometricNormal, bool backSide, float remaining, float maxDist2,
    float exposure, uint samplesBase, out AtLightSample candidate, inout uint seed) {
    candidate.light = light;
    candidate.distance = remaining;
    candidate.radianceOverPdf = 0.0;
    candidate.localSource = false;
    candidate.globalPdf = -1.0;
    candidate.emitterBarycentric = vec2(0.0);
    if (light < AT_DISTANT) {
        if (light == 0u) {
            float target = atSunTarget();
            if (!(target > 0.0)) return false;
            candidate.direction = luminaSampleSunDirection(sunDirection.xyz, celestialParams.z, seed);
            candidate.radianceOverPdf = target;
        } else {
            uvec2 envLeaf = atEnvLeaf(light - 1u);
            float envRadiance = uintBitsToFloat(envLeaf.y);
            if (!(envRadiance > 0.0)) return false;
            uvec3 n = atNode(envLeaf.x);
            vec2 rnd = vec2(luminaNextFloat(seed), luminaNextFloat(seed));
            candidate.direction = atSquareToSphere((vec2(n.yz) + rnd) / float(n.x));
            candidate.radianceOverPdf = envRadiance * (4.0 * AT_PI / float(n.x * n.x));
        }
        return (backSide || dot(geometricNormal, candidate.direction) > 0.0) && candidate.radianceOverPdf > 0.0;
    }
    if (!(exposure > 0.0)) return false;
    uint b = samplesBase + (light - AT_DISTANT) * 4u;
    vec3 p0 = atSamples[b].xyz;
    vec3 scaledNormal = atSamples[b + 1u].xyz;
    if (dot(scaledNormal, position - p0) <= 0.0) return false;
    vec3 e1 = atSamples[b + 2u].xyz, e2 = atSamples[b + 3u].xyz;
    float r = sqrt(luminaNextFloat(seed));
    float u = r * (1.0 - luminaNextFloat(seed));
    float v = r - u;
    vec3 d = (p0 - position) + e1 * u + e2 * v;
    float distance2 = dot(d, d);
    if (distance2 <= 1e-8 || distance2 > maxDist2 || (!backSide && dot(geometricNormal, d) <= 0.0)) return false;
    float negDotN = -dot(scaledNormal, d);
    if (negDotN <= 0.0) return false;
    float invDist = inversesqrt(distance2);
    candidate.distance = distance2 * invDist;
    candidate.direction = d * invDist;
    candidate.emitterBarycentric = vec2(u, v);
    candidate.radianceOverPdf = negDotN * invDist * exposure / distance2;
    return candidate.radianceOverPdf > 0.0;
}

bool atChooseLight(vec3 position, vec3 normal, vec3 geometricNormal, vec3 outgoing, LuminaSurface material,
    uint tile, float remaining, out AtLightSample chosen, out float ratio, inout uint seed) {
    chosen.light = AT_NONE;
    chosen.direction = vec3(0.0);
    chosen.distance = 0.0;
    chosen.radianceOverPdf = 0.0;
    chosen.localSource = false;
    chosen.globalPdf = -1.0;
    chosen.emitterBarycentric = vec2(0.0);
    ratio = 0.0;
    float maxDist = remaining + 0.002;
    if (!atEnabled() || luminaExactDelta(material) || remaining <= 0.0001) return false;
    LuminaBsdfVertex bsdfVertex = luminaPrepareBsdfVertex(material, normal, outgoing);
    if (bsdfVertex.pDiffuse <= 0.0 && bsdfVertex.specPdfScale <= 0.0) return false;
    int count = clamp(lightParams.y, 1, 32);
    int localCount = atLocalCount(true);
    int globalCount = count - localCount;
    float sum = 0.0, chosenWeight = 0.0;
    float maxDist2 = maxDist * maxDist;
    float exposure = max(cameraOffset.w, 0.0);
    uint samplesBase = atHdr(27) / 4u;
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
        if (!(sourcePdf > 0.0) || light >= atCount()) continue;
        AtLightSample candidate;
        if (!atSampleCandidate(light, position, geometricNormal, bsdfVertex.tTrans > 0.0, remaining, maxDist2, exposure, samplesBase,
            candidate, seed)) continue;
        float scatteringPdf = luminaBsdfPdfPrepared(bsdfVertex, normal, outgoing, candidate.direction);
        if (!(scatteringPdf > 0.0)) continue;
        float weight = candidate.radianceOverPdf * scatteringPdf / sourcePdf;
        if (isnan(weight) || isinf(weight) || !(weight > 0.0)) continue;
        sum += weight;
        if (luminaNextFloat(seed) < weight / sum) {
            candidate.localSource = localSource;
            candidate.globalPdf = sourcePdf;
            chosen = candidate;
            chosenWeight = weight;
        }
    }
    LUMINA_PROFILE_END(10, candidates);
    ratio = sum / max(chosenWeight, 1e-30);
    return chosen.light != AT_NONE && chosenWeight > 0.0;
}

float atShadowDistance(AtLightSample chosen, float remaining) {
    if (chosen.light < AT_DISTANT) return remaining;
    return min(remaining, max(chosen.distance * 0.9985, chosen.distance - 0.005));
}

vec3 atChosenEmitted(AtLightSample chosen) {
    if (chosen.light >= AT_DISTANT)
        return atEmitterRadiance(chosen.light, chosen.emitterBarycentric) * max(cameraOffset.w, 0.0);
    if (chosen.light > 0u) return atSky(chosen.direction);
    return luminaSunDiskRadiance(chosen.direction, sunDirection.xyz,
        atSunTarget(), celestialParams.z) * luminaCachedCelestialTransmittance(false);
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

float atDiffuseLobePdf(LuminaSurface material, vec3 normal, vec3 outgoing, vec3 incoming) {
    float nDotL = dot(normal, incoming);
    float tTrans = 0.5 * clamp(material.transmissionWeight, 0.0, 1.0);
    float lobe = nDotL >= 0.0 ? 1.0 - tTrans : tTrans;
    return luminaDiffuseSpecularMix(material, dot(normal, outgoing)) * lobe * abs(nDotL) * (1.0 / LUMINA_BSDF_PI);
}

vec3 atShadeChosen(AtLightSample chosen, float ratio, vec3 normal, vec3 outgoing, LuminaSurface material,
    bool hasCompetitor, bool diffuseCompetes, uint tile, float invSpp, inout AtFeedback feedback, inout uint seed) {
    LUMINA_PROFILE_BEGIN(selectedShading);
    vec3 emitted = atChosenEmitted(chosen);
    float bsdfPdf;
    vec3 f = luminaEvaluateBsdfAndPdf(material, normal, outgoing, chosen.direction, bsdfPdf);
    vec3 scattering = f * abs(dot(normal, chosen.direction));
    if (emitted == vec3(0.0) || scattering == vec3(0.0)) {
        LUMINA_PROFILE_END(11, selectedShading);
        return vec3(0.0);
    }
    int localCount = atLocalCount(true);
    float chosenGlobalPdf, selectionSum;
    atChosenPdfs(chosen, tile, localCount, chosenGlobalPdf, selectionSum);
    float lightPdf = selectionSum * atSampleSolidAnglePdf(chosen);
    float sourceCount = float(chosen.localSource ? localCount : clamp(lightParams.y, 1, 32) - localCount);
    float coefficient = ratio / max(sourceCount * lightPdf, 1e-30);
    float competitorPdf = hasCompetitor ? bsdfPdf : 0.0;
    if (hasCompetitor && !diffuseCompetes) {
        competitorPdf = max(bsdfPdf - atDiffuseLobePdf(material, normal, outgoing, chosen.direction), 0.0);
    }
    float mis = lightPdf / max(lightPdf + competitorPdf, 1e-30);
    vec3 direct = emitted * scattering * coefficient * mis;
    float lum = luminaLuminance(max(direct, vec3(0.0)));
    if (lum > 0.0) {
        float minimumGlobalPdf = 1.0 / float(max(atHdr(7), max(atCount(), 12u)));
        float score = lum * invSpp / pow(max(chosenGlobalPdf, minimumGlobalPdf), 0.65);
        atFeedbackAdd(feedback, chosen.light | AT_COHERENT, score, seed);
    }
    LUMINA_PROFILE_END(11, selectedShading);
    return direct;
}

#endif
