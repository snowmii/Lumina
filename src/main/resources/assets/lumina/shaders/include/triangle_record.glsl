#ifndef LUMINA_TRIANGLE_RECORD_GLSL
#define LUMINA_TRIANGLE_RECORD_GLSL

struct LuminaTriangleRecord {
    uvec4 uv01;
    uvec4 uv2Meta;
    uvec4 frame;
};

const uint LUMINA_TRI_LAYER_MASK = 3u;
const uint LUMINA_TRI_FLAG_LEFT_HANDED = 8u;
const uint LUMINA_TRI_FLAG_GLASS_SEAM = 16u;
const uint LUMINA_TRI_FLAG_THIN = 32u;
const uint LUMINA_TRI_FLAG_REFLECTIVE = 1u << 7u;
const uint LUMINA_TRI_FLAG_TANGENT = 4096u;
const uint LUMINA_TRI_FLAG_SUBMERGED = 1u << 13u;
const uint LUMINA_TRI_FLAG_QUAD_SECOND_TRI = 1u << 14u;
const uint LUMINA_TRI_FLAG_WATER = 1u << 15u;
const uint LUMINA_TRI_THICKNESS_SHIFT = 8u;
const uint LUMINA_TRI_THICKNESS_MASK = 15u;
const uint LUMINA_TRI_THICKNESS_PANE = 1u;

struct LuminaTriangle {
    vec2 uv0;
    vec2 uv1;
    vec2 uv2;
    vec3 normal;
    vec3 tangent;
    float handedness;
    uint layer;
    bool tiled;
    float emissionLevel;
    vec3 tint;
    bool thin;
    bool submerged;
    bool secondTri;
    vec4 rainReach;
};

vec3 luminaRecordNormal(LuminaTriangleRecord record) {
    return vec3(unpackSnorm2x16(record.frame.x), unpackSnorm2x16(record.frame.y).x);
}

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
    tri.thin = (flags & LUMINA_TRI_FLAG_THIN) != 0u;
    tri.submerged = (flags & LUMINA_TRI_FLAG_SUBMERGED) != 0u;
    tri.secondTri = (flags & LUMINA_TRI_FLAG_QUAD_SECOND_TRI) != 0u;
    uint rainLow = record.frame.w >> 24u;
    uint rainHigh = (flags >> 16u) & 255u;
    tri.rainReach = vec4(
        float(rainLow & 15u),
        float((rainLow >> 4u) & 15u),
        float(rainHigh & 15u),
        float((rainHigh >> 4u) & 15u)
    ) / 15.0;
    vec2 normalXy = unpackSnorm2x16(record.frame.x);
    vec2 normalZ = unpackSnorm2x16(record.frame.y);
    tri.normal = vec3(normalXy, normalZ.x);
    tri.tangent = (flags & LUMINA_TRI_FLAG_TANGENT) != 0u
        ? vec3(normalZ.y, unpackSnorm2x16(record.frame.z)) : vec3(0.0);
    tri.emissionLevel = uintBitsToFloat(record.uv2Meta.w);
    tri.tint = unpackUnorm4x8(record.frame.w).rgb;
    return tri;
}

float luminaQuadRainReach(LuminaTriangle tri, vec2 barycentric) {
    float u = tri.secondTri ? (1.0 - barycentric.x - barycentric.y) : (barycentric.x + barycentric.y);
    float v = tri.secondTri ? (1.0 - barycentric.y) : barycentric.y;
    return mix(
        mix(tri.rainReach.x, tri.rainReach.y, clamp(u, 0.0, 1.0)),
        mix(tri.rainReach.w, tri.rainReach.z, clamp(u, 0.0, 1.0)),
        clamp(v, 0.0, 1.0)
    );
}

#endif
