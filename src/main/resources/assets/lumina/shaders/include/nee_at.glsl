#ifndef LUMINA_NEE_AT_GLSL
#define LUMINA_NEE_AT_GLSL

#include "nee_at_data.glsl"
#include "nee_at_visibility.glsl"

bool atVolumeVertex(LuminaSurface material) {
#ifdef LUMINA_TYNDALL_MEDIUM
    return material.ior < 0.0;
#else
    return false;
#endif
}

vec3 atShadowOrigin(vec3 position, vec3 geometricNormal, vec3 direction, LuminaSurface material) {
    return atVolumeVertex(material) ? position : luminaOffsetRayOrigin(position, geometricNormal, direction);
}

struct AtLightSample {
    uint light;
    vec3 direction;
    vec3 vertexDirection;
    float jacobian;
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

bool atWaterDirection(vec3 externalDirection, vec3 n, float ior, out vec3 internal, out float jacobian) {
    internal = -refract(-externalDirection, n, 1.0 / ior);
    float ce = dot(n, externalDirection), ci = dot(n, internal);
    jacobian = ce > 0.0 && ci > 0.0 ? ce / (ior * ior * ci) : 0.0;
    return jacobian > 1e-8 && dot(internal, internal) > 1e-8;
}

bool atTraceDistantConnection(vec3 origin, vec3 internal, float reach, float remaining, float waterIor, uint light,
    inout vec3 externalDirection, out vec3 transmission, out float boundary, out int connectionRays, out bool inGlass) {
    boundary = reach;
    if (!(waterIor > 0.0)) return atVisibleThroughGlass(origin, light, externalDirection, reach, remaining, transmission, connectionRays, inGlass);
    connectionRays = 1;
    transmission = vec3(0.0);
    vec3 exitOrigin, water;
    if (!atWaterExit(origin, internal, reach, waterIor, 0.0, externalDirection, exitOrigin, boundary, water)) return false;
    vec3 outside;
    int externalRays;
    if (!atVisibleThroughGlass(exitOrigin, light, externalDirection, reach - boundary, remaining - boundary, outside, externalRays, inGlass)) return false;
    connectionRays = 1 + externalRays;
    transmission = outside * water * (waterIor * waterIor) * atWaterScatterTransmission(boundary);
    return true;
}

float atSampleSolidAnglePdf(AtLightSample s) {
    if (s.light == 0u) return atSunPdf() / s.jacobian;
    if (s.light < AT_DISTANT) {
        uvec3 n = atNode(atEnvLeaf(s.light - 1u).x);
        return float(n.x * n.x) / (4.0 * AT_PI * s.jacobian);
    }
    uint b = atHdr(27) / 4u + (s.light - AT_DISTANT) * 3u;
    vec3 e1 = atSamples[b + 1u].xyz;
    vec3 e2 = atSamples[b + 2u].xyz;
    float areaCos = -0.5 * dot(cross(e1, e2), s.direction);
    return areaCos > 0.0 ? (s.distance * s.distance) / max(areaCos, 1e-20) : 0.0;
}

float atEndpointWeight(uint light, float solidAnglePdf, float bsdfPdf, uint tile, bool localAvailable) {
    if (!(bsdfPdf > 0.0) || light >= atCount() || !atEnabled()) return 1.0;
    float q = atSelectionSum(light, tile, localAvailable) * solidAnglePdf;
    return bsdfPdf / max(bsdfPdf + q, 1e-30);
}

bool atSampleCandidate(uint light, vec3 position, vec3 normal, vec3 geometricNormal,
    bool volume, bool canBacklight, bool allowDistant, bool water, bool inMedium, float mediumIor,
    float remaining, float maxDist2, float exposure, uint samplesBase, out AtLightSample candidate, inout uint seed) {
    candidate.light = light;
    candidate.distance = remaining;
    candidate.radianceOverPdf = 0.0;
    candidate.localSource = false;
    candidate.globalPdf = -1.0;
    candidate.emitterBarycentric = vec2(0.0);
    if (light < AT_DISTANT) {
        if (!allowDistant) return false;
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
        candidate.vertexDirection = candidate.direction;
        candidate.jacobian = 1.0;
        if (inMedium && water) {
            if (!atWaterDirection(candidate.direction, vec3(0, 1, 0), mediumIor,
                candidate.vertexDirection, candidate.jacobian)) return false;
            candidate.radianceOverPdf *= candidate.jacobian;
        }
        if (!volume && dot(geometricNormal, candidate.vertexDirection) <= 0.0 &&
            (!canBacklight || dot(normal, candidate.vertexDirection) >= 0.0)) return false;
        return candidate.radianceOverPdf > 0.0;
    }
    if (!(exposure > 0.0)) return false;
    uint b = samplesBase + (light - AT_DISTANT) * 3u;
    vec4 p0 = atSamples[b], e1 = atSamples[b + 1u], e2 = atSamples[b + 2u];
    vec3 scaledNormal = vec3(p0.w, e1.w, e2.w);
    if (dot(scaledNormal, position - p0.xyz) <= 0.0) return false;
    float r = sqrt(luminaNextFloat(seed));
    float u = r * (1.0 - luminaNextFloat(seed));
    float v = r - u;
    vec3 d = (p0.xyz - position) + e1.xyz * u + e2.xyz * v;
    float distance2 = dot(d, d);
    if (distance2 <= 1e-8 || distance2 > maxDist2) return false;
    if (!volume && dot(geometricNormal, d) <= 0.0 && (!canBacklight || dot(normal, d) >= 0.0)) return false;
    float negDotN = -dot(scaledNormal, d);
    if (negDotN <= 0.0) return false;
    float invDist = inversesqrt(distance2);
    candidate.distance = distance2 * invDist;
    candidate.direction = d * invDist;
    candidate.vertexDirection = candidate.direction;
    candidate.jacobian = 1.0;
    candidate.emitterBarycentric = vec2(u, v);
    candidate.radianceOverPdf = negDotN * invDist * exposure / distance2;
    return candidate.radianceOverPdf > 0.0;
}

bool atChooseLight(vec3 position, vec3 normal, vec3 geometricNormal, vec3 outgoing, LuminaSurface material,
    uint tile, bool screenCoherent, float remaining, bool inMedium, bool water, float mediumIor,
    out AtLightSample chosen, out float ratio, inout uint seed) {
    AtLightSample best;
    best.light = AT_NONE;
    best.direction = vec3(0.0);
    best.vertexDirection = vec3(0.0);
    best.jacobian = 1.0;
    best.distance = 0.0;
    best.radianceOverPdf = 0.0;
    best.localSource = false;
    best.globalPdf = -1.0;
    best.emitterBarycentric = vec2(0.0);
    chosen = best;
    ratio = 0.0;
    bool volume = atVolumeVertex(material);
    float maxDist = remaining + 0.002;
    if (!atEnabled() || (!volume && luminaExactDelta(material)) || maxDist <= 0.0001) return false;
    int count = clamp(lightParams.y, 1, 32);
    int localCount = atLocalCount(screenCoherent);
    int globalCount = count - localCount;
    float sum = 0.0, chosenWeight = 0.0;
#ifdef LUMINA_BSDF_GLSL
    LuminaBsdfVertex bsdfVertex;
    if (!volume) {
        bsdfVertex = luminaPrepareBsdfVertex(material, normal, outgoing);
        if (bsdfVertex.pDiffuse <= 0.0 && bsdfVertex.specPdfScale <= 0.0) return false;
    }
#endif
    bool canBacklight = !inMedium && material.transmissionWeight > 0.0;
    bool allowDistant = remaining > 0.0001 && (!inMedium || water);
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
        if (!(sourcePdf > 0.0)) continue;
        AtLightSample candidate;
        if (!atSampleCandidate(light, position, normal, geometricNormal, volume, canBacklight, allowDistant,
            water, inMedium, mediumIor, remaining, maxDist2, exposure, samplesBase, candidate, seed)) continue;
        float scatteringPdf;
#ifdef LUMINA_TYNDALL_MEDIUM
        if (volume) scatteringPdf = luminaTyndallPhase(dot(-outgoing, candidate.vertexDirection), water);
        else
#endif
#ifdef LUMINA_BSDF_GLSL
        scatteringPdf = luminaBsdfPdfPrepared(bsdfVertex, normal, outgoing, candidate.vertexDirection);
#else
        scatteringPdf = luminaBsdfPdf(material, normal, outgoing, candidate.vertexDirection);
#endif
        if (!(scatteringPdf > 0.0)) continue;
        float weight = candidate.radianceOverPdf * scatteringPdf / sourcePdf;
        if (isnan(weight) || isinf(weight) || !(weight > 0.0)) continue;
        sum += weight;
        if (luminaNextFloat(seed) < weight / sum) {
            candidate.localSource = localSource;
            candidate.globalPdf = sourcePdf;
            best = candidate;
            chosenWeight = weight;
        }
    }
    LUMINA_PROFILE_END(10, candidates);
    chosen = best;
    ratio = sum / max(chosenWeight, 1e-30);
    return chosen.light != AT_NONE && chosenWeight > 0.0;
}

float atShadowDistance(AtLightSample chosen, float remaining) {
    return min(remaining, max(chosen.distance * 0.9985, chosen.distance - 0.005));
}

bool atTraceChosen(vec3 origin, inout AtLightSample chosen, float remaining, bool inMedium, bool water, float mediumIor,
    out vec3 transmission, out int connectionRays, out bool inGlass) {
    connectionRays = 1;
    transmission = vec3(1.0);
    inGlass = false;
    bool local = chosen.light >= AT_DISTANT;
    float shadowDistance = atShadowDistance(chosen, remaining);
    if (local && inMedium) {
        if (water) transmission = atMediumTransmission(chosen.distance, remaining, true);
        return atVisible(origin, chosen.direction, shadowDistance);
    }
    LUMINA_PROFILE_BEGIN(distantShadow);
    float boundary;
    bool visible = atTraceDistantConnection(origin, chosen.vertexDirection, local ? shadowDistance : remaining, remaining,
        inMedium && water && !local ? mediumIor : 0.0, chosen.light, chosen.direction, transmission,
        boundary, connectionRays, inGlass);
    if (!local) chosen.distance = boundary;
    LUMINA_PROFILE_END(13, distantShadow);
    return visible;
}

vec3 atChosenEmitted(AtLightSample chosen, vec3 transmission) {
    if (chosen.light >= AT_DISTANT)
        return atEmitterRadiance(chosen.light, chosen.emitterBarycentric) * max(cameraOffset.w, 0.0) * transmission;
    if (chosen.light > 0u) return atSky(chosen.direction) * transmission;
    return luminaSunDiskRadiance(chosen.direction, sunDirection.xyz,
        atSunTarget(), celestialParams.z) * luminaCachedCelestialTransmittance(false) * transmission;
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

float atChosenSelectionPdf(AtLightSample chosen, uint tile, int localCount) {
    float globalPdf, selectionSum;
    atChosenPdfs(chosen, tile, localCount, globalPdf, selectionSum);
    return selectionSum;
}

float atChosenCoefficientFromPdf(AtLightSample chosen, float ratio, int localCount, float lightPdf) {
    float sourceCount = float(chosen.localSource ? localCount : clamp(lightParams.y, 1, 32) - localCount);
    return ratio / max(sourceCount * lightPdf, 1e-30);
}

float atChosenCoefficient(AtLightSample chosen, float ratio, uint tile, bool screenCoherent) {
    int localCount = atLocalCount(screenCoherent);
    float globalPdf, selectionSum;
    atChosenPdfs(chosen, tile, localCount, globalPdf, selectionSum);
    return atChosenCoefficientFromPdf(chosen, ratio, localCount, selectionSum * atSampleSolidAnglePdf(chosen));
}

vec3 atShadeChosen(AtLightSample chosen, float ratio, vec3 transmission, int connectionRays, bool inGlass,
    vec3 normal, vec3 outgoing,
    LuminaSurface material, LuminaSurface continuationMaterial, int continuationRays,
    uint tile, bool screenCoherent, bool inMedium, bool water, vec3 mediumColor, vec3 throughput, float invSpp,
    inout AtFeedback feedback, inout uint seed) {
    LUMINA_PROFILE_BEGIN(selectedShading);
    vec3 emitted = atChosenEmitted(chosen, transmission);
    if (inMedium && !water) emitted *= luminaBeerLambert(mediumColor, chosen.distance);
    if (emitted == vec3(0.0)) {
        LUMINA_PROFILE_END(11, selectedShading);
        return vec3(0.0);
    }
    bool hasCompetitor = continuationRays >= connectionRays;
    float scatteringPdf = 0.0;
    vec3 scattering;
#ifdef LUMINA_TYNDALL_MEDIUM
    if (atVolumeVertex(material)) {
        float phase = luminaTyndallPhase(dot(-outgoing, chosen.vertexDirection), water);
        scatteringPdf = hasCompetitor && !inGlass ? phase : 0.0;
        scattering = vec3(inGlass && hasCompetitor ? 0.0 : phase);
    } else
#endif
    {
        if (hasCompetitor && !inGlass)
            scatteringPdf = luminaBsdfPdf(continuationMaterial, normal, outgoing, chosen.vertexDirection);
        vec3 f = luminaEvaluateBsdf(material, normal, outgoing, chosen.vertexDirection);
        if (inGlass && hasCompetitor)
            f = max(f - luminaEvaluateBsdf(continuationMaterial, normal, outgoing, chosen.vertexDirection), vec3(0.0));
        scattering = f * abs(dot(normal, chosen.vertexDirection));
    }
    if (scattering == vec3(0.0)) {
        LUMINA_PROFILE_END(11, selectedShading);
        return vec3(0.0);
    }
    int localCount = atLocalCount(screenCoherent);
    float chosenGlobalPdf, selectionSum;
    atChosenPdfs(chosen, tile, localCount, chosenGlobalPdf, selectionSum);
    float solidAnglePdf = atSampleSolidAnglePdf(chosen);
    float lightPdf = selectionSum * solidAnglePdf;
    float coefficient = atChosenCoefficientFromPdf(chosen, ratio, localCount, lightPdf);
    float mis = inMedium && water && chosen.light == 0u ? 1.0 : lightPdf / max(lightPdf + scatteringPdf, 1e-30);
    vec3 direct = emitted * scattering * coefficient * mis;
    float lum = luminaLuminance(max(direct * throughput, vec3(0.0)));
    if (lum > 0.0) {
        float score = lum * invSpp / pow(max(chosenGlobalPdf, 1e-12), 0.65);
        atFeedbackAdd(feedback, chosen.light | (screenCoherent ? AT_COHERENT : 0u), score, seed);
    }
    LUMINA_PROFILE_END(11, selectedShading);
    return direct;
}

vec3 atDirect(vec3 position, vec3 normal, vec3 geometricNormal, vec3 outgoing,
    LuminaSurface material, LuminaSurface continuationMaterial, int continuationRays,
    uint tile, bool screenCoherent, float remaining, bool inMedium, bool water, float mediumIor, vec3 mediumColor, vec3 throughput, float invSpp,
    inout AtFeedback feedback, inout uint seed) {
    AtLightSample chosen;
    float ratio;
    if (!atChooseLight(position, normal, geometricNormal, outgoing, material, tile, screenCoherent, remaining,
        inMedium, water, mediumIor, chosen, ratio, seed)) return vec3(0.0);
    vec3 origin = atShadowOrigin(position, geometricNormal, chosen.vertexDirection, material);
    vec3 transmission;
    int connectionRays;
    bool inGlass;
    LUMINA_PROFILE_SCOPE_BEGIN(shadow, TAKER_SCOPE_SHADOW);
    bool visible = atTraceChosen(origin, chosen, remaining, inMedium, water, mediumIor, transmission, connectionRays, inGlass);
    LUMINA_PROFILE_SCOPE_END(12, shadow, TAKER_SCOPE_SHADOW);
    if (!visible) return vec3(0.0);
    return atShadeChosen(chosen, ratio, transmission, connectionRays, inGlass, normal, outgoing,
        material, continuationMaterial, continuationRays, tile, screenCoherent, inMedium, water, mediumColor,
        throughput, invSpp, feedback, seed);
}

#endif
