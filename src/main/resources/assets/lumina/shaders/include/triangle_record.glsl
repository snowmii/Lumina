#ifndef LUMINA_TRIANGLE_RECORD_GLSL
#define LUMINA_TRIANGLE_RECORD_GLSL

struct LuminaTriangleRecord {
    uvec4 uvFlags;
    uvec4 frame;
};

const uint LUMINA_TRI_LAYER_MASK = 3u;
const uint LUMINA_TRI_LAYER_CUTOUT = 2u;
const uint LUMINA_TRI_FLAG_LEFT_HANDED = 8u;
const uint LUMINA_TRI_FLAG_GLASS_SEAM = 16u;
const uint LUMINA_TRI_FLAG_THIN = 32u;
const uint LUMINA_TRI_FLAG_TANGENT = 4096u;
const uint LUMINA_TRI_FLAG_SUBMERGED = 1u << 13u;
const uint LUMINA_TRI_FLAG_QUAD_SECOND_TRI = 1u << 14u;

uint luminaRecordIndex(uint primitive, uint quadCount, out bool sharedSecond) {
    uint pair = primitive >> 1u;
    bool paired = pair < quadCount;
    sharedSecond = paired && (primitive & 1u) != 0u;
    return paired ? pair : primitive - quadCount;
}

uvec4 luminaRecordUvFlags(uvec4 uvFlags, bool sharedSecond) {
    if (!sharedSecond) return uvFlags;
    return uvec4(uvFlags.z, uvFlags.x ^ uvFlags.y ^ uvFlags.z, uvFlags.x,
        uvFlags.w | LUMINA_TRI_FLAG_QUAD_SECOND_TRI);
}
const uint LUMINA_TRI_FLAG_WATER = 1u << 15u;
const uint LUMINA_TRI_THICKNESS_SHIFT = 8u;
const uint LUMINA_TRI_THICKNESS_MASK = 15u;
const uint LUMINA_TRI_THICKNESS_PANE = 1u;
const uint LUMINA_TRI_UV_BITS = 16u;
const uint LUMINA_TRI_RAIN_SHIFT = 16u;
const uint LUMINA_TRI_RAIN_CORNER_BITS = 4u;
const uint LUMINA_TRI_FEATURE_MATERIAL_SHIFT = 4u;
const uint LUMINA_TRI_FEATURE_MATERIAL_MASK = 255u;
const uint LUMINA_TRI_FEATURE_TEXTURE_SHIFT = 16u;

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

vec3 luminaDecodeDirection(uint packedDirection) {
    vec2 xy = unpackSnorm2x16(packedDirection);
    vec3 direction = vec3(xy, 1.0 - abs(xy.x) - abs(xy.y));
    float fold = max(-direction.z, 0.0);
    direction.xy += mix(vec2(fold), vec2(-fold), greaterThanEqual(xy, vec2(0.0)));
    return normalize(direction);
}

vec2 luminaDecodeRecordUv(uint packedUv) {
    const uint mask = (1u << LUMINA_TRI_UV_BITS) - 1u;
    const float scale = 1.0 / float(1u << (LUMINA_TRI_UV_BITS - 1u));
    return vec2(packedUv & mask, packedUv >> LUMINA_TRI_UV_BITS) * scale;
}

uint luminaRecordLayer(uvec4 uvFlags) {
    return uvFlags.w & LUMINA_TRI_LAYER_MASK;
}

vec2 luminaRecordBarycentricUv(uvec4 uvFlags, vec2 barycentric) {
    vec2 uv0 = luminaDecodeRecordUv(uvFlags.x);
    vec2 uv1 = luminaDecodeRecordUv(uvFlags.y);
    vec2 uv2 = luminaDecodeRecordUv(uvFlags.z);
    return uv0 * (1.0 - barycentric.x - barycentric.y) + uv1 * barycentric.x + uv2 * barycentric.y;
}

LuminaTriangle luminaDecodeTriangleRecord(LuminaTriangleRecord record, bool feature) {
    LuminaTriangle tri;
    tri.uv0 = luminaDecodeRecordUv(record.uvFlags.x);
    tri.uv1 = luminaDecodeRecordUv(record.uvFlags.y);
    tri.uv2 = luminaDecodeRecordUv(record.uvFlags.z);
    uint flags = record.uvFlags.w;
    tri.layer = luminaRecordLayer(record.uvFlags);
    tri.tiled = false;
    tri.handedness = (flags & LUMINA_TRI_FLAG_LEFT_HANDED) != 0u ? -1.0 : 1.0;
    tri.thin = !feature && (flags & LUMINA_TRI_FLAG_THIN) != 0u;
    tri.submerged = !feature && (flags & LUMINA_TRI_FLAG_SUBMERGED) != 0u;
    tri.secondTri = (flags & LUMINA_TRI_FLAG_QUAD_SECOND_TRI) != 0u;
    const uint rainMask = (1u << LUMINA_TRI_RAIN_CORNER_BITS) - 1u;
    const uvec4 rainShifts = LUMINA_TRI_RAIN_SHIFT + uvec4(0u, 1u, 2u, 3u) * LUMINA_TRI_RAIN_CORNER_BITS;
    tri.rainReach = feature ? vec4(0.0) : vec4((uvec4(flags) >> rainShifts) & rainMask) / float(rainMask);
    tri.normal = luminaDecodeDirection(record.frame.x);
    tri.tangent = (flags & LUMINA_TRI_FLAG_TANGENT) != 0u
        ? luminaDecodeDirection(record.frame.y) : vec3(0.0);
    tri.emissionLevel = unpackHalf2x16(record.frame.w).x;
    tri.tint = unpackUnorm4x8(record.frame.z).rgb;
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
