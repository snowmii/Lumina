#ifndef LUMINA_PATH_PASS_GLSL
#define LUMINA_PATH_PASS_GLSL

#include "core/settings.glsl"
#include "scene/geometry.glsl"

// Feature mode bitmask, specialised at pipeline creation; each flag below is a compile-time constant.
layout(constant_id = 0) const uint atMode = 0u;
const uint MODE_NEE = 1u << 0;
const uint MODE_RR_GUIDES = 1u << 1;
const uint MODE_NO_BOUNCES = 1u << 9;
const uint MODE_BOUNCE_NEE = 1u << 10;
const uint MODE_MULTI_SAMPLE = 1u << 12;
const uint MODE_RELIEF = 1u << 14;
const uint MODE_REFLECTION_PASS = 1u << 15;

const bool neeEnabled = (atMode & MODE_NEE) != 0u;
const bool rrGuides = (atMode & MODE_RR_GUIDES) != 0u;
const bool noBounces = (atMode & MODE_NO_BOUNCES) != 0u;
const bool bounceNee = (atMode & MODE_BOUNCE_NEE) != 0u;
const bool multiSample = (atMode & MODE_MULTI_SAMPLE) != 0u;
const bool reliefEnabled = (atMode & MODE_RELIEF) != 0u;
const bool reflectionPass = (atMode & MODE_REFLECTION_PASS) != 0u;

layout(push_constant) uniform PathStep {
    uint pathStep;
};

// Path output colour.
#ifdef OUTPUT_COLOR_RW
layout(set = 0, binding = 4, rgba16f) uniform image2D outputColor;
#else
layout(set = 0, binding = 4, rgba16f) uniform writeonly image2D outputColor;
#endif
// Denoiser guide outputs: normal, diffuse, specular albedo, depth, specular hit distance and bias mask.
layout(set = 0, binding = 17, rgba16f) uniform writeonly image2D outputNormal;
layout(set = 0, binding = 18, rgba16f) uniform writeonly image2D outputDiffuse;
layout(set = 0, binding = 19, rgba16f) uniform writeonly image2D outputSpecular;
layout(set = 0, binding = 20, r32f) uniform writeonly image2D outputDepth;
// Compact per-pixel G-buffer + dielectric side record + continuation queues; tail holds indirect traceArgs.
layout(std430, set = 0, binding = 28) buffer PrimaryHits {
    uint primaryHits[];
};
layout(std430, set = 0, binding = 28) buffer PrimaryHitsVec4 {
    uvec4 primaryHits4[];
};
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
const uint PATH_CROSSINGS_MASK = 0xFu;

const uint CONT_BOUNCE_MASK = 0x1Fu;
const uint CONT_IN_MEDIUM = 1u << 5u;
const uint CONT_DIFFUSE_EVENT = 1u << 6u;
const uint CONT_TRACK_SPECULAR = 1u << 7u;
const uint CONT_HAS_LIGHT_CELL = 1u << 8u;
const uint CONT_CELL_SHIFT = 16u;

// Sample pass index, 0 when not multi-sampling.
uint stepSample() {
    return multiSample ? (pathStep & 0xFFFFu) : 0u;
}

int samplesPerPixel() {
    return multiSample ? max(int(sunDirection.w + 0.5), 1) : 1;
}

// Bounce limits from trace parameters; diffuse bounces never exceed the total.
int totalBounceLimit() {
    return noBounces ? 0 : clamp(int(traceParams.y + 0.5), 0, 16);
}

int diffuseBounceLimit(int totalLimit) {
    return clamp(int(traceParams.z + 0.5), 0, totalLimit);
}

void initCameraRay(ivec2 pixel, ivec2 size, out uint seed, out vec3 eye, out vec3 dir, out float viewDirZ) {
    seed = pixelSeed(
        uvec2(pixel), uint(size.x), uint(samplingInfo.y),
        multiSample ? 0xB41u + stepSample() * 0x1000u : 0xB41u
    );
    vec2 pixelOffset = vec2(0.5);
    bool cameraJittered = (samplingInfo.x & 8) != 0;
    bool centred = cameraJittered || (stepSample() == 0u && overlayDepthEnabled());
    if (multiSample && (samplingInfo.w >= 0 || !centred)) {
        pixelOffset = vec2(nextFloat(seed), nextFloat(seed));
    }
    eye = cameraEye();
    vec3 viewDir = cameraViewDir((vec2(pixel) + pixelOffset) / vec2(size));
    dir = mat3(viewToWorld) * viewDir;
    viewDirZ = viewDir.z;
}

// Pixels are stored in 8x8 tiles so neighbouring threads touch neighbouring memory.
uint paddedPixelCount(ivec2 size) {
    uvec2 tiles = (uvec2(size) + 7u) >> 3u;
    return (tiles.x * tiles.y) << 6u;
}

// Compute-shader equivalent of the tiled pixel index, driven by workgroup ids.
#ifndef LUMINA_RT_RAYGEN
uint workgroupTilePixel() {
    return ((gl_WorkGroupID.y * gl_NumWorkGroups.x + gl_WorkGroupID.x) << 6u) | gl_LocalInvocationIndex;
}
#endif

uint packPixel(ivec2 pixel) {
    return uint(pixel.x) | (uint(pixel.y) << 16u);
}

ivec2 unpackPixel(uint bits) {
    return ivec2(bits & 0xFFFFu, bits >> 16u);
}

uint dielectricSideVec4Base(uint stride) {
    return (5u * stride) >> 2u;
}

uint bounceQueueVec4Base(uint stride) {
    return (13u * stride) >> 2u;
}

uint reflQueueVec4Base(uint stride) {
    return (25u * stride) >> 2u;
}

uint bounceTraceCountWord(uint stride) {
    return 37u * stride;
}

uint reflTraceCountWord(uint stride) {
    return 37u * stride + 4u;
}

void storeDielectricSide(
    uint stride, uint pixelSlot, vec3 hitPos, vec3 dir, vec3 tp, float coneWidth, uint seed, float reflSumLum, float glassDepth
) {
    uint base = dielectricSideVec4Base(stride) + pixelSlot * 2u;
    vec3 clampedTp = clamp(tp, vec3(-65504.0), vec3(65504.0));
    primaryHits4[base] = uvec4(floatBitsToUint(hitPos), encodeOctDirection(dir));
    primaryHits4[base + 1u] = uvec4(
        packHalf2x16(clampedTp.xy),
        packHalf2x16(vec2(clampedTp.z, coneWidth)),
        seed,
        packHalf2x16(vec2(min(reflSumLum, 65504.0), glassDepth))
    );
}

void loadDielectricSide(
    uint stride, uint pixelSlot, out vec3 hitPos, out vec3 dir, out vec3 tp, out float coneWidth,
    out uint seed, out float reflSumLum, out float glassDepth
) {
    uint base = dielectricSideVec4Base(stride) + pixelSlot * 2u;
    uvec4 w0 = primaryHits4[base];
    uvec4 w1 = primaryHits4[base + 1u];
    hitPos = uintBitsToFloat(w0.xyz);
    dir = decodeOctDirection(w0.w);
    vec2 tpZCone = unpackHalf2x16(w1.y);
    tp = vec3(unpackHalf2x16(w1.x), tpZCone.x);
    coneWidth = tpZCone.y;
    seed = w1.z;
    vec2 auxDepth = unpackHalf2x16(w1.w);
    reflSumLum = auxDepth.x;
    glassDepth = auxDepth.y;
}

struct ContinuationRay {
    uvec4 w0;
    uvec4 w1;
    uvec4 w2;
};

ContinuationRay packContinuationRay(
    ivec2 pixel, vec3 origin, vec3 dir, vec3 tp, float coneWidth, uint seed,
    int bounceLimit, bool inMedium, bool diffuseEvent, bool trackSpecular, uint lightCell,
    float bsdfPdf, float specularBase, float glassDepth, float remaining
) {
    vec3 clampedTp = clamp(tp, vec3(-65504.0), vec3(65504.0));
    bool hasCell = lightCell != 0xFFFFFFFFu;
    uint packedState = (uint(clamp(bounceLimit, 0, 31)) & CONT_BOUNCE_MASK)
        | (inMedium ? CONT_IN_MEDIUM : 0u)
        | (diffuseEvent ? CONT_DIFFUSE_EVENT : 0u)
        | (trackSpecular ? CONT_TRACK_SPECULAR : 0u)
        | (hasCell ? (CONT_HAS_LIGHT_CELL | ((lightCell & 0xFFFFu) << CONT_CELL_SHIFT)) : 0u);
    ContinuationRay ray;
    ray.w0 = uvec4(packPixel(pixel), floatBitsToUint(origin));
    ray.w1 = uvec4(
        encodeOctDirection(dir),
        packHalf2x16(clampedTp.xy),
        packHalf2x16(vec2(clampedTp.z, coneWidth)),
        seed
    );
    ray.w2 = uvec4(
        packedState,
        floatBitsToUint(bsdfPdf),
        packHalf2x16(vec2(min(specularBase, SPECULAR_SKY_DISTANCE), glassDepth)),
        floatBitsToUint(remaining)
    );
    return ray;
}

void storeContinuationRay(uint vec4Base, uint entry, ContinuationRay ray) {
    uint base = vec4Base + entry * 3u;
    primaryHits4[base] = ray.w0;
    primaryHits4[base + 1u] = ray.w1;
    primaryHits4[base + 2u] = ray.w2;
}

ContinuationRay loadContinuationRay(uint vec4Base, uint entry) {
    uint base = vec4Base + entry * 3u;
    ContinuationRay ray;
    ray.w0 = primaryHits4[base];
    ray.w1 = primaryHits4[base + 1u];
    ray.w2 = primaryHits4[base + 2u];
    return ray;
}

#endif
