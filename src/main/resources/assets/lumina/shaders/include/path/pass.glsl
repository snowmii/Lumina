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
const uint MODE_REFLECTION_PASS = 1u << 15;
const uint MODE_DEBUG = 1u << 16;
const uint MODE_DEPTH_ONLY = 1u << 17;

const bool neeEnabled = (atMode & MODE_NEE) != 0u;
const bool rrGuides = (atMode & MODE_RR_GUIDES) != 0u;
const bool reflectionAlways = (atMode & MODE_REFLECTION_ALWAYS) != 0u;
const bool noBounces = (atMode & MODE_NO_BOUNCES) != 0u;
const bool bounceNee = (atMode & MODE_BOUNCE_NEE) != 0u;
const bool multiSample = (atMode & MODE_MULTI_SAMPLE) != 0u;
const bool reliefEnabled = (atMode & MODE_RELIEF) != 0u;
const bool reflectionPass = (atMode & MODE_REFLECTION_PASS) != 0u;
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
const uint CONT_IN_MEDIUM = 1u << 5u;
const uint CONT_DIFFUSE_EVENT = 1u << 6u;
const uint CONT_TRACK_SPECULAR = 1u << 7u;
const uint CONT_HAS_LIGHT_CELL = 1u << 8u;
const uint CONT_TEACH_BOUNCE = 1u << 9u;
const uint CONT_LIGHT_MIS = 1u << 10u;
const uint CONT_CELL_SHIFT = 16u;

uint stepSample() { return multiSample ? (pathStep & 0xFFFFu) : 0u; }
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

ContinuationRay packContinuationRay(
    ivec2 pixel, vec3 origin, vec3 dir, vec3 tp, float coneWidth, uint seed,
    int bounceLimit, bool inMedium, bool diffuseEvent, bool trackSpecular, uint lightCell, bool lightMis, bool teachBounce,
    float scatterPdf, float specularBase, float glassDepth, float taughtY, float teachFraction, float remaining
) {
    vec3 cTp = clamp(tp, vec3(-HALF_MAX), vec3(HALF_MAX));
    uint state = (uint(clamp(bounceLimit, 0, 31)) & CONT_BOUNCE_MASK)
        | (inMedium ? CONT_IN_MEDIUM : 0u)
        | (diffuseEvent ? CONT_DIFFUSE_EVENT : 0u)
        | (trackSpecular ? CONT_TRACK_SPECULAR : 0u)
        | (lightMis ? CONT_LIGHT_MIS : 0u)
        | (teachBounce ? CONT_TEACH_BOUNCE : 0u)
        | (lightCell != 0xFFFFFFFFu ? CONT_HAS_LIGHT_CELL | ((lightCell & 0xFFFFu) << CONT_CELL_SHIFT) : 0u);
    uint auxWord = trackSpecular
        ? packHalf2x16(vec2(min(specularBase, SPECULAR_SKY_DISTANCE), glassDepth))
        : packHalf2x16(vec2(min(taughtY, HALF_MAX), teachFraction));
    return ContinuationRay(
        uvec4(uint(pixel.x) | (uint(pixel.y) << 16u), floatBitsToUint(origin)),
        uvec4(encodeOctDirection(dir), packHalf2x16(cTp.xy), packHalf2x16(vec2(cTp.z, coneWidth)), seed),
        uvec4(
            state,
            floatBitsToUint(scatterPdf),
            auxWord,
            floatBitsToUint(remaining)
        )
    );
}

#ifndef LUMINA_RT_RAYGEN
void appendContinuationRay(bool emit, ContinuationRay ray, uint countWord, uint queueBase) {
    if (noBounces) return;
    uvec4 ballot = subgroupBallot(emit);
    uint count = subgroupBallotBitCount(ballot);
    if (count == 0u) return;
    uint base = subgroupElect() ? atomicAdd(primaryHits[countWord], count) : 0u;
    uint entry = subgroupBroadcastFirst(base) + subgroupBallotExclusiveBitCount(ballot);
    if (emit) {
        uint idx = queueBase + entry * 3u;
        primaryHits4[idx] = ray.w0;
        primaryHits4[idx + 1u] = ray.w1;
        primaryHits4[idx + 2u] = ray.w2;
    }
}
#endif

#endif
