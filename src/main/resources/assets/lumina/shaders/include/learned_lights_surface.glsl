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

// Affine UV rectangles with precomputed flux-weighted face aliases and shared texel aliases.
// The box component preserves support for filtered/animated emission, nonrectangular models and stale
// captures. Proposal overlap is summed in direction space on BOTH NEE samples and BSDF endpoints.
const float LL_TEXEL_SHARE = 0.98;
struct LuminaEmitterFace {
    vec3 origin;
    vec3 u;
    vec3 v;
    uint textureBase;
};

LuminaEmitterFace luminaEmitterFace(uint base, LuminaBlockLight l) {
    LuminaEmitterFace f;
    f.origin = vec3(l.cell - sceneData.xyz * 16) + vec3(uintBitsToFloat(lightWords[base]),
        uintBitsToFloat(lightWords[base + 1u]), uintBitsToFloat(lightWords[base + 2u]));
    f.u = vec3(uintBitsToFloat(lightWords[base + 3u]), uintBitsToFloat(lightWords[base + 4u]), uintBitsToFloat(lightWords[base + 5u]));
    f.v = vec3(uintBitsToFloat(lightWords[base + 6u]), uintBitsToFloat(lightWords[base + 7u]), uintBitsToFloat(lightWords[base + 8u]));
    uint texture = lightWords[base + 9u];
    f.textureBase = (texture & 0x80000000u) != 0u ? 0u : lightWords[LL_HDR_SURFACES] + texture;
    return f;
}

vec3 luminaEmitterVector(uint base) {
    return vec3(uintBitsToFloat(lightWords[base]), uintBitsToFloat(lightWords[base + 1u]),
        uintBitsToFloat(lightWords[base + 2u]));
}

void luminaEmitterFaces(uint light, out uint base, out uint count) {
    uint surfaces = lightWords[LL_HDR_SURFACES];
    base = surfaces + lightWords[surfaces + light * 2u];
    count = lightWords[surfaces + light * 2u + 1u];
}

void luminaEmitterTexture(uint base, out vec2 lo, out vec2 hi, out uvec2 start, out uvec2 size, out vec2 atlasSize) {
    lo = vec2(uintBitsToFloat(lightWords[base]), uintBitsToFloat(lightWords[base + 1u]));
    hi = vec2(uintBitsToFloat(lightWords[base + 2u]), uintBitsToFloat(lightWords[base + 3u]));
    start = uvec2(lightWords[base + 4u], lightWords[base + 5u]);
    size = uvec2(lightWords[base + 6u], lightWords[base + 7u]);
    atlasSize = vec2(lightWords[base + 8u], lightWords[base + 9u]);
}

float luminaEmitterTexelMass(uint base, uint texel) {
    return uintBitsToFloat(lightWords[base + 13u + texel * 3u + 2u]);
}

// Sum all preimages of this ray, including rectangles hidden behind another proposal face.
float luminaEmitterSurfacePdf(uint light, LuminaBlockLight l, vec3 x, vec3 direction) {
    LUMINA_PROFILE_BEGIN(surfacePdf);
    uint base, count;
    luminaEmitterFaces(light, base, count);
    float density = 0.0;
    vec3 localX = x - vec3(l.cell - sceneData.xyz * 16);
    for (uint i = 0u; i < count; ++i) {
        uint face = base + i * 22u;
        vec3 n = luminaEmitterVector(face + 11u);
        float denominator = dot(n, direction);
        if (abs(denominator) < 1e-12) continue;
        vec3 origin = luminaEmitterVector(face);
        float t = dot(n, origin - localX) / denominator;
        if (!(t > 0.0)) continue;
        vec3 d = localX + t * direction - origin;
        vec2 coordinate = vec2(dot(d, luminaEmitterVector(face + 14u)), dot(d, luminaEmitterVector(face + 17u)));
        if (any(lessThan(coordinate, vec2(0.0))) || any(greaterThanEqual(coordinate, vec2(1.0)))) continue;
        float probability = uintBitsToFloat(lightWords[face + 10u]);
        uint texture = lightWords[face + 9u];
        float contribution = probability * t * t / abs(denominator);
        if ((texture & 0x80000000u) != 0u) {
            density += contribution;
            continue;
        }
        uint textureBase = lightWords[LL_HDR_SURFACES] + texture;
        vec2 lo, hi, atlasSize; uvec2 start, size;
        luminaEmitterTexture(textureBase, lo, hi, start, size, atlasSize);
        vec2 atlasUv = mix(lo, hi, coordinate);
        uvec2 pixel = uvec2(floor(atlasUv * atlasSize));
        uvec2 grid = min(pixel - start, size - 1u);
        float mass = luminaEmitterTexelMass(textureBase, grid.x + grid.y * size.x);
        vec2 binLo = max(lo, vec2(start + grid) / atlasSize);
        vec2 binHi = min(hi, vec2(start + grid + 1u) / atlasSize);
        vec2 fraction = (binHi - binLo) / (hi - lo);
        // area*cosEmitter = |cross(U,V) dot direction|.
        density += contribution * mass / (fraction.x * fraction.y);
    }
    float share = count > 0u ? LL_TEXEL_SHARE : 0.0;
    float pdf = (1.0 - share) * luminaLightSurfacePdf(l, x, direction)
        + share * density;
    LUMINA_PROFILE_END(38, surfacePdf);
    return pdf;
}

// Returns a positive validity marker, not the marginal PDF (which needs all direction preimages).
float luminaSampleEmitterSurface(uint light, LuminaBlockLight l, vec3 x, inout uint seed, out vec3 point) {
    uint base, count;
    luminaEmitterFaces(light, base, count);
    if (count == 0u || luminaNextFloat(seed) >= LL_TEXEL_SHARE) {
        float boxPdf = luminaSampleLightSurface(l, x, seed, point);
        if (!(boxPdf > 0.0)) return 0.0;
    } else {
        float facePick = luminaNextFloat(seed) * float(count);
        uint faceBin = min(uint(facePick), count - 1u);
        uint faceAlias = base + faceBin * 22u + 20u;
        uint face = facePick - float(faceBin) < uintBitsToFloat(lightWords[faceAlias])
            ? faceBin : lightWords[faceAlias + 1u];
        LuminaEmitterFace f = luminaEmitterFace(base + face * 22u, l);
        uint textureBase = f.textureBase;
        if (textureBase == 0u) {
            point = f.origin + luminaNextFloat(seed) * f.u + luminaNextFloat(seed) * f.v;
            return 1.0;
        }
        uint texels = lightWords[textureBase + 10u];
        float pick = luminaNextFloat(seed) * float(texels);
        uint bin = min(uint(pick), texels - 1u);
        uint alias = textureBase + 13u + bin * 3u;
        uint low = pick - float(bin) < uintBitsToFloat(lightWords[alias]) ? bin : lightWords[alias + 1u];
        vec2 lo, hi, atlasSize; uvec2 start, size;
        luminaEmitterTexture(textureBase, lo, hi, start, size, atlasSize);
        uvec2 pixel = start + uvec2(low % size.x, low / size.x);
        vec2 binLo = max(lo, vec2(pixel) / atlasSize);
        vec2 binHi = min(hi, vec2(pixel + 1u) / atlasSize);
        vec2 atlasUv = mix(binLo, binHi, vec2(luminaNextFloat(seed), luminaNextFloat(seed)));
        vec2 coordinate = (atlasUv - lo) / (hi - lo);
        point = f.origin + coordinate.x * f.u + coordinate.y * f.v;
    }
    // Defer the full overlapping-preimage PDF until the receiver accepts this direction.
    return 1.0;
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

LuminaLightNee luminaCandidateLightNee(int entry, float beta, bool surface, vec3 position, vec3 shadingNormal,
    vec3 geometricNormal, vec3 outgoing, LuminaSurface material, bool inMedium, bool mediumIsWater,
    vec3 mediumColor, float maxDistance, float coneWidth, float coneSpread, float bsdfSampleCount,
    float neeChoice, float blockLightIntensity, inout uint seed) {
    LuminaLightNee result;
    result.radiance = vec3(0.0);
    result.light = LL_NO_LIGHT;
    result.score = 0.0;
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
                LUMINA_PROFILE_BEGIN(surfaceSample);
                c.directionPdf = luminaSampleEmitterSurface(c.light, l, position, seed, c.point);
                LUMINA_PROFILE_END(37, surfaceSample);
                vec3 d = c.point - position;
                float distanceToPoint = length(d);
                if (!(c.directionPdf > 0.0) || !(distanceToPoint > 1.0e-4)) continue;
                c.direction = d / distanceToPoint;
                vec3 origin = luminaOffsetRayOrigin(position, geometricNormal, c.direction);
                vec3 cell = vec3(l.cell - sceneData.xyz * 16);
                // Use the full attribution cell, not stale captured proposal bounds.
                vec3 t0 = (cell - 2.0 * LL_BOUNDS_MARGIN - origin) / c.direction;
                vec3 t1 = (cell + 1.0 + 2.0 * LL_BOUNDS_MARGIN - origin) / c.direction;
                vec3 near = min(t0, t1), far = max(t0, t1);
                float enter = max(max(near.x, near.y), max(near.z, 0.0));
                c.boxExit = min(min(far.x, far.y), min(far.z, maxDistance));
                if (!(c.boxExit > enter)) continue;
                c.traceTo = max(enter - LL_BOUNDS_MARGIN, 0.0);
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
            c.emission = count > 1 ? luminaLightEmissionProxy(c.light, blockLightIntensity) : vec3(1.0);
        }
        float cosine = dot(shadingNormal, c.direction);
        if (!(c.directionPdf > 0.0) || cosine <= 1.0e-8 || dot(geometricNormal, c.direction) <= 1.0e-4) continue;
        vec3 bsdf = luminaEvaluateBsdf(material, shadingNormal, outgoing, c.direction);
        if (!luminaFinite(bsdf) || dot(bsdf, bsdf) <= 1.0e-16) continue;
        if (surface && !sun) {
            c.directionPdf = luminaEmitterSurfacePdf(c.light, luminaLoadBlockLight(c.light), position, c.direction);
            if (!(c.directionPdf > 0.0)) continue;
        }
        c.bsdfCos = bsdf * cosine;
        // t_area = luminance(Le*f*cosReceiver) * cosEmitter/dist^2. Dividing by
        // q_area = select * p(face)/area equals this solid-angle expression (sun uses angular measure).
        // Both block proposals use a positive proxy only for resampling: a dark filtered footprint
        // must not remove support for a bright actual texel. Final emission always comes from the hit.
        vec3 targetEmission = sun ? c.emission : max(c.emission, vec3(1.0e-6));
        c.risWeight = count > 1 ? luminaLuminance(c.bsdfCos * targetEmission) / (c.selectPdf * c.directionPdf) : 1.0;
        if (!(c.risWeight > 0.0) || isnan(c.risWeight) || isinf(c.risWeight)) continue;
        weightSum += c.risWeight;
        float replace = count > 1 ? luminaNextFloat(seed) : 0.0;
        if (weightSum == c.risWeight || replace * weightSum < c.risWeight) winner = c;
    }
    if (!(weightSum > 0.0)) return result;
    result.light = winner.light;
    bool sun = winner.light == LL_SUN_LIGHT;
    if ((uint(lightParams.x) & LL_DEBUG_NO_NEE_TRACE) != 0u && !sun) return result;
    vec3 origin = luminaOffsetRayOrigin(position, geometricNormal, winner.direction);
    float traceTo = winner.traceTo;
    vec3 transmission = vec3(1.0);
    LUMINA_PROFILE_BEGIN(lightVisibility);
    bool visible = traceTo <= 0.0 || luminaTraceVisibility(origin, winner.direction, traceTo, !sun, transmission);
    LUMINA_PROFILE_END(39, lightVisibility);
    if (!visible) return result;
    vec3 emitted = winner.emission;
    float segmentDistance = winner.traceTo;
    if (!sun) {
        LuminaBounceHit hit;
        LUMINA_PROFILE_BEGIN(lightEndpoint);
        bool found = luminaRayQueryNearestMaterial(origin + winner.direction * traceTo, winner.direction,
            winner.boxExit - traceTo + LL_BOUNDS_MARGIN, coneWidth + traceTo * coneSpread, coneSpread, hit);
        LUMINA_PROFILE_END(40, lightEndpoint);
        if (!found) return result;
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

// One surface sample: no candidate reservoir, PDF only for contributing endpoints.
LuminaLightNee luminaSurfaceLightNee(int entry, float beta, vec3 position, vec3 shadingNormal,
    vec3 geometricNormal, vec3 outgoing, LuminaSurface material, bool inMedium, bool mediumIsWater, vec3 mediumColor,
    float maxDistance,
    float coneWidth, float coneSpread, float bsdfSampleCount, float neeChoice, float blockLightIntensity,
    inout uint seed) {
    LuminaLightNee result;
    result.radiance = vec3(0.0);
    result.light = LL_NO_LIGHT;
    result.score = 0.0;
    if (luminaExactDelta(material)) return result;
    if (entry < 0) beta = 0.0;
    // Shared pick: every pixel of a 2^n tile draws the same list/global choice, so lanes sharing a list aim at the
    // same light and their rays traverse the same BVH nodes. Each pixel's own estimate stays unbiased.
    bool sharedPick = luminaPickTileShift() != 0u;
    uint pickSeed = sharedPick ? llPickSeed : seed;
    uint light = luminaNextFloat(pickSeed) < beta
        ? luminaListSample(entry, luminaNextFloat(pickSeed)) : luminaGlobalLightSample(luminaNextFloat(pickSeed));
    if (!sharedPick) seed = pickSeed;
    bool sun = light == LL_SUN_LIGHT;
    if (!sun && light >= lightWords[LL_HDR_LIGHT_COUNT]) return result;
    // neeChoice: probability this vertex ran NEE at all (one-ray mode), part of the strategy's pdf.
    float select = neeChoice * luminaLightSelectPdf(entry, beta, light);
    if (!(select > 0.0)) return result;

    vec3 direction;
    float lightPdf;   // solid-angle pdf of the direction, given this light
    float traceTo;    // visibility range: the sun's whole range, a block light's range up to its bounds
    float boxExit = 0.0;
    LuminaBlockLight l;
    if (sun) {
        if (!luminaSunActive()) return result;
        float radius = celestialParams.z > 1.0e-5 ? celestialParams.z : 0.00465;
        direction = luminaSampleSunDirection(normalize(sunDirection.xyz), radius, seed);
        lightPdf = luminaSunPdfSolidAngle(direction);
        traceTo = maxDistance;
    } else {
        l = luminaLoadBlockLight(light);
        if (!(l.level > 0.0)) return result;
        vec3 point;
        LUMINA_PROFILE_BEGIN(surfaceSample);
        lightPdf = luminaSampleEmitterSurface(light, l, position, seed, point);
        LUMINA_PROFILE_END(37, surfaceSample);
        vec3 d = point - position;
        float distanceToPoint = length(d);
        if (!(lightPdf > 0.0) || !(distanceToPoint > 1.0e-4)) return result;
        direction = d / distanceToPoint;
        traceTo = 0.0;
    }
    float cosine = dot(shadingNormal, direction);
    // Same domain as BSDF continuation, which rejects these directions.
    if (!(lightPdf > 0.0) || cosine <= 1.0e-8 || dot(geometricNormal, direction) <= 1.0e-4) return result;
    vec3 bsdf = luminaEvaluateBsdf(material, shadingNormal, outgoing, direction);
    if (!luminaFinite(bsdf) || dot(bsdf, bsdf) <= 1.0e-16) return result;
    result.light = light;

    vec3 origin = luminaOffsetRayOrigin(position, geometricNormal, direction);
    if (!sun) {
        vec3 cellOrigin = vec3(l.cell - sceneData.xyz * 16);
        vec3 inverse = 1.0 / direction;
        // A surface proposal may be stale. Every endpoint attributed by luminaHitCell lies
        // within its cell expanded by 0.01, even when it has moved outside captured bounds.
        // Only terminate-on-first-hit before that guaranteed domain; shade inside it.
        vec3 t0 = (cellOrigin - 2.0 * LL_BOUNDS_MARGIN - origin) * inverse;
        vec3 t1 = (cellOrigin + 1.0 + 2.0 * LL_BOUNDS_MARGIN - origin) * inverse;
        vec3 near = min(t0, t1);
        vec3 far = max(t0, t1);
        float enter = max(max(near.x, near.y), max(near.z, 0.0));
        boxExit = min(min(far.x, far.y), min(far.z, maxDistance));
        if (!(boxExit > enter) || (uint(lightParams.x) & LL_DEBUG_NO_NEE_TRACE) != 0u) return result;
        traceTo = max(enter - LL_BOUNDS_MARGIN, 0.0);
    }
    vec3 transmission = vec3(1.0);
    LUMINA_PROFILE_BEGIN(lightVisibility);
    bool visible = traceTo <= 0.0 || luminaTraceVisibility(origin, direction, traceTo, !sun, transmission);
    LUMINA_PROFILE_END(39, lightVisibility);
    if (!visible) return result;

    vec3 emitted;
    if (sun) {
        float radius = celestialParams.z > 1.0e-5 ? celestialParams.z : 0.00465;
        emitted = luminaSunDiskRadiance(direction, sunDirection.xyz, celestialParams.x, radius) * transmission;
    } else {
        LuminaBounceHit hit;
        LUMINA_PROFILE_BEGIN(lightEndpoint);
        bool found = luminaRayQueryNearestMaterial(origin + direction * traceTo, direction, boxExit - traceTo + LL_BOUNDS_MARGIN,
            coneWidth + traceTo * coneSpread, coneSpread, hit);
        LUMINA_PROFILE_END(40, lightEndpoint);
        if (!found) return result;
        hit.distance += traceTo;
        if (hit.translucentLayer) {
            luminaResolveDielectricContact(direction, coneWidth + hit.distance * coneSpread, coneSpread, hit);
        }
        if (!(maxDistance - hit.distance > 1.0e-4) || luminaHitCell(hit) != l.cell) return result;
        emitted = evaluateHitEmission(hit, direction, blockLightIntensity);
        if (inMedium) {
            emitted *= mediumIsWater ? luminaWaterBeerLambert(hit.distance) : luminaBeerLambert(mediumColor, hit.distance);
        }
    }
    if (dot(emitted, emitted) <= 1.0e-12) return result;

    // Single-candidate NEE needs the marginal PDF only for a contributing endpoint. Blocked,
    // missed and dark samples cost no second face scan; BSDF endpoints use the same PDF below.
    if (!sun) {
        lightPdf = luminaEmitterSurfacePdf(light, l, position, direction);
        if (!(lightPdf > 0.0)) return result;
    }

    vec3 unweighted = bsdf * cosine * emitted / lightPdf;
    float weight = luminaPowerHeuristic(select * lightPdf,
        bsdfSampleCount * luminaBsdfPdf(material, shadingNormal, outgoing, direction));
    result.score = luminaLuminance(unweighted);
    vec3 estimate = unweighted * (weight / select);
    result.radiance = luminaFinite(estimate) ? estimate : vec3(0.0);
    return result;
}

