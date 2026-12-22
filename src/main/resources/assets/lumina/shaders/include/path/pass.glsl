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

const uint PRIMARY_GEOM_FLAGS = 0u;
const uint PRIMARY_PRIM = 1u;
const uint PRIMARY_BARY = 2u;
const uint PRIMARY_T = 3u;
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
const uint SHADOW_HAS_LIST_HIT = 1u << 4u;
const uint SHADOW_LIST_IS_LISTED = 1u << 5u;
const uint SHADOW_LIST_UNLISTED_TRAIN = 1u << 6u;
const uint SHADOW_LIST_SLOT_SHIFT = 8u;
const uint SHADOW_LIST_SLOT_MASK = 0xFu;
const uint SHADOW_CELL_SHIFT = 16u;

bool aliveThroughput(vec3 tp) {
    return finiteVec3(tp) && max(max(tp.r, tp.g), tp.b) > 0.0;
}

const uint PRIMARY_RECORD_WORDS = 13u;
const uint SHADOW_JOB_VECS = 4u;
const uint CONT_RAY_VECS = 3u;
const uint RAYS_PER_PIXEL = 2u;
const uint SHADOW_QUEUE_WORDS = PRIMARY_RECORD_WORDS;
const uint CAMERA_QUEUE_WORDS = SHADOW_QUEUE_WORDS + SHADOW_JOB_VECS * 4u;
const uint ACCUM_WORDS = CAMERA_QUEUE_WORDS + RAYS_PER_PIXEL * CONT_RAY_VECS * 4u;
const uint ARGS_WORDS = ACCUM_WORDS + 3u;
const uint TEACH_COUNT_WORD = 72u;
const uint TEACH_TABLE_WORD = 76u;
const uint TEACH_WORDS = 3u;
const uint TEACH_NONE = 0xFFFFFFFFu;

uint queueBaseU4(uint stride, uint queueIndex) { return queueIndex == 0u ? (CAMERA_QUEUE_WORDS * stride) >> 2u : 0u; }
uint primaryShadowQueueBaseU4(uint stride) { return (SHADOW_QUEUE_WORDS * stride) >> 2u; }
uint accumBaseU32(uint stride) { return ACCUM_WORDS * stride; }
uint argsCountWord(uint stride, uint hopIndex) { return ARGS_WORDS * stride + hopIndex * 4u; }
uint primaryShadowArgsGroupWord(uint stride) { return ARGS_WORDS * stride + 68u; }
uint primaryShadowArgsCountWord(uint stride) { return primaryShadowArgsGroupWord(stride) + 3u; }

uint linearPixelIndex(ivec2 px, ivec2 sz) {
    return uint(px.y) * uint(sz.x) + uint(px.x);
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
    uint stride, uint slot, vec3 hitPos, vec3 dir, vec3 tp, float coneW, uint seed, float reflLum, float glassD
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
}

void loadDielectricSide(
    uint stride, uint slot, out vec3 hitPos, out vec3 dir, out vec3 tp, out float coneW,
    out uint seed, out float reflLum, out float glassD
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
}

struct ContinuationRay {
    uvec4 w0;
    uvec4 w1;
    uvec4 w2;
};

ContinuationRay emptyContinuationRay() {
    return ContinuationRay(uvec4(0u), uvec4(0u), uvec4(0u));
}

ContinuationRay packContinuationRay(
    ivec2 pixel, vec3 origin, vec3 dir, vec3 tp, float coneWidth, float coneSpread, uint seed,
    int bounceLimit, int diffuseEvents, bool inMedium, bool primarySurface, bool trackSpecular,
    uint lightCell, bool lightMis, uint teachSlot, float bsdfPdf, float remaining, float glassDepth, uint lightLevel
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
            floatBitsToUint(bsdfPdf),
            remainingHalf | ((lightLevel & 0xFFu) << 16u) | ((teachSlot >> 16u) << 24u),
            spreadHalf | ((trackSpecular ? glassHalf : teachSlot & 0xFFFFu) << 16u)
        )
    );
}

struct ShadowJob {
    uvec4 w0;
    uvec4 w1;
    uvec4 w2;
    uvec4 w3;
};

ShadowJob emptyShadowJob() {
    return ShadowJob(uvec4(0u), uvec4(0u), uvec4(0u), uvec4(0u));
}

ShadowJob packShadowJob(
    ivec2 pixel, vec3 origin, vec3 dir, vec3 unshadowed, float dist,
    bool inMedium, bool inWater, bool distant,
    bool hasIrrTeach, bool hasListHit, bool listIsListed, bool listUnlistedTrain,
    uint listedSlot, uint cell, uint packedLight, uint irrCell, vec3 teachPayload, float listRatio
) {
    bool needsW3 = hasIrrTeach || hasListHit;
    uint flags = (inMedium ? SHADOW_IN_MEDIUM : 0u)
        | (inWater ? SHADOW_IN_WATER : 0u)
        | (distant ? SHADOW_DISTANT : 0u)
        | (hasIrrTeach ? SHADOW_HAS_IRR_TEACH : 0u)
        | (hasListHit ? SHADOW_HAS_LIST_HIT : 0u)
        | (listIsListed ? SHADOW_LIST_IS_LISTED | ((listedSlot & SHADOW_LIST_SLOT_MASK) << SHADOW_LIST_SLOT_SHIFT) : 0u)
        | (listUnlistedTrain ? SHADOW_LIST_UNLISTED_TRAIN : 0u)
        | (needsW3 ? ((cell & 0xFFFFu) << SHADOW_CELL_SHIFT) : 0u);
    return ShadowJob(
        uvec4(uint(pixel.x) | (uint(pixel.y) << 16u), floatBitsToUint(origin)),
        uvec4(encodeOctDirection(dir), floatBitsToUint(unshadowed)),
        uvec4(floatBitsToUint(dist), flags, packedLight, irrCell),
        uvec4(floatBitsToUint(teachPayload), floatBitsToUint(listRatio))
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
        if ((job.w2.y & (SHADOW_HAS_IRR_TEACH | SHADOW_HAS_LIST_HIT)) != 0u) primaryHits4[idx + 3u] = job.w3;
    }
}
#endif

#endif
