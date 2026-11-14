#ifndef LUMINA_TRIANGLE_RECORD_GLSL
#define LUMINA_TRIANGLE_RECORD_GLSL

struct LuminaTriangleRecord {
    uvec4 uv01;
    uvec4 uv2Meta;
    uvec4 frame;
};

const uint LUMINA_TRI_LAYER_MASK = 3u;
const uint LUMINA_TRI_FLAG_LEFT_HANDED = 8u;
const uint LUMINA_TRI_FLAG_PLACEMENT_SHADING = 16u;
const uint LUMINA_TRI_FLAG_THIN = 32u;
const uint LUMINA_TRI_FLAG_TANGENT = 4096u;

struct LuminaTriangle {
    vec2 uv0;
    vec2 uv1;
    vec2 uv2;
    vec3 normal;
    vec3 tangent;
    float handedness;
    uint layer;
    bool tiled;
    bool placementShading;
    float emissionLevel;
    vec3 tint;
    bool thin;
};

float luminaRecordLayer(uvec4 uv2Meta) {
    return float(uv2Meta.z & LUMINA_TRI_LAYER_MASK);
}

vec2 luminaRecordBarycentricUv(uvec4 uv01, uvec4 uv2Meta, vec2 barycentric) {
    vec2 uv0 = uintBitsToFloat(uv01.xy);
    vec2 uv1 = uintBitsToFloat(uv01.zw);
    vec2 uv2 = uintBitsToFloat(uv2Meta.xy);
    return uv0 * (1.0 - barycentric.x - barycentric.y) + uv1 * barycentric.x + uv2 * barycentric.y;
}

LuminaTriangle luminaDecodeTriangleRecord(LuminaTriangleRecord record) {
    LuminaTriangle tri;
    tri.uv0 = uintBitsToFloat(record.uv01.xy);
    tri.uv1 = uintBitsToFloat(record.uv01.zw);
    tri.uv2 = uintBitsToFloat(record.uv2Meta.xy);
    uint flags = record.uv2Meta.z;
    tri.layer = flags & LUMINA_TRI_LAYER_MASK;
    tri.tiled = false;
    tri.handedness = (flags & LUMINA_TRI_FLAG_LEFT_HANDED) != 0u ? -1.0 : 1.0;
    tri.placementShading = (flags & LUMINA_TRI_FLAG_PLACEMENT_SHADING) != 0u;
    tri.thin = (flags & LUMINA_TRI_FLAG_THIN) != 0u;
    vec2 normalXy = unpackSnorm2x16(record.frame.x);
    vec2 normalZ = unpackSnorm2x16(record.frame.y);
    tri.normal = vec3(normalXy, normalZ.x);
    tri.tangent = (flags & LUMINA_TRI_FLAG_TANGENT) != 0u
        ? vec3(normalZ.y, unpackSnorm2x16(record.frame.z)) : vec3(0.0);
    tri.emissionLevel = uintBitsToFloat(record.uv2Meta.w);
    tri.tint = unpackUnorm4x8(record.frame.w).rgb;
    return tri;
}

#endif
