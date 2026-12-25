#ifndef LUMINA_SCENE_TRIANGLE_RECORD_GLSL
#define LUMINA_SCENE_TRIANGLE_RECORD_GLSL

struct TriangleRecord { uvec4 uvFlags, frame; };

const uint TRI_LAYER_SOLID = 0u, TRI_LAYER_TRANSLUCENT = 1u, TRI_LAYER_CUTOUT = 2u, TRI_LAYER_BLENDED = 3u, TRI_LAYER_MASK = 3u;
const uint TRI_FLAG_LEFT_HANDED = 8u, TRI_FLAG_GLASS_SEAM = 16u, TRI_FLAG_THIN = 32u;
const uint TRI_THICKNESS_SHIFT = 5u, TRI_THICKNESS_MASK = 15u, TRI_THICKNESS_PANE = 1u;
const uint TRI_RELIEF_OPEN_SHIFT = 6u, TRI_RELIEF_OPEN_MASK = 15u;
const uint TRI_RELIEF_MODE_SHIFT = 10u, TRI_RELIEF_MODE_MASK = 3u;
const uint TRI_FLAG_TANGENT = 4096u, TRI_FLAG_SUBMERGED = 1u << 13u;
const uint TRI_FLAG_QUAD_SECOND_TRI = 1u << 14u, TRI_FLAG_WATER = 1u << 15u, TRI_RAIN_SHIFT = 16u;
const uint TRI_FEATURE_MATERIAL_SHIFT = 4u, TRI_FEATURE_MATERIAL_MASK = 255u, TRI_FEATURE_TEXTURE_SHIFT = 16u;

bool blends(uint flags) { return (flags & TRI_LAYER_MASK) == TRI_LAYER_BLENDED; }

uint recordIndexOf(uint prim, uint quadCount, out bool sharedSecond) {
    uint pair = prim >> 1u;
    bool paired = pair < quadCount;
    sharedSecond = paired && (prim & 1u) != 0u;
    return paired ? pair : prim - quadCount;
}

uvec4 adjustUvFlags(uvec4 uvFlags, bool sharedSecond) {
    return sharedSecond ? uvec4(uvFlags.z, uvFlags.x ^ uvFlags.y ^ uvFlags.z, uvFlags.x, uvFlags.w) : uvFlags;
}

float quadRainReach(uint flags, bool secondTri, vec2 bary) {
    vec4 c = vec4((uvec4(flags) >> (TRI_RAIN_SHIFT + uvec4(0u, 4u, 8u, 12u))) & 15u) * (1.0 / 15.0);
    float u = clamp(secondTri ? 1.0 - bary.x - bary.y : bary.x + bary.y, 0.0, 1.0);
    float v = clamp(secondTri ? 1.0 - bary.y : bary.y, 0.0, 1.0);
    return mix(mix(c.x, c.y, u), mix(c.w, c.z, u), v);
}

vec2 decodeRecordUv(uint p) { return vec2(p & 0xFFFFu, p >> 16u) * (1.0 / 32768.0); }

vec2 decodeBarycentricUv(uvec4 f, vec2 b) {
    return decodeRecordUv(f.x) * (1.0 - b.x - b.y) + decodeRecordUv(f.y) * b.x + decodeRecordUv(f.z) * b.y;
}

#endif
