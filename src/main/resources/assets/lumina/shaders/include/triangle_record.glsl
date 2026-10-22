#ifndef LUMINA_TRIANGLE_RECORD_GLSL
#define LUMINA_TRIANGLE_RECORD_GLSL

// 48-byte per-triangle hit record: three 16-byte loads replace ~26 scalar loads.
// Layout and encodings must match TriangleRecord.kt.
struct LuminaTriangleRecord {
    uvec4 uv01;    // float bits: u0, v0, u1, v1
    uvec4 uv2Meta; // float bits: u2, v2; flags; float bits: encoded emission level
    uvec4 frame;   // snorm16: n.xy | n.z, spare | spare; unorm8: tint rgb
};

const uint LUMINA_TRI_LAYER_MASK = 3u;             // 0 solid, 1 translucent, 2 cutout
const uint LUMINA_TRI_FLAG_LEFT_HANDED = 8u;
const uint LUMINA_TRI_FLAG_PLACEMENT_SHADING = 16u; // emission/tint come from the placement shading stream
const uint LUMINA_TRI_FLAG_TANGENT = 4096u;         // solid faces: UV tangent in the spare halfwords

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
    float emissionLevel; // negative: resolve from the PBR emission atlas
    vec3 tint;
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
