#ifndef LUMINA_PATH_PASS_GLSL
#define LUMINA_PATH_PASS_GLSL

#include "core/settings.glsl"
#include "scene/geometry.glsl"

layout(constant_id = 0) const uint atMode = 0u;

const uint MODE_NEE = 1u << 0;
const uint MODE_RR_GUIDES = 1u << 1;
const uint MODE_REFLECTION_ALWAYS = 1u << 2;
const uint MODE_NO_BOUNCES = 1u << 9;
const uint MODE_BOUNCE_NEE = 1u << 10;
const uint MODE_MULTI_SAMPLE = 1u << 12;
const uint MODE_RELIEF = 1u << 14;
const uint MODE_DEBUG = 1u << 16;
const uint MODE_DEPTH_ONLY = 1u << 17;

const bool neeEnabled = (atMode & MODE_NEE) != 0u;
const bool rrGuides = (atMode & MODE_RR_GUIDES) != 0u;
const bool reflectionAlways = (atMode & MODE_REFLECTION_ALWAYS) != 0u;
const bool noBounces = (atMode & MODE_NO_BOUNCES) != 0u;
const bool bounceNee = (atMode & MODE_BOUNCE_NEE) != 0u;
const bool multiSample = (atMode & MODE_MULTI_SAMPLE) != 0u;
const bool reliefEnabled = (atMode & MODE_RELIEF) != 0u;
const bool debugMode = (atMode & MODE_DEBUG) != 0u;
const bool depthOnly = (atMode & MODE_DEPTH_ONLY) != 0u;

layout(push_constant) uniform PathStep { uint pathStep; };
#ifdef OUTPUT_COLOR_RW
layout(set = 0, binding = 4, rgba16f) uniform image2D outputColor;
#else
layout(set = 0, binding = 4, rgba16f) uniform writeonly image2D outputColor;
#endif
layout(set = 0, binding = 17, rgba16f) uniform writeonly image2D outputNormal;
layout(set = 0, binding = 18, rgba16f) uniform writeonly image2D outputDiffuse;
layout(set = 0, binding = 19, rgba16f) uniform writeonly image2D outputSpecular;
layout(set = 0, binding = 20, r32f) uniform writeonly image2D outputDepth;
layout(std430, set = 0, binding = 28) buffer PrimaryHits { uint primaryHits[]; };
layout(std430, set = 0, binding = 28) buffer PrimaryHitsVec4 { uvec4 primaryHits4[]; };
layout(std430, set = 0, binding = 28) buffer PrimaryHitsFloat { float primaryHitsF[]; };
layout(std430, set = 0, binding = 13) buffer ReferenceStorage { vec4 referenceMean[]; };
layout(set = 0, binding = 29, rgba16f) uniform writeonly image2D specularHitDistance;
layout(set = 0, binding = 30, r8) uniform writeonly image2D outputBiasCurrentColor;

const uint PRIMARY_RELIEF_NORMAL = 4u;

const uint PRIMARY_HIT_CODE_MASK = 0xFFFFFFu;
const uint PATH_IN_MEDIUM = 1u << 24u;
const uint PATH_HAS_REFL_BRANCH = 1u << 25u;
const uint PATH_HAS_RELIEF_NORMAL = 1u << 26u;
const uint PATH_CAMERA_DIELECTRIC = 1u << 27u;
const uint PATH_CAMERA_CROSSINGS_SHIFT = 28u;

const uint CONT_BOUNCE_MASK = 0x1Fu;
const uint CONT_DIFFUSE_SHIFT = 5u;
const uint CONT_DIFFUSE_MASK = 0xFu;
const uint CONT_IN_MEDIUM = 1u << 9u;
const uint CONT_PRIMARY_SURFACE = 1u << 10u;
const uint CONT_TRACK_SPECULAR = 1u << 11u;
const uint CONT_LIGHT_MIS = 1u << 12u;
const uint CONT_TEACH_BOUNCE = 1u << 13u;
const uint CONT_HAS_LIGHT_CELL = 1u << 14u;
const uint CONT_WATER_SUN_GLINT = 1u << 15u;
const uint CONT_CELL_SHIFT = 16u;

const uint SHADOW_IN_MEDIUM = 1u << 0u;
const uint SHADOW_IN_WATER = 1u << 1u;
const uint SHADOW_DISTANT = 1u << 2u;
const uint SHADOW_HAS_IRR_TEACH = 1u << 3u;
const uint SHADOW_TEACHES_LIST = 1u << 4u;
const uint SHADOW_IS_LISTED = 1u << 5u;
const uint SHADOW_LIST_SLOT_SHIFT = 8u;
const uint SHADOW_LIST_SLOT_MASK = 0xFu;
const uint SHADOW_CELL_SHIFT = 16u;

bool aliveThroughput(vec3 tp) {
    return finiteVec3(tp) && max(max(tp.r, tp.g), tp.b) > 0.0;
}

const uint PRIMARY_GLOW_WORD = 13u;
const uint CONT_RAY_VECS = 3u;
const uint RAYS_PER_PIXEL = 2u;
const uint SHADOW_JOB_VECS = 3u;
const uint BOUNCE_NEE_JOB_VECS = 4u;
const uint CAMERA_QUEUE_WORDS = RAYS_PER_PIXEL * CONT_RAY_VECS * 4u;
const uint SHADOW_QUEUE_WORDS = CAMERA_QUEUE_WORDS + RAYS_PER_PIXEL * CONT_RAY_VECS * 4u;
const uint ACCUM_WORDS = SHADOW_QUEUE_WORDS + BOUNCE_NEE_JOB_VECS * 4u;
const uint ARGS_WORDS = ACCUM_WORDS + 3u;
const uint SHADOW_ARGS_GROUP_WORD = 68u;
const uint SHADOW_ARGS_COUNT_WORD = 71u;
const uint BOUNCE_NEE_ARGS_GROUP_WORD = 72u;
const uint BOUNCE_NEE_ARGS_COUNT_WORD = 75u;
const uint TEACH_COUNT_WORD = 76u;
const uint TEACH_TABLE_WORD = 80u;
const uint TEACH_WORDS = 3u;
const uint TEACH_NONE = 0xFFFFFFFFu;

uint queueBaseU4(uint stride, uint queueIndex) { return queueIndex == 0u ? (CAMERA_QUEUE_WORDS * stride) >> 2u : 0u; }
uint shadowQueueBaseU4(uint stride) { return (SHADOW_QUEUE_WORDS * stride) >> 2u; }
uint accumBaseU32(uint stride) { return ACCUM_WORDS * stride; }
uint argsCountWord(uint stride, uint hopIndex) { return ARGS_WORDS * stride + hopIndex * 4u; }
uint shadowArgsGroupWord(uint stride) { return ARGS_WORDS * stride + SHADOW_ARGS_GROUP_WORD; }
uint shadowArgsCountWord(uint stride) { return ARGS_WORDS * stride + SHADOW_ARGS_COUNT_WORD; }
uint bounceNeeArgsGroupWord(uint stride) { return ARGS_WORDS * stride + BOUNCE_NEE_ARGS_GROUP_WORD; }
uint bounceNeeArgsCountWord(uint stride) { return ARGS_WORDS * stride + BOUNCE_NEE_ARGS_COUNT_WORD; }

uint linearPixelIndex(ivec2 px, ivec2 sz) {
    return uint(px.y) * uint(sz.x) + uint(px.x);
}

uint tiledPixelIndex(ivec2 px, ivec2 sz) {
    uint tilesX = (uint(sz.x) + 7u) >> 3u;
    uint tile = (uint(px.y) >> 3u) * tilesX + (uint(px.x) >> 3u);
    return (tile << 6u) | ((uint(px.y) & 7u) << 3u) | (uint(px.x) & 7u);
}

uint packRgb8e8(vec3 c) {
    c = max(c, vec3(0.0));
    float peak = max(c.r, max(c.g, c.b));
    if (!(peak > 0.0) || isinf(peak)) return 0u;
    uint bits = floatBitsToUint(peak);
    int e = int((bits >> 23u) & 0xFFu) - 126;
    if ((bits & 0x7FFFFFu) >= 0x7F8000u) ++e;
    uint be = uint(clamp(e + 128, 9, 255));
    float invScale = uintBitsToFloat((263u - be) << 23u);
    uvec3 q = min(uvec3(c * invScale + 0.5), uvec3(255u));
    return q.r | (q.g << 8u) | (q.b << 16u) | (be << 24u);
}

vec3 unpackRgb8e8(uint p) {
    uint be = p >> 24u;
    if (be == 0u) return vec3(0.0);
    float scale = uintBitsToFloat((be - 9u) << 23u);
    return vec3(p & 0xFFu, (p >> 8u) & 0xFFu, (p >> 16u) & 0xFFu) * scale;
}

vec3 blendReference(uint idx, vec3 mean) {
    if (samplingInfo.w < 0) return mean;
    if (samplingInfo.w > 0) mean = mix(referenceMean[idx].rgb, mean, 1.0 / float(samplingInfo.w + 1));
    referenceMean[idx] = vec4(mean, 1.0);
    return mean;
}

void storeOutputColor(ivec2 px, vec3 c) {
    imageStore(outputColor, px, vec4(clamp(c, vec3(0.0), vec3(HALF_MAX)), 1.0));
}

uint stepSample() { return multiSample ? (pathStep & 0xFFFFu) : 0u; }
int stepHop() { return int((pathStep >> 16u) & 0xFFu); }
int samplesPerPixel() { return multiSample ? max(int(sunDirection.w + 0.5), 1) : 1; }
int totalBounceLimit() { return noBounces ? 0 : clamp(int(traceParams.y + 0.5), 0, 16); }
int diffuseBounceLimit(int totalLimit) { return clamp(int(traceParams.z + 0.5), 0, totalLimit); }

uint paddedPixelCount(ivec2 sz) {
    uvec2 tiles = (uvec2(sz) + 7u) >> 3u;
    return (tiles.x * tiles.y) << 6u;
}

#ifndef LUMINA_RT_RAYGEN
uint workgroupTilePixel() {
    return ((gl_WorkGroupID.y * gl_NumWorkGroups.x + gl_WorkGroupID.x) << 6u) | gl_LocalInvocationIndex;
}
#endif

void initCameraRay(ivec2 pixel, ivec2 size, out uint seed, out vec3 eye, out vec3 dir, out float viewDirZ) {
    uint passTag = multiSample ? 0xB41u + stepSample() * 0x1000u : 0xB41u;
    seed = pixelSeed(uvec2(pixel), uint(size.x), uint(samplingInfo.y), passTag);
    bool centred = (samplingInfo.x & 8) != 0 || (stepSample() == 0u && overlayDepthEnabled());
    vec2 offset = (multiSample && (samplingInfo.w >= 0 || !centred)) ? vec2(nextFloat(seed), nextFloat(seed)) : vec2(0.5);
    eye = cameraEye();
    vec3 vd = cameraViewDir((vec2(pixel) + offset) / vec2(size));
    dir = mat3(viewToWorld) * vd;
    viewDirZ = vd.z;
}

void storeDielectricSide(
    uint stride, uint slot, vec3 hitPos, vec3 dir, vec3 tp, float coneW, uint seed, float reflLum, float glassD,
    vec3 glow
) {
    uint base = ((5u * stride) >> 2u) + slot * 2u;
    vec3 cTp = clamp(tp, vec3(-HALF_MAX), vec3(HALF_MAX));
    primaryHits4[base] = uvec4(floatBitsToUint(hitPos), encodeOctDirection(dir));
    primaryHits4[base + 1u] = uvec4(
        packHalf2x16(cTp.xy),
        packHalf2x16(vec2(cTp.z, coneW)),
        seed,
        packHalf2x16(vec2(min(reflLum, HALF_MAX), glassD))
    );
    vec3 cGlow = min(glow, vec3(HALF_MAX));
    uint glowBase = PRIMARY_GLOW_WORD * stride + slot * 2u;
    primaryHits[glowBase] = packHalf2x16(cGlow.xy);
    primaryHits[glowBase + 1u] = packHalf2x16(vec2(cGlow.z, 0.0));
}

void loadDielectricSide(
    uint stride, uint slot, out vec3 hitPos, out vec3 dir, out vec3 tp, out float coneW,
    out uint seed, out float reflLum, out float glassD, out vec3 glow
) {
    uint base = ((5u * stride) >> 2u) + slot * 2u;
    uvec4 w0 = primaryHits4[base];
    uvec4 w1 = primaryHits4[base + 1u];
    hitPos = uintBitsToFloat(w0.xyz);
    dir = decodeOctDirection(w0.w);
    vec2 tpZCone = unpackHalf2x16(w1.y);
    vec2 auxDepth = unpackHalf2x16(w1.w);
    tp = vec3(unpackHalf2x16(w1.x), tpZCone.x);
    coneW = tpZCone.y;
    seed = w1.z;
    reflLum = auxDepth.x;
    glassD = auxDepth.y;
    uint glowBase = PRIMARY_GLOW_WORD * stride + slot * 2u;
    glow = vec3(unpackHalf2x16(primaryHits[glowBase]), unpackHalf2x16(primaryHits[glowBase + 1u]).x);
}

struct ContinuationRay {
    uvec4 w0;
    uvec4 w1;
    uvec4 w2;
};

ContinuationRay emptyContinuationRay() {
    return ContinuationRay(uvec4(0u), uvec4(0u), uvec4(0u));
}

const uint PDF_BITS = 0xFFFF0000u;

/** Rounds the pdf to its upper half, which keeps its whole exponent: near-mirrors go far past what a half float holds. */
uint packScatter(float pdf, float distanceSince) {
    return ((floatBitsToUint(pdf) + 0x8000u) & PDF_BITS) | packHalf2x16(vec2(min(distanceSince, HALF_MAX), 0.0));
}

vec2 unpackScatter(uint word) {
    return vec2(uintBitsToFloat(word & PDF_BITS), unpackHalf2x16(word).x);
}

ContinuationRay packContinuationRay(
    ivec2 pixel, vec3 origin, vec3 dir, vec3 tp, float coneWidth, float coneSpread, uint seed,
    int bounceLimit, int diffuseEvents, bool inMedium, bool primarySurface, bool trackSpecular,
    uint lightCell, bool lightMis, uint teachSlot, float bsdfPdf, float scatterDistance, float remaining, float glassDepth, uint lightLevel
) {
    vec3 cTp = clamp(tp, vec3(-HALF_MAX), vec3(HALF_MAX));
    uint state = (uint(clamp(bounceLimit, 0, 31)) & CONT_BOUNCE_MASK)
        | ((uint(clamp(diffuseEvents, 0, 15)) & CONT_DIFFUSE_MASK) << CONT_DIFFUSE_SHIFT)
        | (inMedium ? CONT_IN_MEDIUM : 0u)
        | (primarySurface ? CONT_PRIMARY_SURFACE : 0u)
        | (trackSpecular ? CONT_TRACK_SPECULAR : 0u)
        | (lightMis ? CONT_LIGHT_MIS : 0u)
        | (teachSlot != TEACH_NONE ? CONT_TEACH_BOUNCE : 0u)
        | (lightCell != 0xFFFFFFFFu ? CONT_HAS_LIGHT_CELL | ((lightCell & 0xFFFFu) << CONT_CELL_SHIFT) : 0u);
    uint remainingHalf = packHalf2x16(vec2(min(remaining, HALF_MAX), 0.0));
    uint spreadHalf = packHalf2x16(vec2(min(coneSpread, HALF_MAX), 0.0));
    uint glassHalf = packHalf2x16(vec2(glassDepth, 0.0));
    return ContinuationRay(
        uvec4(uint(pixel.x) | (uint(pixel.y) << 16u), floatBitsToUint(origin)),
        uvec4(encodeOctDirection(dir), packHalf2x16(cTp.xy), packHalf2x16(vec2(cTp.z, coneWidth)), seed),
        uvec4(
            state,
            packScatter(bsdfPdf, scatterDistance),
            remainingHalf | ((lightLevel & 0xFFu) << 16u) | ((teachSlot >> 16u) << 24u),
            spreadHalf | ((trackSpecular ? glassHalf : teachSlot & 0xFFFFu) << 16u)
        )
    );
}

struct ShadowJob {
    uvec4 w0;
    uvec4 w1;
    uvec4 w2;
};

ShadowJob emptyShadowJob() {
    return ShadowJob(uvec4(0u), uvec4(0u), uvec4(0u));
}

ShadowJob packShadowJob(
    ivec2 pixel, vec3 origin, vec3 reach, vec3 unshadowed,
    bool inMedium, bool inWater, bool distant,
    bool hasIrrTeach, bool teachesList, bool listed,
    uint listSlot, uint cell, uint packedLight, vec3 taught, float listRatio, float searchRatio
) {
    uint flags = (inMedium ? SHADOW_IN_MEDIUM : 0u)
        | (inWater ? SHADOW_IN_WATER : 0u)
        | (distant ? SHADOW_DISTANT : 0u)
        | (hasIrrTeach ? SHADOW_HAS_IRR_TEACH : 0u)
        | (teachesList ? SHADOW_TEACHES_LIST : 0u)
        | (listed ? SHADOW_IS_LISTED | ((listSlot & SHADOW_LIST_SLOT_MASK) << SHADOW_LIST_SLOT_SHIFT) : 0u)
        | ((hasIrrTeach || teachesList) ? ((cell & 0xFFFFu) << SHADOW_CELL_SHIFT) : 0u);
    return ShadowJob(
        uvec4(floatBitsToUint(origin), floatBitsToUint(reach.x)),
        uvec4(uint(pixel.x) | (uint(pixel.y) << 16u), floatBitsToUint(reach.yz), flags),
        uvec4(packedLight, packRgb8e8(taught), packHalf2x16(vec2(listRatio, searchRatio)), packRgb8e8(unshadowed))
    );
}

const uint BNEE_HAS_CELL = 1u << 0u;
const uint BNEE_TRAIN_SLOT = 1u << 1u;
const uint BNEE_PRIMARY_SURFACE = 1u << 2u;
const uint BNEE_IN_MEDIUM = 1u << 3u;
const uint BNEE_SUBMERGED = 1u << 4u;
const uint BNEE_TEACH_ONLY = 1u << 5u;
const uint BNEE_TEACH_IRR = 1u << 6u;
const uint BNEE_RIDE_IRR = 1u << 7u;

struct BounceNeeJob {
    uvec4 w0;
    uvec4 w1;
    uvec4 w2;
    uvec4 w3;
};

BounceNeeJob emptyBounceNeeJob() {
    return BounceNeeJob(uvec4(0u), uvec4(0u), uvec4(0u), uvec4(0u));
}

BounceNeeJob packBounceNeeJob(
    ivec2 pixel, vec3 pos, vec3 shadingN, vec3 geomN, vec3 outgoing,
    vec3 diffAlbedo, float diffWeight, vec3 specF0, float roughness, float transWeight,
    vec3 preTp, float remaining, uint seed, uint cell, uint lightLevel,
    int preDiff, int bounceLimit, int hop, bool trainSlot, bool primarySurface, bool inMedium, bool submerged,
    bool teachOnly, bool teachIrr, bool rideIrr, uint irrCell, vec3 rideTrans
) {
    uint flags = (cell != 0xFFFFFFFFu ? BNEE_HAS_CELL | ((cell & 0xFFFFu) << 16u) : 0u)
        | (trainSlot ? BNEE_TRAIN_SLOT : 0u)
        | (primarySurface ? BNEE_PRIMARY_SURFACE : 0u)
        | (inMedium ? BNEE_IN_MEDIUM : 0u)
        | (submerged ? BNEE_SUBMERGED : 0u)
        | (teachOnly ? BNEE_TEACH_ONLY : 0u)
        | (teachIrr ? BNEE_TEACH_IRR : 0u)
        | (rideIrr ? BNEE_RIDE_IRR : 0u);
    uint meta = (lightLevel & 0xFFu)
        | ((uint(clamp(preDiff, 0, 15)) & 0xFu) << 8u)
        | ((uint(clamp(bounceLimit, 0, 31)) & 0x1Fu) << 12u)
        | ((uint(clamp(hop, 0, 31)) & 0x1Fu) << 17u);
    return BounceNeeJob(
        uvec4(floatBitsToUint(pos), encodeOctDirection(shadingN)),
        uvec4(
            encodeOctDirection(geomN),
            encodeOctDirection(outgoing),
            packUnorm4x8(vec4(clamp(diffAlbedo, 0.0, 1.0), clamp(diffWeight, 0.0, 1.0))),
            packUnorm4x8(vec4(clamp(specF0, 0.0, 1.0), clamp(roughness, 0.0, 1.0)))
        ),
        uvec4(uint(pixel.x) | (uint(pixel.y) << 16u), seed, packRgb8e8(preTp), flags),
        uvec4(
            packHalf2x16(vec2(min(remaining, HALF_MAX), clamp(transWeight, 0.0, 1.0))),
            meta,
            irrCell,
            rideIrr ? packRgb8e8(rideTrans) : 0u
        )
    );
}

#ifndef PATH_NO_QUEUE_APPEND
void appendContinuationRay(bool emit, ContinuationRay ray, uint countWord, uint queueBase) {
    if (noBounces) return;
    uvec4 ballot = subgroupBallot(emit);
    uint count = subgroupBallotBitCount(ballot);
    if (count == 0u) return;
    uint base = subgroupElect() ? atomicAdd(primaryHits[countWord], count) : 0u;
    uint entry = subgroupBroadcastFirst(base) + subgroupBallotExclusiveBitCount(ballot);
    if (emit) {
        uint idx = queueBase + entry * CONT_RAY_VECS;
        primaryHits4[idx] = ray.w0;
        primaryHits4[idx + 1u] = ray.w1;
        primaryHits4[idx + 2u] = ray.w2;
    }
}

void appendShadowJob(bool emit, ShadowJob job, uint groupWord, uint queueBase) {
    if (!neeEnabled || noBounces) return;
    uvec4 ballot = subgroupBallot(emit);
    uint count = subgroupBallotBitCount(ballot);
    if (count == 0u) return;
    uint countWord = groupWord + 3u;
    uint base = 0u;
    if (subgroupElect()) {
        base = atomicAdd(primaryHits[countWord], count);
        atomicMax(primaryHits[groupWord], (base + count + 63u) >> 6u);
    }
    uint entry = subgroupBroadcastFirst(base) + subgroupBallotExclusiveBitCount(ballot);
    if (emit) {
        uint idx = queueBase + entry * SHADOW_JOB_VECS;
        primaryHits4[idx] = job.w0;
        primaryHits4[idx + 1u] = job.w1;
        primaryHits4[idx + 2u] = job.w2;
    }
}

void appendBounceNeeJob(bool emit, BounceNeeJob job, uint stride) {
    if (!neeEnabled || !bounceNee || noBounces) return;
    uvec4 ballot = subgroupBallot(emit);
    uint count = subgroupBallotBitCount(ballot);
    if (count == 0u) return;
    uint groupWord = bounceNeeArgsGroupWord(stride);
    uint countWord = bounceNeeArgsCountWord(stride);
    uint base = 0u;
    if (subgroupElect()) {
        base = atomicAdd(primaryHits[countWord], count);
        uint clamped = min(base + count, stride);
        atomicMax(primaryHits[groupWord], (clamped + 63u) >> 6u);
    }
    uint entry = subgroupBroadcastFirst(base) + subgroupBallotExclusiveBitCount(ballot);
    if (emit && entry < stride) {
        uint idx = shadowQueueBaseU4(stride) + entry * BOUNCE_NEE_JOB_VECS;
        primaryHits4[idx] = job.w0;
        primaryHits4[idx + 1u] = job.w1;
        primaryHits4[idx + 2u] = job.w2;
        primaryHits4[idx + 3u] = job.w3;
    }
}
#endif

#endif
