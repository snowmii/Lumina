// Experimental surface NEE / RIS. Included after the shared learned-light helpers and result type.
// See docs/rtxpt-light-sampling-audit.md for estimator, MIS and proxy limitations.

// One outward face per axis can face an exterior receiver. Weight by area times cosine at its centre;
// sample uniformly on the chosen face. Flat bounds still have the two possible orientations of a quad.
vec3 luminaLightFaceWeights(LuminaBlockLight l, vec3 x, out vec3 lo, out vec3 hi, out vec3 side) {
    vec3 cell = vec3(l.cell - sceneData.xyz * 16);
    lo = cell + l.boundsMin;
    hi = cell + l.boundsMax;
    side = vec3(0.0);
    vec3 extent = hi - lo;
    vec3 area = extent.yzx * extent.zxy;
    vec3 weights = vec3(0.0);
    for (int axis = 0; axis < 3; ++axis) {
        side[axis] = x[axis] < lo[axis] ? -1.0 : (x[axis] > hi[axis] ? 1.0 : 0.0);
        vec3 centre = (lo + hi) * 0.5;
        centre[axis] = side[axis] < 0.0 ? lo[axis] : hi[axis];
        vec3 d = x - centre;
        weights[axis] = area[axis] * max(side[axis] * d[axis], 0.0) / max(length(d), 1.0e-12);
    }
    return weights;
}

float luminaSampleLightSurface(LuminaBlockLight l, vec3 x, inout uint seed, out vec3 point) {
    vec3 lo, hi, side;
    vec3 weights = luminaLightFaceWeights(l, x, lo, hi, side);
    float total = weights.x + weights.y + weights.z;
    point = x;
    if (!(total > 0.0)) return 0.0;
    float u = luminaNextFloat(seed) * total;
    int axis = u < weights.x ? 0 : (u < weights.x + weights.y ? 1 : 2);
    int a = (axis + 1) % 3, b = (axis + 2) % 3;
    point = lo;
    point[axis] = side[axis] < 0.0 ? lo[axis] : hi[axis];
    point[a] = mix(lo[a], hi[a], luminaNextFloat(seed));
    point[b] = mix(lo[b], hi[b], luminaNextFloat(seed));
    vec3 d = point - x;
    float dist2 = dot(d, d);
    float cosEmitter = -side[axis] * d[axis] / max(sqrt(dist2), 1.0e-12);
    float area = (hi[a] - lo[a]) * (hi[b] - lo[b]);
    return cosEmitter > 0.0 && area > 0.0 ? (weights[axis] / total) * dist2 / (area * cosEmitter) : 0.0;
}

// Matching solid-angle proposal for a BSDF direction: intersect the same visible box faces.
float luminaLightSurfacePdf(LuminaBlockLight l, vec3 x, vec3 direction) {
    vec3 lo, hi, side;
    vec3 weights = luminaLightFaceWeights(l, x, lo, hi, side);
    float total = weights.x + weights.y + weights.z;
    if (!(total > 0.0)) return 0.0;
    for (int axis = 0; axis < 3; ++axis) {
        float cosEmitter = -side[axis] * direction[axis];
        if (!(weights[axis] > 0.0) || !(cosEmitter > 0.0)) continue;
        float plane = side[axis] < 0.0 ? lo[axis] : hi[axis];
        float t = (plane - x[axis]) / direction[axis];
        vec3 point = x + t * direction;
        int a = (axis + 1) % 3, b = (axis + 2) % 3;
        if (!(t > 0.0) || point[a] < lo[a] || point[a] > hi[a] || point[b] < lo[b] || point[b] > hi[b]) continue;
        float area = (hi[a] - lo[a]) * (hi[b] - lo[b]);
        return (weights[axis] / total) * t * t / (area * cosEmitter);
    }
    return 0.0;
}

// A filtered representative footprint, not per-texel emission. Capture retains the largest emissive
// triangle's UV rectangle, tint and encoded level (including small-emitter compensation).
vec3 luminaLightEmissionProxy(uint light, float blockLightIntensity) {
    uint base = lightWords[LL_HDR_PROXIES] + light * 6u;
    vec2 uv = vec2(uintBitsToFloat(lightWords[base]), uintBitsToFloat(lightWords[base + 1u]));
    vec2 extent = vec2(uintBitsToFloat(lightWords[base + 2u]), uintBitsToFloat(lightWords[base + 3u]));
    vec2 footprint = extent * vec2(textureSize(blockAtlas, 0));
    float lod = max(log2(max(max(footprint.x, footprint.y), 1.0)) - 1.0, 0.0);
    vec4 texel = textureLod(blockAtlas, uv, lod);
    vec3 tint = unpackUnorm4x8(lightWords[base + 5u]).rgb;
    float encoded = uintBitsToFloat(lightWords[base + 4u]);
    float emission = encoded >= 0.0 ? encoded : textureLod(luminaMaterialAtlas, vec3(uv, 2.0), lod).g;
    return luminaSrgbToLinear(clamp(texel.rgb * tint, vec3(0.0), vec3(1.0)))
        * emission * blockLightIntensity * LUMINA_BLOCK_LIGHT_SCALE;
}

struct LuminaLightCandidate {
    uint light;
    vec3 direction;
    vec3 point;
    vec3 bsdfCos;
    vec3 emission;
    float selectPdf;
    float directionPdf;
    float traceTo;
    float boxExit;
    float risWeight;
};

LuminaLightNee luminaCandidateLightNee(int entry, float beta, vec3 position, vec3 shadingNormal,
    vec3 geometricNormal, vec3 outgoing, LuminaSurface material, bool inMedium, bool mediumIsWater,
    vec3 mediumColor, float maxDistance, float coneWidth, float coneSpread, float bsdfSampleCount,
    float neeChoice, float blockLightIntensity, inout uint seed) {
    LuminaLightNee result;
    result.radiance = vec3(0.0);
    result.light = LL_NO_LIGHT;
    result.score = 0.0;
    bool surface = luminaSurfaceNee();
    bool sharedPick = luminaPickTileShift() != 0u;
    uint pickSeed = sharedPick ? llPickSeed : seed;
    int count = luminaNeeCandidates();
    float weightSum = 0.0;
    LuminaLightCandidate winner;
    for (int candidateIndex = 0; candidateIndex < count; ++candidateIndex) {
        if (!sharedPick) pickSeed = seed;
        LuminaLightCandidate c;
        c.light = luminaNextFloat(pickSeed) < beta
            ? luminaListSample(entry, luminaNextFloat(pickSeed)) : luminaGlobalLightSample(luminaNextFloat(pickSeed));
        if (!sharedPick) seed = pickSeed;
        bool sun = c.light == LL_SUN_LIGHT;
        if (!sun && c.light >= lightWords[LL_HDR_LIGHT_COUNT]) continue;
        c.selectPdf = luminaLightSelectPdf(entry, beta, c.light);
        if (!(c.selectPdf > 0.0)) continue;
        c.traceTo = maxDistance;
        c.boxExit = 0.0;
        c.point = position;
        if (sun) {
            if (!luminaSunActive()) continue;
            float radius = celestialParams.z > 1.0e-5 ? celestialParams.z : 0.00465;
            c.direction = luminaSampleSunDirection(normalize(sunDirection.xyz), radius, seed);
            c.directionPdf = luminaSunPdfSolidAngle(c.direction);
            c.emission = luminaSunDiskRadiance(c.direction, sunDirection.xyz, celestialParams.x, radius);
        } else {
            LuminaBlockLight l = luminaLoadBlockLight(c.light);
            if (!(l.level > 0.0)) continue;
            if (surface) {
                c.directionPdf = luminaSampleLightSurface(l, position, seed, c.point);
                vec3 d = c.point - position;
                float distanceToPoint = length(d);
                if (!(c.directionPdf > 0.0) || !(distanceToPoint > 1.0e-4)) continue;
                c.direction = d / distanceToPoint;
                vec3 origin = luminaOffsetRayOrigin(position, geometricNormal, c.direction);
                vec3 cell = vec3(l.cell - sceneData.xyz * 16);
                vec3 t0 = (cell + l.boundsMin - LL_BOUNDS_MARGIN - origin) / c.direction;
                vec3 t1 = (cell + l.boundsMax + LL_BOUNDS_MARGIN - origin) / c.direction;
                vec3 far = max(t0, t1);
                c.boxExit = min(min(far.x, far.y), min(far.z, maxDistance));
                if (!(c.boxExit > 0.0)) continue;
                // The box is only a direction proposal. A single nearest-material query from the
                // receiver checks blockers AND evaluates actual geometry/texels inside its bounds.
                c.traceTo = 0.0;
            } else {
                vec3 axis;
                float oneMinusCos;
                luminaLightCone(l, position, axis, oneMinusCos);
                c.direction = luminaSampleLightCone(axis, oneMinusCos, seed);
                c.directionPdf = luminaLightConePdf(axis, oneMinusCos, c.direction);
                vec3 origin = luminaOffsetRayOrigin(position, geometricNormal, c.direction);
                vec3 cell = vec3(l.cell - sceneData.xyz * 16);
                vec3 t0 = (cell + l.boundsMin - LL_BOUNDS_MARGIN - origin) / c.direction;
                vec3 t1 = (cell + l.boundsMax + LL_BOUNDS_MARGIN - origin) / c.direction;
                vec3 near = min(t0, t1), far = max(t0, t1);
                float enter = max(max(near.x, near.y), max(near.z, 0.0));
                c.boxExit = min(min(far.x, far.y), min(far.z, maxDistance));
                if (!(c.boxExit > enter)) continue;
                c.traceTo = max(enter - LL_BOUNDS_MARGIN, 0.0);
            }
            c.emission = luminaLightEmissionProxy(c.light, blockLightIntensity);
        }
        float cosine = dot(shadingNormal, c.direction);
        if (!(c.directionPdf > 0.0) || cosine <= 1.0e-8 || dot(geometricNormal, c.direction) <= 1.0e-4) continue;
        vec3 bsdf = luminaEvaluateBsdf(material, shadingNormal, outgoing, c.direction);
        if (!luminaFinite(bsdf) || dot(bsdf, bsdf) <= 1.0e-16) continue;
        c.bsdfCos = bsdf * cosine;
        // t_area = luminance(Le*f*cosReceiver) * cosEmitter/dist^2. Dividing by
        // q_area = select * p(face)/area equals this solid-angle expression (sun uses angular measure).
        // Both block proposals use a positive proxy only for resampling: a dark filtered footprint
        // must not remove support for a bright actual texel. Final emission always comes from the hit.
        vec3 targetEmission = sun ? c.emission : max(c.emission, vec3(1.0e-6));
        c.risWeight = luminaLuminance(c.bsdfCos * targetEmission) / (c.selectPdf * c.directionPdf);
        if (!(c.risWeight > 0.0) || isnan(c.risWeight) || isinf(c.risWeight)) continue;
        weightSum += c.risWeight;
        float replace = luminaNextFloat(seed);
        if (weightSum == c.risWeight || replace * weightSum < c.risWeight) winner = c;
    }
    if (!(weightSum > 0.0)) return result;
    result.light = winner.light;
    bool sun = winner.light == LL_SUN_LIGHT;
    if ((uint(lightParams.x) & LL_DEBUG_NO_NEE_TRACE) != 0u && !sun) return result;
    vec3 origin = luminaOffsetRayOrigin(position, geometricNormal, winner.direction);
    float traceTo = winner.traceTo;
    vec3 transmission = vec3(1.0);
    if (traceTo > 0.0 && !luminaTraceVisibility(origin, winner.direction, traceTo, !sun, transmission)) return result;
    vec3 emitted = winner.emission;
    float segmentDistance = winner.traceTo;
    if (!sun) {
        LuminaBounceHit hit;
        if (!luminaRayQueryNearestMaterial(origin + winner.direction * traceTo, winner.direction,
            winner.boxExit - traceTo + LL_BOUNDS_MARGIN, coneWidth + traceTo * coneSpread, coneSpread, hit)) return result;
        hit.distance += traceTo;
        if (hit.translucentLayer) luminaResolveDielectricContact(winner.direction,
            coneWidth + hit.distance * coneSpread, coneSpread, hit);
        LuminaBlockLight l = luminaLoadBlockLight(winner.light);
        if (!(maxDistance - hit.distance > 1.0e-4) || luminaHitCell(hit) != l.cell) return result;
        emitted = evaluateHitEmission(hit, winner.direction, blockLightIntensity);
        segmentDistance = hit.distance;
    }
    if (sun) emitted *= transmission;
    else if (inMedium) emitted *= mediumIsWater ? luminaWaterBeerLambert(segmentDistance)
        : luminaBeerLambert(mediumColor, segmentDistance);
    if (dot(emitted, emitted) <= 1.0e-12) return result;
    vec3 unweighted = winner.bsdfCos * emitted / winner.directionPdf;
    float q = neeChoice * winner.selectPdf * winner.directionPdf;
    // Apply the original proposal's complementary MIS partition inside the RIS integrand.
    // No guessed reservoir marginal PDF, and no N multiplier in the BSDF competitor.
    float mis = luminaPowerHeuristic(q,
        bsdfSampleCount * luminaBsdfPdf(material, shadingNormal, outgoing, winner.direction));
    float correction = weightSum / (float(count) * winner.risWeight);
    result.score = luminaLuminance(unweighted) * correction;
    vec3 estimate = unweighted * (mis * correction / (neeChoice * winner.selectPdf));
    result.radiance = luminaFinite(estimate) ? estimate : vec3(0.0);
    return result;
}
