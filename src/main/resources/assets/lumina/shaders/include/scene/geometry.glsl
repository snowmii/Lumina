#ifndef LUMINA_SCENE_GEOMETRY_GLSL
#define LUMINA_SCENE_GEOMETRY_GLSL

#extension GL_EXT_ray_query : require
#extension GL_EXT_buffer_reference2 : require
#extension GL_EXT_nonuniform_qualifier : require

#include "core/math.glsl"
#include "scene/triangle_record.glsl"

layout(set = 0, binding = 5) uniform accelerationStructureEXT sceneTlas;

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

// Bindless textures (index 0 is the block atlas) and the geometry table.
layout(set = 0, binding = 6) uniform sampler tracerTextureSampler;
layout(set = 1, binding = 0) uniform texture2D textures[];

layout(std430, set = 0, binding = 7) readonly buffer GeometryTable {
    GeometryInfo geometry[];
};

// TLAS instance custom index: feature-geometry flag plus geometry table index; ray masks select what each ray class can hit.
const uint CUSTOM_INDEX_FEATURE_FLAG = 1u << 23;
const uint CUSTOM_INDEX_GEOM_MASK = CUSTOM_INDEX_FEATURE_FLAG - 1u;

const uint INSTANCE_MASK_PROXY = 0x20u;
const uint INSTANCE_MASK_BOUNCE = 0xFFu & ~INSTANCE_MASK_PROXY;
const uint INSTANCE_MASK_VIEWER = 0x80u;
const uint INSTANCE_MASK_CAMERA = 0xFFu & ~INSTANCE_MASK_VIEWER;

// Alpha thresholds for visibility, cutout and opaque classification.
const float VISIBLE_ALPHA = 0.01;
const float CUTOUT_ALPHA = 0.5;
const float FEATURE_OPAQUE_ALPHA = 127.0 / 255.0;
const float GLASS_OPAQUE_ALPHA = 0.99;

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

// Water absorption per block (Beer-Lambert, per RGB channel) and the transmittance after dist blocks.
const vec3 WATER_ABSORPTION = vec3(0.035, 0.005, 0.001);

vec3 waterBeerLambert(float dist) {
    return exp(-WATER_ABSORPTION * max(dist, 0.0));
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

#endif
