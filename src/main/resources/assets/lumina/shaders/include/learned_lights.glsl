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

// Knobs (LuminaConfig, options screen), packed into lightParams.w by HardwareGiverTakerGi.buildSettings:
//   bits 0-7 list share (beta) / 255, 8-15 sun share of the global pick / 255, 16-19 learned NEE depth (0: all
//   bounces, n: first n bounces, deeper ones sun-only), 20-23 shared-pick tile log2 (0: off), 24-31 one-ray
//   continue probability / 255. Every setting is unbiased: a light a strategy cannot pick has pdf 0 there.
float luminaLightBeta() { return float(uint(lightParams.w) & 255u) / 255.0; }
float luminaGlobalSunShare() { return min(float((uint(lightParams.w) >> 8u) & 255u) / 255.0, 0.99); }
int luminaLearnedDepth() { return int((uint(lightParams.w) >> 16u) & 15u); }
uint luminaPickTileShift() { return (uint(lightParams.w) >> 20u) & 15u; }
float luminaOneRayContinue() { return clamp(float((uint(lightParams.w) >> 24u) & 255u) / 255.0, 0.05, 0.95); }
const float LL_BOUNDS_MARGIN = 0.01;
const uint LL_TRAIN_THRESHOLD = 214748365u; // 5% of pixels train the world-space cells
const uint LL_FLAG_ENABLED = 1u;
const uint LL_FLAG_ONE_RAY = 2u;     // later vertices trace one ray: NEE (then stop) or the BSDF continuation
const uint LL_FLAG_NO_CELLS = 16u;   // later vertices pick from the global distribution only (no block-face lists)
const uint LL_FLAG_WORLD_PRIMARY = 32768u; // primary hits use world-space cells sized like screen tiles (luminaScreenCellEntry)
const uint LL_FLAG_SURFACE_NEE = 65536u;
bool luminaSurfaceNee() { return (uint(lightParams.x) & LL_FLAG_SURFACE_NEE) != 0u; }
bool luminaSurfaceNeeAtDepth(int vertexDepth) {
    int depth = int((uint(lightParams.x) >> 20u) & 15u);
    return luminaSurfaceNee() && (depth == 0 || vertexDepth < depth);
}
int luminaNeeCandidates() { return 1 + int((uint(lightParams.x) >> 17u) & 7u); }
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
    return luminaSunActive() ? luminaGlobalSunShare() : 0.0;
}

float luminaGlobalLightPdf(uint light) {
    if (light == LL_SUN_LIGHT) return luminaGlobalSunPdf();
    LuminaBlockLight l = luminaLoadBlockLight(light);
    return (1.0 - luminaGlobalSunPdf()) * l.level / float(lightWords[LL_HDR_TOTAL_POWER]);
}

// Sun with luminaGlobalSunPdf, else a light with probability level / total: one alias-table lookup (Vose).
uint luminaGlobalLightSample(float u) {
    float sun = luminaGlobalSunPdf();
    if (u < sun) return LL_SUN_LIGHT;
    uint count = lightWords[LL_HDR_LIGHT_COUNT];
    float x = clamp((u - sun) / (1.0 - sun), 0.0, 0.99999994) * float(count);
    uint i = min(uint(x), count - 1u);
    uint entry = lightWords[LL_HDR_ALIAS] + i * 2u;
    return x - float(i) < uintBitsToFloat(lightWords[entry]) ? i : lightWords[entry + 1u];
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

// Each pixel reads (and trains) the list of a tile picked around it at random every frame: the pixel offset is
// uniform in [-4, 3]^2, so the tile a pixel samples from blends smoothly into its neighbours' instead of
// switching at hard 8-pixel edges (blocky gradients under Ray Reconstruction). Unbiased: the chosen list is just
// one more random choice, and the BSDF-hit MIS weight uses the same list (PathState.lightEntry).
ivec2 luminaTileOffset(inout uint seed) {
    if ((uint(lightParams.x) & LL_DEBUG_FIXED_TILES) != 0u) return ivec2(0);
    return ivec2(int(luminaNextFloat(seed) * 8.0) - 4, int(luminaNextFloat(seed) * 8.0) - 4);
}

// Tile index of a pixel, or -1 outside the tile grid.
int luminaTileIndex(ivec2 pixel) {
    pixel = max(pixel, ivec2(0));
    uint tile = uint(pixel.y >> 3) * uint(lightParams.y) + uint(pixel.x >> 3);
    return tile < lightWords[LL_HDR_TILE_COUNT] ? int(tile) : -1;
}

// Entry of a tile in the read set (last frame's lists) or the write set (this frame's training).
int luminaTileEntry(int tile, bool writeSet) {
    if (tile < 0) return -1;
    uint set = (uint(samplingInfo.y) + (writeSet ? 1u : 0u)) & 1u;
    return int(lightWords[LL_HDR_TILES] + (set * lightWords[LL_HDR_TILE_COUNT] + uint(tile)) * LL_ENTRY_STRIDE);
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
// A random offset of up to half a block in the surface plane: a point reads (and trains) the list of a
// neighbouring face as often as its own near face edges, so lists blend across blocks instead of stepping at
// every block edge. Unbiased: the chosen list is one more random choice and MIS uses the same list.
vec3 luminaCellJitter(vec3 geometricNormal, inout uint seed) {
    if ((uint(lightParams.x) & LL_DEBUG_NO_CELL_JITTER) != 0u) return vec3(0.0);
    vec3 tangent, bitangent;
    luminaOrthonormalBasis(normalize(geometricNormal), tangent, bitangent);
    return tangent * (luminaNextFloat(seed) - 0.5) + bitangent * (luminaNextFloat(seed) - 0.5);
}

uint luminaFaceIndex(vec3 n) {
    vec3 a = abs(n);
    return a.x >= a.y && a.x >= a.z ? (n.x >= 0.0 ? 0u : 1u) : (a.y >= a.z ? (n.y >= 0.0 ? 2u : 3u) : (n.z >= 0.0 ? 4u : 5u));
}

int luminaCellEntryHashed(uint h, bool insert);

int luminaCellEntry(vec3 position, vec3 geometricNormal, bool insert) {
    vec3 n = normalize(geometricNormal);
    ivec3 block = ivec3(floor(position - n * 0.01)) + sceneData.xyz * 16;
    return luminaCellEntryHashed(luminaBlockHash(block) ^ luminaLightHash(luminaFaceIndex(n) + 1u), insert);
}

// NEE-AT's screen tiles, kept in world space: a cell is sized to cover about 8x8 pixels at the surface's
// distance (power-of-two sizes from 1/8 to 16 blocks), keyed by its world position, size and facing. Lists stay
// attached to surfaces, so moving or turning the camera needs no reprojection. Shares the cell hash table.
int luminaScreenCellEntry(vec3 position, vec3 geometricNormal, float pixelFootprint, inout uint seed, bool insert) {
    vec3 n = normalize(geometricNormal);
    int level = clamp(int(round(log2(max(pixelFootprint * 8.0, 1.0e-6)))), -3, 4);
    float size = exp2(float(level));
    vec3 tangent, bitangent;
    luminaOrthonormalBasis(n, tangent, bitangent);
    vec3 jitter = (uint(lightParams.x) & LL_DEBUG_NO_CELL_JITTER) != 0u ? vec3(0.0)
        : (tangent * (luminaNextFloat(seed) - 0.5) + bitangent * (luminaNextFloat(seed) - 0.5)) * size;
    ivec3 anchor = level >= 0 ? (sceneData.xyz * 16) >> level : (sceneData.xyz * 16) << (-level);
    ivec3 cell = ivec3(floor((position + jitter - n * 0.01) / size)) + anchor;
    uint h = luminaBlockHash(cell) ^ luminaLightHash(luminaFaceIndex(n) + 1u + uint(level + 8) * 8u + 0x100u);
    return luminaCellEntryHashed(h, insert);
}

int luminaCellEntryHashed(uint h, bool insert) {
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

uint llPickSeed = 0u; // set per vertex by luminaSetPickSeed while the shared pick is on

void luminaSetPickSeed(ivec2 pixel, int depth) {
    uint shift = luminaPickTileShift();
    llPickSeed = luminaLightHash(uint(pixel.x >> shift) * 0x9E3779B9u ^ uint(pixel.y >> shift) * 0x85EBCA6Bu
        ^ uint(samplingInfo.y) * 0xC2B2AE35u ^ uint(depth + 1) * 0x27D4EB2Fu);
}

struct LuminaLightNee {
    vec3 radiance;
    uint light;   // picked light (LL_NO_LIGHT: NEE did not run)
    float score;  // visibility-aware conditional-light contribution, with reservoir correction in RIS mode
};

#include "learned_lights_surface.glsl"

// One NEE sample at a non-delta vertex: the sun or one block light. entry/beta: the list to mix in (entry < 0:
// global only). Both kinds share one visibility query call, so a warp whose lanes picked different kinds traverses
// once, not once per kind; only block lights add a short nearest-hit query across their emissive bounds.
LuminaLightNee luminaLearnedLightNee(int entry, float beta, int vertexDepth, vec3 position, vec3 shadingNormal,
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
    // Keep the original operations and random sequence intact when both experiments are off.
    bool surface = luminaSurfaceNeeAtDepth(vertexDepth);
    if (surface || luminaNeeCandidates() > 1) {
        if (surface && luminaNeeCandidates() == 1) {
            return luminaSurfaceLightNee(entry, beta, position, shadingNormal, geometricNormal, outgoing, material,
                inMedium, mediumIsWater, mediumColor, maxDistance, coneWidth, coneSpread, bsdfSampleCount,
                neeChoice, blockLightIntensity, seed);
        }
        return luminaCandidateLightNee(entry, beta, surface, position, shadingNormal, geometricNormal, outgoing, material,
            inMedium, mediumIsWater, mediumColor, maxDistance, coneWidth, coneSpread, bsdfSampleCount,
            neeChoice, blockLightIntensity, seed);
    }

    // Shared pick: every pixel of a 2^n tile draws the same list/global choice, so lanes sharing a list aim at the
    // same light and their rays traverse the same BVH nodes. Each pixel's own estimate stays unbiased.
    bool sharedPick = luminaPickTileShift() != 0u;
    uint pickSeed = sharedPick ? llPickSeed : seed;
    uint light = luminaNextFloat(pickSeed) < beta
        ? luminaListSample(entry, luminaNextFloat(pickSeed)) : luminaGlobalLightSample(luminaNextFloat(pickSeed));
    if (!sharedPick) seed = pickSeed;
    bool sun = light == LL_SUN_LIGHT;
    if (!sun && light >= lightWords[LL_HDR_LIGHT_COUNT]) return result;
    result.light = light;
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
        vec3 axis;
        float oneMinusCos;
        luminaLightCone(l, position, axis, oneMinusCos);
        direction = luminaSampleLightCone(axis, oneMinusCos, seed);
        lightPdf = luminaLightConePdf(axis, oneMinusCos, direction);
        traceTo = 0.0;
    }
    float cosine = dot(shadingNormal, direction);
    // Same domain as BSDF continuation, which rejects these directions.
    if (!(lightPdf > 0.0) || cosine <= 1.0e-8 || dot(geometricNormal, direction) <= 1.0e-4) return result;
    vec3 bsdf = luminaEvaluateBsdf(material, shadingNormal, outgoing, direction);
    if (!luminaFinite(bsdf) || dot(bsdf, bsdf) <= 1.0e-16) return result;

    vec3 origin = luminaOffsetRayOrigin(position, geometricNormal, direction);
    if (!sun) {
        // Same answer as "the BSDF ray's nearest hit belongs to the light cell": nothing before the emissive
        // bounds (first-hit occlusion), then a nearest-hit query only across the bounds finds the emitter.
        vec3 cellOrigin = vec3(l.cell - sceneData.xyz * 16);
        vec3 inverse = 1.0 / direction;
        vec3 t0 = (cellOrigin + l.boundsMin - LL_BOUNDS_MARGIN - origin) * inverse;
        vec3 t1 = (cellOrigin + l.boundsMax + LL_BOUNDS_MARGIN - origin) * inverse;
        vec3 near = min(t0, t1);
        vec3 far = max(t0, t1);
        float enter = max(max(near.x, near.y), max(near.z, 0.0));
        boxExit = min(min(far.x, far.y), min(far.z, maxDistance));
        if (!(boxExit > enter) || (uint(lightParams.x) & LL_DEBUG_NO_NEE_TRACE) != 0u) return result;
        traceTo = max(enter - LL_BOUNDS_MARGIN, 0.0);
    }
    vec3 transmission = vec3(1.0);
    if (traceTo > 0.0 && !luminaTraceVisibility(origin, direction, traceTo, !sun, transmission)) return result;

    vec3 emitted;
    if (sun) {
        float radius = celestialParams.z > 1.0e-5 ? celestialParams.z : 0.00465;
        emitted = luminaSunDiskRadiance(direction, sunDirection.xyz, celestialParams.x, radius) * transmission;
    } else {
        LuminaBounceHit hit;
        if (!luminaRayQueryNearestMaterial(origin + direction * traceTo, direction, boxExit - traceTo + LL_BOUNDS_MARGIN,
            coneWidth + traceTo * coneSpread, coneSpread, hit)) return result;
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

    vec3 unweighted = bsdf * cosine * emitted / lightPdf;
    float weight = luminaPowerHeuristic(select * lightPdf,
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
    // RIS estimates the original proposal's MIS-partitioned integral; this is NOT the winner's marginal PDF.
    if (luminaSurfaceNee() && (path.lightEntry == -2 || (path.lightEntry >= 0 && (path.lightEntry & 0x40000000) != 0))) {
        int entry = path.lightEntry == -2 ? -1 : path.lightEntry & ~0x40000000;
        float lightPdf = path.neeChoice * luminaLightSelectPdf(entry, path.lightBeta, light)
            * luminaEmitterSurfacePdf(light, l, path.lightVertex, path.direction);
        return luminaPowerHeuristic(path.previousBsdfPdf, lightPdf);
    }
    vec3 axis;
    float oneMinusCos;
    luminaLightCone(l, path.lightVertex, axis, oneMinusCos);
    float lightPdf = path.neeChoice * luminaLightSelectPdf(path.lightEntry, path.lightBeta, light)
        * luminaLightConePdf(axis, oneMinusCos, path.direction);
    return luminaPowerHeuristic(path.previousBsdfPdf, lightPdf);
}

// The strategy this vertex's NEE used; a BSDF hit from here is weighted against it.
void luminaRememberLightVertex(inout PathState path, int entry, vec3 position, int trainEntry, float trainWeight,
    float neeChoice, int vertexDepth) {
    path.neeChoice = neeChoice;
    path.lightEntry = entry;
    path.lightBeta = entry >= 0 ? luminaLightBeta() : 0.0;
    path.lightVertex = position;
    path.lightTrainEntry = trainEntry;
    path.lightTrainWeight = trainWeight;
    path.sunSelect = neeChoice * luminaLightSelectPdf(entry, path.lightBeta, LL_SUN_LIGHT);
    // Remember this vertex's proposal even when the next vertex crosses surfaceNeeDepth.
    // No extra path field/array or float rounding: word offsets occupy fewer than 30 bits.
    if (luminaSurfaceNeeAtDepth(vertexDepth)) path.lightEntry = entry >= 0 ? entry | 0x40000000 : -2;
}

#endif
