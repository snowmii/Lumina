#ifndef LUMINA_LEARNED_LIGHTS_GLSL
#define LUMINA_LEARNED_LIGHTS_GLSL

// Learned light sampling for block emitters (testbed step 5b, docs: path-tracing-architecture.md section 12).
// Primary hits pick lights from their screen tile's learned list, later vertices from their (block, face) cell's,
// each mixed LL_BETA : 1 - LL_BETA with a global pick, so every emitter keeps a nonzero pdf. The sun is one more
// light (LL_SUN_LIGHT) in the same lists and the global pick (LL_GLOBAL_SUN while it is up): every vertex traces
// exactly one NEE shadow ray, to the sun or to one block light.
//
// A light is an emissive block cell. NEE samples a direction uniformly inside the cone around the cell's emissive
// bounds, traces it like a BSDF ray, and keeps the hit's emission only when the hit belongs to that cell
// (luminaHitCell). A BSDF ray that hits emission attributes it the same way and weights it against the light
// strategy that could have produced it (pdf 0 outside that light's cone). Both weights come from the same pdfs,
// so they sum to one for every direction, and NEE divides by its exact selection x cone pdf: unbiased whatever
// the lists learned, and no emissive-triangle catalog is needed.
//
// Requires: taker settings (sceneData, lightParams, samplingInfo), path_gi.glsl.

#include "learned_lights_data.glsl"

const float LL_BETA = 0.8;
const float LL_GLOBAL_SUN = 0.5; // global pick: sun share while it is up, the rest by block light level
const float LL_BOUNDS_MARGIN = 0.01;
const uint LL_TRAIN_THRESHOLD = 214748365u; // 5% of pixels train the world-space cells
const uint LL_FLAG_ENABLED = 1u;
const uint LL_FLAG_ONE_RAY = 2u;     // later vertices trace one ray: NEE (then stop) or the BSDF continuation
const float LL_ONE_RAY_BSDF = 0.5;   // one-ray mode: probability of continuing instead of NEE
const uint LL_FLAG_NEE_FIRST = 128u; // continue after NEE with probability I / (I + D), see luminaNeeFirstContinue
const float LL_NEE_FIRST_MIN = 0.25;

bool luminaLearnedLightsEnabled() {
    return (uint(lightParams.x) & LL_FLAG_ENABLED) != 0u && lightWords[LL_HDR_TOTAL_POWER] > 0u;
}

struct LuminaBlockLight {
    ivec3 cell;   // world block
    float level;  // 0 = freed index
    vec3 boundsMin;
    vec3 boundsMax;
};

LuminaBlockLight luminaLoadBlockLight(uint light) {
    uint base = lightWords[LL_HDR_LIGHTS] + light * 4u;
    uint y = lightWords[base + 1u];
    uint b = lightWords[base + 3u];
    LuminaBlockLight l;
    l.cell = ivec3(int(lightWords[base]), bitfieldExtract(int(y), 0, 16), int(lightWords[base + 2u]));
    l.level = float(y >> 16u);
    l.boundsMin = vec3(b & 31u, (b >> 5u) & 31u, (b >> 10u) & 31u) / 16.0;
    l.boundsMax = vec3((b >> 15u) & 31u, (b >> 20u) & 31u, (b >> 25u) & 31u) / 16.0;
    return l;
}

// The block a hit belongs to: just behind the triangle's own face, the same rule capture uses for emissive cells.
ivec3 luminaHitCell(LuminaBounceHit hit) {
    return ivec3(floor(hit.position - normalize(hit.geometricNormal) * 0.01)) + sceneData.xyz * 16;
}

uint luminaFindBlockLight(ivec3 cell) {
    uint mask = lightWords[LL_HDR_HASH_MASK];
    uint hashBase = lightWords[LL_HDR_HASH];
    uint count = lightWords[LL_HDR_LIGHT_COUNT];
    uint slot = luminaBlockHash(cell) & mask;
    for (uint probe = 0u; probe <= mask; ++probe) {
        uint value = lightWords[hashBase + ((slot + probe) & mask)];
        if (value == 0u || value > count) return LL_NO_LIGHT;
        uint base = lightWords[LL_HDR_LIGHTS] + (value - 1u) * 4u;
        if (int(lightWords[base]) == cell.x && int(lightWords[base + 2u]) == cell.z
            && bitfieldExtract(int(lightWords[base + 1u]), 0, 16) == cell.y) return value - 1u;
    }
    return LL_NO_LIGHT;
}

float luminaGlobalSunPdf() {
    return luminaSunActive() ? LL_GLOBAL_SUN : 0.0;
}

float luminaGlobalLightPdf(uint light) {
    if (light == LL_SUN_LIGHT) return luminaGlobalSunPdf();
    LuminaBlockLight l = luminaLoadBlockLight(light);
    return (1.0 - luminaGlobalSunPdf()) * l.level / float(lightWords[LL_HDR_TOTAL_POWER]);
}

// Sun with luminaGlobalSunPdf, else the first light whose inclusive prefix exceeds the target (level / total).
uint luminaGlobalLightSample(float u) {
    float sun = luminaGlobalSunPdf();
    if (u < sun) return LL_SUN_LIGHT;
    u = (u - sun) / (1.0 - sun);
    uint total = lightWords[LL_HDR_TOTAL_POWER];
    uint target = min(uint(u * float(total)), total - 1u);
    uint prefix = lightWords[LL_HDR_PREFIX];
    uint lo = 0u, hi = lightWords[LL_HDR_LIGHT_COUNT] - 1u;
    while (lo < hi) {
        uint mid = (lo + hi) >> 1u;
        if (lightWords[prefix + mid] > target) hi = mid; else lo = mid + 1u;
    }
    return lo;
}

float luminaLightSelectPdf(int entry, float beta, uint light) {
    float list = entry >= 0 ? luminaListPdf(entry, light) : 0.0;
    return beta * list + (1.0 - beta) * luminaGlobalLightPdf(light);
}

// Cone around the light's emissive bounds seen from x; oneMinusCos >= 2 means x is inside: uniform sphere.
void luminaLightCone(LuminaBlockLight l, vec3 x, out vec3 axis, out float oneMinusCos) {
    vec3 centre = vec3(l.cell - sceneData.xyz * 16) + 0.5 * (l.boundsMin + l.boundsMax);
    float radius = 0.5 * length(l.boundsMax - l.boundsMin) + LL_BOUNDS_MARGIN;
    vec3 d = centre - x;
    float dist2 = dot(d, d);
    float s2 = radius * radius / max(dist2, 1.0e-12);
    if (s2 >= 1.0) {
        axis = vec3(0.0, 0.0, 1.0);
        oneMinusCos = 2.0;
        return;
    }
    axis = d * inversesqrt(dist2);
    oneMinusCos = s2 / (1.0 + sqrt(1.0 - s2)); // 1 - cos without cancellation for far, small lights
}

float luminaLightConePdf(vec3 axis, float oneMinusCos, vec3 direction) {
    if (oneMinusCos >= 2.0) return 1.0 / (4.0 * LUMINA_BSDF_PI);
    return dot(direction, axis) >= 1.0 - oneMinusCos ? 1.0 / (2.0 * LUMINA_BSDF_PI * oneMinusCos) : 0.0;
}

vec3 luminaSampleLightCone(vec3 axis, float oneMinusCos, inout uint seed) {
    float u1 = luminaNextFloat(seed);
    float phi = 2.0 * LUMINA_BSDF_PI * luminaNextFloat(seed);
    float t = u1 * min(oneMinusCos, 2.0);  // 1 - cos(theta), uniform
    float cosTheta = 1.0 - t;
    float sinTheta = sqrt(max(t * (2.0 - t), 0.0));
    vec3 tangent, bitangent;
    luminaOrthonormalBasis(axis, tangent, bitangent);
    return normalize(tangent * (cos(phi) * sinTheta) + bitangent * (sin(phi) * sinTheta) + axis * cosTheta);
}

int luminaTileEntry(ivec2 pixel) {
    uint tile = uint(pixel.y >> 3) * uint(lightParams.y) + uint(pixel.x >> 3);
    if (tile >= lightWords[LL_HDR_TILE_COUNT]) return -1;
    return int(lightWords[LL_HDR_TILES] + tile * LL_ENTRY_STRIDE);
}

bool luminaOneRayBounces() {
    return (uint(lightParams.x) & LL_FLAG_ONE_RAY) != 0u;
}

// NEE-aware roulette: D is what NEE just returned here, I a rough estimate of the indirect light this vertex would
// gather (its albedo times the metered scene luminance in lightParams.z). Continuation is kept with probability
// q = I / (I + D), at least LL_NEE_FIRST_MIN, and divided by q: unbiased, and bounces are dropped mostly where
// direct light already dominates. Returns 1 when the flag is off.
float luminaNeeFirstContinue(LuminaSurface material, vec3 direct) {
    if ((uint(lightParams.x) & LL_FLAG_NEE_FIRST) == 0u) return 1.0;
    float indirect = (luminaLuminance(material.diffuseAlbedo) * material.diffuseWeight + 0.04)
        * intBitsToFloat(lightParams.z);
    float d = luminaLuminance(direct);
    return clamp(indirect / max(indirect + d, 1.0e-12), LL_NEE_FIRST_MIN, 1.0);
}

bool luminaTrainsCells(ivec2 pixel) {
    return luminaLightHash(uint(pixel.x) * 0x9E3779B9u ^ uint(pixel.y) * 0x85EBCA6Bu ^ uint(samplingInfo.y))
        < LL_TRAIN_THRESHOLD;
}

// (block, face) of a surface vertex: the block the face belongs to and the face's dominant axis.
int luminaCellEntry(vec3 position, vec3 geometricNormal, bool insert) {
    vec3 n = normalize(geometricNormal);
    vec3 a = abs(n);
    uint face = a.x >= a.y && a.x >= a.z ? (n.x >= 0.0 ? 0u : 1u) : (a.y >= a.z ? (n.y >= 0.0 ? 2u : 3u) : (n.z >= 0.0 ? 4u : 5u));
    ivec3 block = ivec3(floor(position - n * 0.01)) + sceneData.xyz * 16;
    uint h = luminaBlockHash(block) ^ luminaLightHash(face + 1u);
    uint key = luminaLightHash(h ^ 0x5BD1E995u) | 1u; // fingerprint: a collision only shares a list
    uint mask = lightWords[LL_HDR_CELL_MASK];
    uint cells = lightWords[LL_HDR_CELLS];
    for (uint probe = 0u; probe < 8u; ++probe) {
        uint e = cells + ((h + probe) & mask) * LL_ENTRY_STRIDE;
        uint current = lightWords[e + LL_E_KEY];
        if (current == key) {
            if (insert) lightWords[e + LL_E_STAMP] = uint(samplingInfo.y);
            return int(e);
        }
        if (current == 0u) {
            if (!insert) return -1;
            uint previous = atomicCompSwap(lightWords[e + LL_E_KEY], 0u, key);
            if (previous == 0u || previous == key) {
                lightWords[e + LL_E_STAMP] = uint(samplingInfo.y);
                return int(e);
            }
        }
    }
    return -1;
}

// Any surface in [0, tMax): opaque, alpha-tested cutout texel or dielectric (a BSDF path through glass resets MIS
// and carries that light itself). First-hit termination, as luminaTraceSunVisibility.
bool luminaBlockLightOccluded(vec3 origin, vec3 direction, float tMax) {
    if (!(tMax > 0.0)) return false;
    rayQueryEXT query;
    rayQueryInitializeEXT(query, sceneTlas, gl_RayFlagsSkipClosestHitShaderEXT | gl_RayFlagsTerminateOnFirstHitEXT,
        0xFFu, origin, LUMINA_RAY_T_MIN, direction, tMax);
    while (rayQueryProceedEXT(query)) {
        if (rayQueryGetIntersectionTypeEXT(query, false) != gl_RayQueryCandidateIntersectionTriangleEXT) continue;
        uint tableIndex = (rayQueryGetIntersectionInstanceCustomIndexEXT(query, false) & 0xFFFFFFu)
            + rayQueryGetIntersectionGeometryIndexEXT(query, false);
        uint flags = geometry[tableIndex].flags;
        uint index = geometry[tableIndex].primitiveRefBase + rayQueryGetIntersectionPrimitiveIndexEXT(query, false);
        LuminaResolvedRecordBuffer resolvedRecords = geometry[tableIndex].resolvedRecords;
        LuminaTriangleRecordBuffer fallbackRecords = geometry[tableIndex].fallbackRecords;
        uint64_t packed = luminaRecordReference(flags, resolvedRecords, fallbackRecords, index);
        LuminaTriangleRecord record = LuminaTriangleRecordBuffer(packed & ~uint64_t(0xFu)).records[0];
        vec2 uv = luminaRecordBarycentricUv(record.uv01, record.uv2Meta, rayQueryGetIntersectionBarycentricsEXT(query, false));
        float alpha = luminaCandidateAlpha(geometry[tableIndex], uv);
        if ((flags & 2u) != 0u) alpha *= unpackUnorm4x8(record.frame.w).a;
        bool opaque;
        bool transmits;
        luminaHitOpacity(vec4(0.0, 0.0, 0.0, alpha), luminaRecordLayer(record.uv2Meta), opaque, transmits);
        if (opaque || transmits) {
            rayQueryTerminateEXT(query);
            return true;
        }
    }
    return rayQueryGetIntersectionTypeEXT(query, true) != gl_RayQueryCommittedIntersectionNoneEXT;
}

struct LuminaLightNee {
    vec3 radiance;
    uint light;   // picked light (LL_NO_LIGHT: NEE did not run)
    float score;  // luminance of f * cos * Le / pdf_cone, the visibility-aware value of that light here
};

// One emitter NEE sample at a non-delta vertex. entry/beta: the list to mix in (entry < 0: global only).
LuminaLightNee luminaLearnedLightNee(int entry, float beta, vec3 position, vec3 shadingNormal,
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

    uint light = luminaNextFloat(seed) < beta
        ? luminaListSample(entry, luminaNextFloat(seed)) : luminaGlobalLightSample(luminaNextFloat(seed));
    if (light == LL_SUN_LIGHT) {
        // Inside a medium the sun keeps its own visibility model (luminaTraceSunVisibility), as before.
        result.light = light;
        result.radiance = luminaSunNee(position, shadingNormal, geometricNormal, outgoing, material, maxDistance,
            bsdfSampleCount, neeChoice * luminaLightSelectPdf(entry, beta, light), result.score, seed);
        return result;
    }
    if (light >= lightWords[LL_HDR_LIGHT_COUNT]) return result;
    result.light = light;
    LuminaBlockLight l = luminaLoadBlockLight(light);
    // neeChoice: probability this vertex ran NEE at all (one-ray mode), part of the strategy's pdf.
    float select = neeChoice * luminaLightSelectPdf(entry, beta, light);
    if (!(l.level > 0.0) || !(select > 0.0)) return result;

    vec3 axis;
    float oneMinusCos;
    luminaLightCone(l, position, axis, oneMinusCos);
    vec3 direction = luminaSampleLightCone(axis, oneMinusCos, seed);
    float conePdf = luminaLightConePdf(axis, oneMinusCos, direction);
    float cosine = dot(shadingNormal, direction);
    // Same domain as BSDF continuation, which rejects these directions.
    if (!(conePdf > 0.0) || cosine <= 1.0e-8 || dot(geometricNormal, direction) <= 1.0e-4) return result;
    vec3 bsdf = luminaEvaluateBsdf(material, shadingNormal, outgoing, direction);
    if (!luminaFinite(bsdf) || dot(bsdf, bsdf) <= 1.0e-16) return result;

    // Same answer as "the BSDF ray's nearest hit belongs to the light cell", in two cheap queries: any surface
    // before the emissive bounds blocks it (first-hit occlusion, like sun shadows), then a nearest-hit query
    // only across the bounds finds the emitting surface.
    vec3 origin = luminaOffsetRayOrigin(position, geometricNormal, direction);
    vec3 boxMin = vec3(l.cell - sceneData.xyz * 16) + l.boundsMin - LL_BOUNDS_MARGIN;
    vec3 boxMax = vec3(l.cell - sceneData.xyz * 16) + l.boundsMax + LL_BOUNDS_MARGIN;
    vec3 inverse = 1.0 / direction;
    vec3 t0 = (boxMin - origin) * inverse;
    vec3 t1 = (boxMax - origin) * inverse;
    vec3 near = min(t0, t1);
    vec3 far = max(t0, t1);
    float enter = max(max(near.x, near.y), max(near.z, 0.0));
    float exit = min(min(far.x, far.y), min(far.z, maxDistance));
    if (!(exit > enter) || (uint(lightParams.x) & LL_DEBUG_NO_NEE_TRACE) != 0u) return result;
    float start = max(enter - LL_BOUNDS_MARGIN, 0.0);
    if (luminaBlockLightOccluded(origin, direction, start)) return result;
    LuminaBounceHit hit;
    if (!luminaRayQueryNearestMaterial(origin + direction * start, direction, exit - start + LL_BOUNDS_MARGIN,
        coneWidth + start * coneSpread, coneSpread, hit)) return result;
    hit.distance += start;
    if (hit.translucentLayer) {
        luminaResolveDielectricContact(direction, coneWidth + hit.distance * coneSpread, coneSpread, hit);
    }
    if (!(maxDistance - hit.distance > 1.0e-4) || luminaHitCell(hit) != l.cell) return result;
    vec3 emitted = evaluateHitEmission(hit, direction, blockLightIntensity);
    if (dot(emitted, emitted) <= 1.0e-12) return result;
    if (inMedium) {
        emitted *= mediumIsWater ? luminaWaterBeerLambert(hit.distance) : luminaBeerLambert(mediumColor, hit.distance);
    }

    vec3 unweighted = bsdf * cosine * emitted / conePdf;
    float weight = luminaPowerHeuristic(select * conePdf,
        bsdfSampleCount * luminaBsdfPdf(material, shadingNormal, outgoing, direction));
    result.score = luminaLuminance(unweighted);
    vec3 estimate = unweighted * (weight / select);
    result.radiance = luminaFinite(estimate) ? estimate : vec3(0.0);
    return result;
}

// MIS weight for emission a BSDF continuation found: against the light strategy of the vertex it left.
float luminaLearnedLightHitWeight(PathState path, LuminaBounceHit hit, out uint light) {
    light = LL_NO_LIGHT;
    if (path.lightBeta < 0.0 || (uint(lightParams.x) & LL_DEBUG_NO_HIT_WEIGHT) != 0u) return 1.0;
    light = luminaFindBlockLight(luminaHitCell(hit));
    if (light == LL_NO_LIGHT || !(path.previousBsdfPdf > 0.0)) return 1.0;
    LuminaBlockLight l = luminaLoadBlockLight(light);
    if (!(l.level > 0.0)) return 1.0;
    vec3 axis;
    float oneMinusCos;
    luminaLightCone(l, path.lightVertex, axis, oneMinusCos);
    float lightPdf = path.neeChoice * luminaLightSelectPdf(path.lightEntry, path.lightBeta, light)
        * luminaLightConePdf(axis, oneMinusCos, path.direction);
    return luminaPowerHeuristic(path.previousBsdfPdf, lightPdf);
}

// The strategy this vertex's NEE used; a BSDF hit from here is weighted against it.
void luminaRememberLightVertex(inout PathState path, int entry, vec3 position, int trainEntry, float trainWeight,
    float neeChoice) {
    path.neeChoice = neeChoice;
    path.lightEntry = entry;
    path.lightBeta = entry >= 0 ? LL_BETA : 0.0;
    path.lightVertex = position;
    path.lightTrainEntry = trainEntry;
    path.lightTrainWeight = trainWeight;
    path.sunSelect = neeChoice * luminaLightSelectPdf(entry, path.lightBeta, LL_SUN_LIGHT);
}

#endif
