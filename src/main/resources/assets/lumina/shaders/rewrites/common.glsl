#ifndef LUMINA_REWRITE_COMMON_GLSL
#define LUMINA_REWRITE_COMMON_GLSL

#include "material.glsl"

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

// Per-frame camera, sun, sampling and reprojection parameters.
layout(set = 0, binding = 0) uniform PathSettings {
    vec4 traceParams;
    mat4 viewToWorld;
    mat4 projection;
    ivec4 sceneData;
    vec4 cameraOffset;
    ivec4 samplingInfo;
    vec4 viewEyeOffset;
    vec4 sunDirection;
    vec4 celestialParams;
    mat4 specularReprojection;
    ivec4 lightParams;
    mat4 feedbackReprojection;
    mat4 inverseProjection;
    vec4 cameraDelta;
};

// Output color image and top-level acceleration structure for the whole scene.
#ifdef OUTPUT_COLOR_RW
layout(set = 0, binding = 4, rgba16f) uniform image2D outputColor;
#else
layout(set = 0, binding = 4, rgba16f) uniform writeonly image2D outputColor;
#endif
layout(set = 0, binding = 5) uniform accelerationStructureEXT sceneTlas;

// Per-triangle data: packed UVs + flags (uvFlags) and packed normal/tangent/tint (frame). Read through a buffer address.
struct TriangleRecord {
    uvec4 uvFlags;
    uvec4 frame;
};

layout(buffer_reference, std430, buffer_reference_align = 32) readonly buffer TriangleRecordBuffer {
    TriangleRecord records[];
};

// Per-geometry table entry: where its triangle records live, texture, light base, quad count and GEOM_* flags.
struct GeometryInfo {
    uvec2 recordsAddress;
    uint textureIndex;
    uint lightBase;
    uint quadCount;
    uint flags;
};
const uint GEOM_INDEXED_TEXTURE = 1u;
const uint GEOM_VERTEX_ALPHA = 2u;
const uint GEOM_GRAYSCALE = 4u;
const uint GEOM_MATERIAL_TEXTURES = 8u;
const uint GEOM_PARTICLE = 16u;

// Bit layout of TriangleRecord.uvFlags.w (relief, thickness, water, rain corners, feature material/texture).
const uint TRI_FLAG_LEFT_HANDED = 8u;
const uint TRI_FLAG_GLASS_SEAM = 16u;
const uint TRI_FLAG_THIN = 32u;
const uint TRI_RELIEF_OPEN_SHIFT = 6u;
const uint TRI_RELIEF_OPEN_MASK = 15u;
const uint TRI_THICKNESS_SHIFT = 8u;
const uint TRI_THICKNESS_MASK = 15u;
const uint TRI_THICKNESS_PANE = 1u;
const uint TRI_RELIEF_MODE_SHIFT = 10u;
const uint TRI_RELIEF_MODE_MASK = 3u;
const uint TRI_FLAG_TANGENT = 4096u;
const uint TRI_FLAG_SUBMERGED = 1u << 13u;
const uint TRI_FLAG_QUAD_SECOND_TRI = 1u << 14u;
const uint TRI_FLAG_WATER = 1u << 15u;
const uint TRI_RAIN_SHIFT = 16u;
const uint TRI_FEATURE_MATERIAL_SHIFT = 4u;
const uint TRI_FEATURE_MATERIAL_MASK = 255u;
const uint TRI_FEATURE_TEXTURE_SHIFT = 16u;

// Block texture array, geometry table and PBR material atlas with its lookup map.
layout(set = 0, binding = 6) uniform sampler tracerTextureSampler;
layout(set = 1, binding = 0) uniform texture2D textures[];

layout(std430, set = 0, binding = 7) readonly buffer GeometryTable {
    GeometryInfo geometry[];
};

layout(set = 0, binding = 10) uniform sampler2DArray materialAtlas;
layout(set = 0, binding = 11) uniform sampler2D materialLookup;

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

// TLAS instance custom index: feature-geometry flag plus geometry table index; ray masks select what each ray class can hit.
const uint CUSTOM_INDEX_FEATURE_FLAG = 1u << 23;
const uint CUSTOM_INDEX_GEOM_MASK = CUSTOM_INDEX_FEATURE_FLAG - 1u;

const uint INSTANCE_MASK_PROXY = 0x20u;
const uint INSTANCE_MASK_BOUNCE = 0xFFu & ~INSTANCE_MASK_PROXY;

const uint PRIMARY_GEOM_FLAGS = 0u;
const uint PRIMARY_PRIM = 1u;
const uint PRIMARY_BARY = 2u;
const uint PRIMARY_T = 3u;
const uint PRIMARY_RELIEF_NORMAL = 4u;
const uint PRIMARY_HIT_CODE_MASK = 0xFFFFFFu;
const uint PATH_CODE_MISS = 0xFFFFFFu;
const uint PATH_CODE_PROXY = 0xFFFFFEu;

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

const uint NO_RELIEF_NORMAL = 0x80008000u;
const float MAX_RELIEF_DEPTH = 0.5;

// Material lookup texture header validation and offset encoding.
const uint LOOKUP_HEADER_TAG = 167u;
const uint LOOKUP_MAX_LOG2_DIM = 14u;
const int LOOKUP_OFFSET_BIAS = 32768;

// Defaults used for blocks without material data, and water absorption per block (Beer-Lambert, per RGB channel).
const float FLAT_NORMAL_BYTE = 128.0 / 255.0;
const float DEFAULT_DIELECTRIC = 10.0 / 255.0;
const float DEFAULT_POROSITY = (128.0 + 19.0) / 255.0;
const vec3 WATER_ABSORPTION = vec3(0.035, 0.005, 0.001);

// Alpha thresholds for visibility, cutout and opaque classification.
const float VISIBLE_ALPHA = 0.01;
const float CUTOUT_ALPHA = 0.5;
const float FEATURE_OPAQUE_ALPHA = 127.0 / 255.0;
const float GLASS_OPAQUE_ALPHA = 0.99;

// Debug visualisation selectors.
const uint DEBUG_VIEW_OFF = 0u;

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

bool russianRouletteEnabled() {
    return (samplingInfo.z & 8) != 0;
}

// Debug view id lives in bits 8..15 of samplingInfo.z.
uint activeDebugView() {
    return (uint(samplingInfo.z) >> 8u) & 0xFFu;
}

bool overlayDepthEnabled() {
    return (samplingInfo.z & 32) != 0;
}

bool cameraJittered() {
    return (samplingInfo.x & 8) != 0;
}

bool finiteVec3(vec3 v) {
    return !any(isnan(v)) && !any(isinf(v));
}

// Camera eye in world space (offset plus per-eye shift).
vec3 cameraEye() {
    return cameraOffset.xyz + mat3(viewToWorld) * viewEyeOffset.xyz;
}

// World-space view ray through uv: unproject the far-plane point and subtract the eye offset.
vec3 cameraViewDir(vec2 uv) {
    vec2 ndc = uv * 2.0 - 1.0;
    vec4 vp = inverseProjection * vec4(ndc, 1.0, 1.0);
    return normalize(vp.xyz - viewEyeOffset.xyz * vp.w);
}

bool cameraInWater() {
    return (samplingInfo.z & 16) != 0;
}

// Ray cone spread per unit distance: angular size of one pixel using the tighter axis.
float cameraConeSpread(ivec2 size) {
    return max(
        2.0 / (abs(projection[0][0]) * float(size.x)),
        2.0 / (abs(projection[1][1]) * float(size.y))
    );
}

void initCameraRay(ivec2 pixel, ivec2 size, out uint seed, out vec3 eye, out vec3 dir, out float viewDirZ) {
    seed = pixelSeed(
        uvec2(pixel), uint(size.x), uint(samplingInfo.y),
        multiSample ? 0xB41u + stepSample() * 0x1000u : 0xB41u
    );
    vec2 pixelOffset = vec2(0.5);
    bool centred = cameraJittered() || (stepSample() == 0u && overlayDepthEnabled());
    if (multiSample && (samplingInfo.w >= 0 || !centred)) {
        pixelOffset = vec2(nextFloat(seed), nextFloat(seed));
    }
    eye = cameraEye();
    vec3 viewDir = cameraViewDir((vec2(pixel) + pixelOffset) / vec2(size));
    dir = mat3(viewToWorld) * viewDir;
    viewDirZ = viewDir.z;
}

// Standard sRGB electro-optical transfer function.
vec3 srgbToLinear(vec3 c) {
    bvec3 cutoff = lessThanEqual(c, vec3(0.04045));
    return mix(pow((c + 0.055) / 1.055, vec3(2.4)), c / 12.92, cutoff);
}

// Sample the block atlas (texture 0) at LOD 0.
vec4 blockTexel(vec2 uv) {
    return textureLod(sampler2D(textures[0], tracerTextureSampler), uv, 0.0);
}

// Feature geometry: merge geometry flags with per-triangle material flags, then sample and tint its texture.
uint featureMaterialFlags(GeometryInfo geom, uint recordFlags) {
    return geom.flags | ((recordFlags >> TRI_FEATURE_MATERIAL_SHIFT) & TRI_FEATURE_MATERIAL_MASK);
}

vec4 featureTexel(uint recordFlags, uint matFlags, vec2 uv) {
    uint texIndex = recordFlags >> TRI_FEATURE_TEXTURE_SHIFT;
    vec4 texel = textureLod(
        nonuniformEXT(sampler2D(textures[nonuniformEXT(texIndex)], tracerTextureSampler)), uv, 0.0);
    return (matFlags & GEOM_GRAYSCALE) != 0u ? vec4(vec3(1.0), texel.r) : texel;
}

vec4 featureColor(TriangleRecord rec, uint matFlags, vec2 uv) {
    vec4 tint = unpackUnorm4x8(rec.frame.z);
    if ((matFlags & GEOM_VERTEX_ALPHA) == 0u) tint.a = 1.0;
    return featureTexel(rec.uvFlags.w, matFlags, uv) * tint;
}

// Colored transmission for translucent texels: blend white to linear color by alpha.
vec3 translucentTint(vec4 color) {
    return mix(vec3(1.0), srgbToLinear(clamp(color.rgb, vec3(0.0), vec3(1.0))), clamp(color.a, 0.0, 1.0));
}

// Rebuild a unit tangent-space normal from its xy components (z from unit length).
vec3 decodeNormalXY(vec2 encoded) {
    vec2 xy = encoded * 2.0 - 1.0;
    if (dot(xy, xy) < 0.0001) xy = vec2(0.0);
    return normalize(vec3(xy, sqrt(max(1.0 - dot(xy, xy), 0.0))));
}

// Water transmittance after dist blocks.
vec3 waterBeerLambert(float dist) {
    return exp(-WATER_ABSORPTION * max(dist, 0.0));
}

// Pixels are stored in 8x8 tiles so neighbouring threads touch neighbouring memory.
uint paddedPixelCount(ivec2 size) {
    uvec2 tiles = (uvec2(size) + 7u) >> 3u;
    return (tiles.x * tiles.y) << 6u;
}

uint tilePixel(ivec2 pixel, ivec2 size) {
    uint tilesX = (uint(size.x) + 7u) >> 3u;
    uvec2 tile = uvec2(pixel) >> 3u;
    uvec2 local = uvec2(pixel) & 7u;
    return ((tile.y * tilesX + tile.x) << 6u) | (local.y << 3u) | local.x;
}

// Compute-shader equivalents of the tiled pixel index, driven by workgroup ids.
#ifndef LUMINA_RT_RAYGEN

uint workgroupTilePixel() {
    return ((gl_WorkGroupID.y * gl_NumWorkGroups.x + gl_WorkGroupID.x) << 6u) | gl_LocalInvocationIndex;
}
#endif

#ifdef TRACE_PROXIES

// Slab test of a ray against a 16-block section cube in local space; returns entry distance or -1.
float intersectSectionProxy(vec3 origin, vec3 dir, float tMin, float tMax) {
    vec3 safeDir = mix(dir, vec3(1.0e-30), equal(dir, vec3(0.0)));
    vec3 invDir = 1.0 / safeDir;
    vec3 t0 = -origin * invDir;
    vec3 t1 = (16.0 - origin) * invDir;
    vec3 lo = min(t0, t1);
    vec3 hi = max(t0, t1);
    float nearT = max(tMin, max(lo.x, max(lo.y, lo.z)));
    float farT = min(tMax, min(hi.x, min(hi.y, hi.z)));
    return farT >= nearT ? nearT : -1.0;
}
#endif

// Triangle records are shared by quad pairs: prim indices below 2*quadCount map two triangles to one record, the rest map 1:1.
uint recordIndexOf(uint prim, uint quadCount, out bool sharedSecond) {
    uint pair = prim >> 1u;
    bool paired = pair < quadCount;
    sharedSecond = paired && (prim & 1u) != 0u;
    return paired ? pair : prim - quadCount;
}

// For the second triangle of a quad, derive its UV corners from the shared record (x^y^z recovers the fourth corner).
uvec4 adjustUvFlags(uvec4 uvFlags, bool sharedSecond) {
    if (!sharedSecond) return uvFlags;
    return uvec4(uvFlags.z, uvFlags.x ^ uvFlags.y ^ uvFlags.z, uvFlags.x, uvFlags.w);
}

// Fetch a triangle's record through its buffer address and fix up UVs for quad-shared triangles.
TriangleRecord loadTriangleRecord(GeometryInfo geom, uint prim, out bool sharedSecond) {
    uint index = recordIndexOf(prim, geom.quadCount, sharedSecond);
    TriangleRecordBuffer records = TriangleRecordBuffer(packUint2x32(geom.recordsAddress));
    TriangleRecord rec = records.records[index];
    rec.uvFlags = adjustUvFlags(rec.uvFlags, sharedSecond);
    return rec;
}

TriangleRecord loadTriangleRecord(GeometryInfo geom, uint prim) {
    bool unusedSecond;
    return loadTriangleRecord(geom, prim, unusedSecond);
}

// Bilinearly interpolate four per-corner 4-bit rain reach values across the quad.
float quadRainReach(uint flags, bool secondTri, vec2 bary) {
    uvec4 shifts = TRI_RAIN_SHIFT + uvec4(0u, 4u, 8u, 12u);
    vec4 corners = vec4((uvec4(flags) >> shifts) & 15u) * (1.0 / 15.0);
    float u = secondTri ? (1.0 - bary.x - bary.y) : (bary.x + bary.y);
    float v = secondTri ? (1.0 - bary.y) : bary.y;
    return mix(mix(corners.x, corners.y, clamp(u, 0.0, 1.0)), mix(corners.w, corners.z, clamp(u, 0.0, 1.0)), clamp(v, 0.0, 1.0));
}

// UVs are 16-bit fixed point (1/32768) and interpolated with barycentrics.
vec2 decodeRecordUv(uint packed) {
    return vec2(packed & 0xFFFFu, packed >> 16u) * (1.0 / 32768.0);
}

vec2 decodeBarycentricUv(uvec4 uvFlags, vec2 bary) {
    return decodeRecordUv(uvFlags.x) * (1.0 - bary.x - bary.y)
        + decodeRecordUv(uvFlags.y) * bary.x
        + decodeRecordUv(uvFlags.z) * bary.y;
}

// Octahedral unit-vector encoding in snorm16x2 (decode and encode).
vec3 decodeOctDirection(uint packed) {
    vec2 xy = unpackSnorm2x16(packed);
    vec3 d = vec3(xy, 1.0 - abs(xy.x) - abs(xy.y));
    float fold = max(-d.z, 0.0);
    d.xy += mix(vec2(fold), vec2(-fold), greaterThanEqual(xy, vec2(0.0)));
    return normalize(d);
}

uint encodeOctDirection(vec3 d) {
    d /= abs(d.x) + abs(d.y) + abs(d.z);
    vec2 folded = (1.0 - abs(d.yx)) * mix(vec2(-1.0), vec2(1.0), greaterThanEqual(d.xy, vec2(0.0)));
    return packSnorm2x16(d.z >= 0.0 ? d.xy : folded);
}

// Orthonormal tangent frame: project the stored tangent off the normal, fall back to an arbitrary basis; handedness flips for left-handed or back faces.
void buildTangentBasis(uint packedTangent, uint flags, vec3 geomNormal, bool frontFace, out vec3 tangent, out vec3 bitangent) {
    float handedness = ((flags & TRI_FLAG_LEFT_HANDED) != 0u ? -1.0 : 1.0) * (frontFace ? 1.0 : -1.0);
    tangent = (flags & TRI_FLAG_TANGENT) != 0u ? decodeOctDirection(packedTangent) : vec3(0.0);
    tangent -= geomNormal * dot(geomNormal, tangent);
    float tLen2 = dot(tangent, tangent);
    if (tLen2 <= 1.0e-12) {
        orthonormalBasis(geomNormal, tangent, bitangent);
    } else {
        tangent *= inversesqrt(tLen2);
    }
    bitangent = -cross(geomNormal, tangent) * handedness;
}

// Face frame facing the viewer: flip the stored normal if it points away from outgoing.
void buildFaceFrame(uvec4 frame, uint flags, vec3 outgoing, out vec3 geomNormal, out vec3 tangent, out vec3 bitangent) {
    vec3 rawNormal = decodeOctDirection(frame.x);
    bool frontFace = dot(rawNormal, outgoing) >= 0.0;
    geomNormal = frontFace ? rawNormal : -rawNormal;
    buildTangentBasis(frame.y, flags, geomNormal, frontFace, tangent, bitangent);
}

// Material atlas layout: lookup grid (original size, cell shift, lookup width), inverse atlas size and top mip.
struct MaterialAtlasInfo {
    uvec4 grid;
    vec2 invAtlasSize;
    float maxLod;
};

// Read a lookup texel as four raw bytes.
uvec4 lookupBytes(ivec2 xy) {
    return uvec4(round(texelFetch(materialLookup, xy, 0) * 255.0));
}

// Parse the lookup header (tag, log2 dims, cell shift); without a valid header assume a 1:1 identity mapping.
MaterialAtlasInfo loadMaterialAtlasInfo() {
    MaterialAtlasInfo info;
    vec2 atlasSize = vec2(textureSize(materialAtlas, 0).xy);
    info.invAtlasSize = 1.0 / atlasSize;
    info.maxLod = max(float(textureQueryLevels(materialAtlas) - 1), 0.0);
    uvec4 header = lookupBytes(ivec2(0));
    bool valid = header.w == LOOKUP_HEADER_TAG
        && all(lessThanEqual(header.xy, uvec2(LOOKUP_MAX_LOG2_DIM)))
        && header.z <= min(header.x, header.y);
    if (valid) {
        uvec2 origSize = uvec2(1u) << header.xy;
        info.grid = uvec4(origSize, header.z, uint(textureSize(materialLookup, 0).x));
    } else {
        info.grid = uvec4(uvec2(atlasSize), 32u, 1u);
    }
    return info;
}

// Find the atlas offset for the cell containing uv; all-zero means no material, 16-bit bias-encoded delta otherwise.
bool lookupMaterialDelta(MaterialAtlasInfo info, vec2 uv, out ivec2 delta) {
    uint shift = info.grid.z;
    if (shift > LOOKUP_MAX_LOG2_DIM) {
        delta = ivec2(0);
        return true;
    }
    uvec2 origSize = info.grid.xy;
    uvec2 cell = uvec2(clamp(floor(uv * vec2(origSize)), vec2(0.0), vec2(origSize - 1u))) >> shift;
    uint index = 1u + cell.y * (origSize.x >> shift) + cell.x;
    uint lookupW = info.grid.w;
    ivec2 coord = (lookupW & (lookupW - 1u)) == 0u
        ? ivec2(index & (lookupW - 1u), index >> uint(findLSB(lookupW)))
        : ivec2(index % lookupW, index / lookupW);
    uvec4 offset = lookupBytes(coord);
    if (all(equal(offset, uvec4(0u)))) {
        delta = ivec2(0);
        return false;
    }
    delta = ivec2((offset.xz << 8u) | offset.yw) - ivec2(LOOKUP_OFFSET_BIAS);
    return true;
}

// Sample normal/AO and properties from the atlas; defaults to flat normal and default dielectric when absent. Roughness is squared (stored perceptually).
bool sampleBlockMaterial(MaterialAtlasInfo info, vec2 uv, float lod, out vec4 normalAo, out vec4 props) {
    ivec2 delta;
    if (!lookupMaterialDelta(info, uv, delta)) {
        normalAo = vec4(FLAT_NORMAL_BYTE, FLAT_NORMAL_BYTE, 1.0, 1.0);
        props = vec4(1.0, 1.0, DEFAULT_DIELECTRIC, DEFAULT_POROSITY);
        return false;
    }
    vec2 mappedUv = (uv * vec2(info.grid.xy) + vec2(delta)) * info.invAtlasSize;
    float mip = clamp(lod, 0.0, info.maxLod);
    normalAo = textureLod(materialAtlas, vec3(mappedUv, 0.0), mip);
    props = textureLod(materialAtlas, vec3(mappedUv, 1.0), mip);
    props.r *= props.r;
    return true;
}

bool sampleBlockProps(MaterialAtlasInfo info, vec2 uv, float lod, out vec4 props) {
    ivec2 delta;
    if (!lookupMaterialDelta(info, uv, delta)) {
        props = vec4(1.0, 1.0, DEFAULT_DIELECTRIC, DEFAULT_POROSITY);
        return false;
    }
    vec2 mappedUv = (uv * vec2(info.grid.xy) + vec2(delta)) * info.invAtlasSize;
    props = textureLod(materialAtlas, vec3(mappedUv, 1.0), clamp(lod, 0.0, info.maxLod));
    props.r *= props.r;
    return true;
}

// Emission is stored in the green channel of the properties layer.
float sampleBlockEmission(MaterialAtlasInfo info, vec2 uv, float lod, ivec2 delta) {
    vec2 mappedUv = (uv * vec2(info.grid.xy) + vec2(delta)) * info.invAtlasSize;
    return textureLod(materialAtlas, vec3(mappedUv, 1.0), clamp(lod, 0.0, info.maxLod)).g;
}

uint packPixel(ivec2 pixel) {
    return uint(pixel.x) | (uint(pixel.y) << 16u);
}

ivec2 unpackPixel(uint packed) {
    return ivec2(packed & 0xFFFFu, packed >> 16u);
}

uvec2 packHalf3(vec3 v) {
    vec3 clamped = clamp(v, vec3(-65504.0), vec3(65504.0));
    return uvec2(packHalf2x16(clamped.xy), packHalf2x16(vec2(clamped.z, 0.0)));
}

vec3 unpackHalf3(uvec2 p) {
    return vec3(unpackHalf2x16(p.x), unpackHalf2x16(p.y).x);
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