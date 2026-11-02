#ifndef LUMINA_NEE_AT_GLSL
#define LUMINA_NEE_AT_GLSL

#include "nee_at_data.glsl"
#include "nee_at_visibility.glsl"
#ifdef LUMINA_TYNDALL_MEDIUM
#include "height_fog.glsl"
#endif

struct AtLightSample {
    uint light;
    vec3 direction; // sampled external light direction
    vec3 vertexDirection;
    float jacobian; // dOmega_vertex / dOmega_external
    float distance;
    float radianceOverPdf;
    bool localSource;
    float globalPdf;
    vec2 emitterBarycentric;
};

// Frame constant; the taker reads it from the workgroup cache instead of per sun candidate.
float atSunTargetDirect() {
    float sunElevation = asin(clamp(sunDirection.y, -1.0, 1.0));
    float sunOverlap = luminaSunHorizonOverlap(sunElevation, LUMINA_HORIZON_OFFSET, celestialParams.z);
    return sunOverlap > 0.0 ? max(celestialParams.x * sunOverlap, 1e-8) : 0.0;
}
#ifndef LUMINA_TAKER_SHARED_AT_CACHE
float atSunTarget() { return atSunTargetDirect(); }
#endif

AtLightSample atSampleLight(uint light, vec3 position, inout uint seed) {
    AtLightSample s;
    s.light = light;
    s.distance = traceParams.x;
    s.radianceOverPdf = 0.0;
    s.localSource = false;
    s.globalPdf = -1.0;
    s.emitterBarycentric = vec2(0.0);
    if (light == 0u) {
        s.direction = luminaSampleSunDirection(sunDirection.xyz, celestialParams.z, seed);
        // A constant positive disk target avoids evaluating its limb profile for every
        // candidate. The visible sample still evaluates the exact analytic radiance.
        s.radianceOverPdf = atSunTarget();
    } else if (light < AT_DISTANT) {
        uvec2 envLeaf = atEnvLeaf(light - 1u);
        uvec3 n = atNode(envLeaf.x);
        vec2 rnd = vec2(luminaNextFloat(seed), luminaNextFloat(seed));
        s.direction = atSquareToSphere((vec2(n.yz) + rnd) / float(n.x));
        s.radianceOverPdf = uintBitsToFloat(envLeaf.y) *
            (4.0 * AT_PI / float(n.x * n.x));
    } else {
        uint b = atHdr(27) / 4u + (light - AT_DISTANT) * 3u;
        vec4 p0 = atSamples[b], e1 = atSamples[b + 1u], e2 = atSamples[b + 2u];
        float r = sqrt(luminaNextFloat(seed));
        float u = r * (1.0 - luminaNextFloat(seed));
        float v = r - u;
        s.emitterBarycentric = vec2(u, v);
        vec3 point = p0.xyz + e1.xyz * u + e2.xyz * v;
        vec3 d = point - position;
        float distance2 = dot(d, d);
        float invDist = inversesqrt(max(distance2, 1e-20));
        s.distance = distance2 * invDist;
        s.direction = d * invDist;
        // Scaled normal points outward from the emitter. Check if receiver is in the front hemisphere.
        float cosTheta = -dot(vec3(p0.w, e1.w, e2.w), s.direction);
        if (cosTheta <= 0.0) {
            s.radianceOverPdf = 0.0;
        } else {
            s.radianceOverPdf = cosTheta * max(cameraOffset.w, 0.0) / max(distance2, 1e-20);
        }
    }
    s.vertexDirection = s.direction;
    s.jacobian = 1.0;
    return s;
}

// N points from water to air. No external lower hemisphere, grazing singularity or TIR connection.
bool atWaterDirection(vec3 externalDirection, vec3 n, float ior, out vec3 internal, out float jacobian) {
    internal = -refract(-externalDirection, n, 1.0 / ior);
    float ce = dot(n, externalDirection), ci = dot(n, internal);
    jacobian = ce > 0.0 && ci > 0.0 ? ce / (ior * ior * ci) : 0.0;
    return jacobian > 1e-8 && dot(internal, internal) > 1e-8;
}

// Glass-aware visibility; a distant light may also cross a water surface along its flat mapping.
// Underwater, atWaterExit starts along the flat-surface internal direction.
// ponytail: one horizontal water exit; nested media/sloped water need a multi-interface connector.
bool atTraceDistantConnection(vec3 origin, vec3 internal, float reach, float waterIor, uint light,
    inout vec3 externalDirection, out vec3 transmission, out float boundary, out int connectionRays, out bool inGlass) {
    boundary = reach;
    if (!(waterIor > 0.0)) return atVisibleThroughGlass(origin, light, externalDirection, reach, transmission, connectionRays, inGlass);
    connectionRays = 1;
    transmission = vec3(0.0);
    vec3 exitOrigin, water;
    if (!atWaterExit(origin, internal, reach, waterIor, 0.0, externalDirection, exitOrigin, boundary, water)) return false;
    vec3 outside;
    int externalRays;
    if (!atVisibleThroughGlass(exitOrigin, light, externalDirection, reach - boundary, outside, externalRays, inGlass)) return false;
    connectionRays = 1 + externalRays;
    transmission = outside * water * (waterIor * waterIor);
#ifdef LUMINA_TYNDALL_MEDIUM
    // Above the surface the BSDF continuation crosses height fog; the connection must too.
    if ((samplingInfo.z & 32) != 0) transmission *= luminaTyndallTransmittance(exitOrigin, externalDirection, reach - boundary, false);
#endif
    return true;
}

float atSampleSolidAnglePdf(AtLightSample s) {
    if (s.light == 0u) return atSunPdf() / s.jacobian;
    if (s.light < AT_DISTANT) {
        uvec3 n = atNode(atEnvLeaf(s.light - 1u).x);
        return float(n.x * n.x) / (4.0 * AT_PI * s.jacobian);
    }
    uint b = atTriangleBase(s.light);
    return atTrianglePdf(b, cross(atVec(b + 8u), atVec(b + 12u)), s.direction, s.distance * s.distance);
}

float atEndpointWeight(uint light, float solidAnglePdf, float bsdfPdf, uint tile, bool localAvailable) {
    if (!(bsdfPdf > 0.0) || light >= atCount() || !atEnabled()) return 1.0;
    float q = atSelectionSum(light, tile, localAvailable) * solidAnglePdf;
    return bsdfPdf / max(bsdfPdf + q, 1e-30); // RTXPT's balance heuristic, complementary to the light sample
}

// Candidate RIS at a vertex. `ratio` is the reservoir's sum over the chosen weight.
bool atChooseLight(vec3 position, vec3 normal, vec3 geometricNormal, vec3 outgoing, LuminaSurface material,
    uint tile, bool screenCoherent, float remaining, bool inMedium, bool water, float mediumIor,
    out AtLightSample chosen, out float ratio, inout uint seed) {
    chosen.light = AT_NONE;
    ratio = 0.0;
    if (!atEnabled() || luminaExactDelta(material)) return false;
    int count = clamp(lightParams.y, 1, 32);
    int localCount = atLocalCount(screenCoherent);
    int globalCount = count - localCount;
    float sum = 0.0, chosenWeight = 0.0;
#ifdef LUMINA_BSDF_GLSL
    LuminaBsdfVertex bsdfVertex = luminaPrepareBsdfVertex(material, normal, outgoing);
#endif
    LUMINA_PROFILE_BEGIN(candidates);
    for (int i = 0; i < count; ++i) {
        bool localSource = i >= globalCount;
        float sourcePdf;
        uint light;
        float candGlobalPdf = -1.0;
        if (localSource) light = atSampleLocal(tile, luminaNextFloat(seed), sourcePdf);
        else {
            uvec2 proxy = atSampleGlobalProxy(luminaNextFloat(seed));
            light = proxy.x;
            sourcePdf = float(proxy.y) / float(atHdr(7));
            candGlobalPdf = sourcePdf;
        }
        // An opaque receiver embedded in glass needs a different, single-interface mapping.
        if (!(sourcePdf > 0.0) || (inMedium && !water && light < AT_DISTANT)) continue;
        AtLightSample candidate = atSampleLight(light, position, seed);
        candidate.globalPdf = candGlobalPdf;
        if (inMedium && water && light < AT_DISTANT) {
            if (!atWaterDirection(candidate.direction, vec3(0, 1, 0), mediumIor,
                candidate.vertexDirection, candidate.jacobian)) continue;
            // The reservoir target uses radiance / q_vertex, not radiance / q_external.
            candidate.radianceOverPdf *= candidate.jacobian;
        }
        float geomDotL = dot(geometricNormal, candidate.vertexDirection);
        bool allowBacklight = !inMedium && material.transmissionWeight > 0.0 && dot(normal, candidate.vertexDirection) < 0.0;
        if (candidate.radianceOverPdf <= 0.0 || (geomDotL <= 0.0 && !allowBacklight)) continue;
        if (light < AT_DISTANT) candidate.distance = remaining;
        if (candidate.distance <= 0.0001 || candidate.distance > remaining + 0.002) continue;
        candidate.localSource = localSource;
#ifdef LUMINA_BSDF_GLSL
        float bsdfPdf = luminaBsdfPdfPrepared(bsdfVertex, normal, outgoing, candidate.vertexDirection);
#else
        float bsdfPdf = luminaBsdfPdf(material, normal, outgoing, candidate.vertexDirection);
#endif
        if (!(bsdfPdf > 0.0)) continue;
        float weight = candidate.radianceOverPdf * bsdfPdf / sourcePdf;
        if (isnan(weight) || isinf(weight) || !(weight > 0.0)) continue;
        sum += weight;
        if (luminaNextFloat(seed) < weight / sum) { chosen = candidate; chosenWeight = weight; }
    }
    LUMINA_PROFILE_END(10, candidates);
    ratio = sum / max(chosenWeight, 1e-30);
    return chosen.light != AT_NONE && chosenWeight > 0.0;
}

float atShadowDistance(AtLightSample chosen, float remaining) {
    return min(remaining, max(chosen.distance * 0.9985, chosen.distance - 0.005));
}

// Visibility of the chosen light, through glass and out of water.
bool atTraceChosen(vec3 origin, inout AtLightSample chosen, float remaining, bool inMedium, bool water, float mediumIor,
    out vec3 transmission, out int connectionRays, out bool inGlass) {
    connectionRays = 1;
    transmission = vec3(1.0);
    inGlass = false;
    bool local = chosen.light >= AT_DISTANT;
    float shadowDistance = atShadowDistance(chosen, remaining);
    if (local && inMedium) return atVisible(origin, chosen.direction, shadowDistance);
    // Block lights cross glass; underwater distant lights cross the surface along its flat mapping,
    // ripples only scale it. One call site keeps the glass walk inlined once.
    LUMINA_PROFILE_BEGIN(distantShadow);
    float boundary;
    bool visible = atTraceDistantConnection(origin, chosen.vertexDirection, local ? shadowDistance : remaining,
        inMedium && water && !local ? mediumIor : 0.0, chosen.light, chosen.direction, transmission,
        boundary, connectionRays, inGlass);
    if (!local) chosen.distance = boundary;
    LUMINA_PROFILE_END(13, distantShadow);
    return visible;
}

// The chosen light's contribution once it is visible.
vec3 atShadeChosen(AtLightSample chosen, float ratio, vec3 transmission, int connectionRays, bool inGlass,
    vec3 position, vec3 normal, vec3 geometricNormal, vec3 outgoing,
    LuminaSurface material, LuminaSurface continuationMaterial, int continuationRays,
    uint tile, bool screenCoherent, bool inMedium, bool water, vec3 mediumColor, vec3 throughput, float invSpp,
    inout AtFeedback feedback, inout uint seed) {
    LUMINA_PROFILE_BEGIN(selectedShading);
    int localCount = atLocalCount(screenCoherent);
    int globalCount = clamp(lightParams.y, 1, 32) - localCount;
    vec3 emitted;
    if (chosen.light >= AT_DISTANT)
        emitted = atEmitterRadiance(chosen.light, chosen.emitterBarycentric) * max(cameraOffset.w, 0.0) * transmission;
    else if (chosen.light > 0u) emitted = atSky(chosen.direction) * transmission;
    // The sun's horizon overlap matches the BSDF sky miss.
    else emitted = luminaSunDiskRadiance(chosen.direction, sunDirection.xyz,
        atSunTarget(), celestialParams.z) * luminaCachedCelestialTransmittance(false) * transmission;
    // RTXPT late WRS MIS: do the source lookup and BSDF evaluation only after visibility.
    // Candidate count is not a fabricated directional PDF.
    float chosenGlobalPdf = chosen.globalPdf >= 0.0 ? chosen.globalPdf : atGlobalPdf(chosen.light);
    float selectionSum = chosenGlobalPdf + (localCount > 0 ? atLocalPdf(tile, chosen.light) : 0.0);
    float sourceCount = float(chosen.localSource ? localCount : globalCount);
    float solidAnglePdf = atSampleSolidAnglePdf(chosen);
    float coefficient = ratio / max(sourceCount * selectionSum * solidAnglePdf, 1e-30);
    if (inMedium && (!water || chosen.light >= AT_DISTANT))
        emitted *= water ? luminaWaterBeerLambert(chosen.distance) : luminaBeerLambert(mediumColor, chosen.distance);
#ifdef LUMINA_TYNDALL_MEDIUM
    if ((samplingInfo.z & 32) != 0 && inMedium && water) {
        emitted *= exp(-luminaWaterTyndallDensity() * chosen.distance);
    } else if ((samplingInfo.z & 32) != 0 && !inMedium) {
        // Same air extinction the BSDF continuation applies over this distance (MIS partners must agree).
        vec3 origin = luminaOffsetRayOrigin(position, geometricNormal, chosen.vertexDirection);
        emitted *= luminaTyndallTransmittance(origin, chosen.direction, chosen.distance, false);
    }
#endif
    // The BSDF technique needs enough rays for every boundary and the environment escape.
    bool hasCompetitor = continuationRays >= connectionRays;
    float bsdfPdf = hasCompetitor && !inGlass ? luminaBsdfPdf(continuationMaterial, normal, outgoing, chosen.vertexDirection) : 0.0;
    float lightPdf = selectionSum * solidAnglePdf;
    // Underwater the BSDF technique never counts the sun (taker_gi_hw), so NEE takes full weight.
    float mis = inMedium && water && chosen.light == 0u ? 1.0 : lightPdf / max(lightPdf + bsdfPdf, 1e-30);
    vec3 f = luminaEvaluateBsdf(material, normal, outgoing, chosen.vertexDirection);
    // An emitter inside glass is BSDF-owned at full weight: NEE keeps only the lobes the continuation drops.
    if (inGlass && hasCompetitor) f = max(f - luminaEvaluateBsdf(continuationMaterial, normal, outgoing, chosen.vertexDirection), vec3(0.0));
    vec3 direct = emitted * f * abs(dot(normal, chosen.vertexDirection)) * coefficient * mis;
    // RTXPT InsertFeedbackFromNEE: favour globally improbable lights so small emitters stay in tile lists.
    float score = luminaLuminance(max(direct * throughput, vec3(0.0))) * invSpp /
        pow(max(chosenGlobalPdf, 1e-12), 0.65);
    atFeedbackAdd(feedback, chosen.light | (screenCoherent ? AT_COHERENT : 0u), score, seed);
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
    vec3 origin = luminaOffsetRayOrigin(position, geometricNormal, chosen.vertexDirection);
    vec3 transmission;
    int connectionRays;
    bool inGlass;
    LUMINA_PROFILE_SCOPE_BEGIN(shadow, TAKER_SCOPE_SHADOW);
    bool visible = atTraceChosen(origin, chosen, remaining, inMedium, water, mediumIor, transmission, connectionRays, inGlass);
    LUMINA_PROFILE_SCOPE_END(12, shadow, TAKER_SCOPE_SHADOW);
    if (!visible) return vec3(0.0);
    return atShadeChosen(chosen, ratio, transmission, connectionRays, inGlass, position, normal, geometricNormal, outgoing,
        material, continuationMaterial, continuationRays, tile, screenCoherent, inMedium, water, mediumColor,
        throughput, invSpp, feedback, seed);
}

#endif
