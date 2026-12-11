#ifndef LUMINA_SCENE_TRIANGLE_RECORD_GLSL
#define LUMINA_SCENE_TRIANGLE_RECORD_GLSL

// Per-triangle data: packed UVs + flags (uvFlags) and packed normal/tangent/tint (frame). Read through a buffer address.
struct TriangleRecord {
    uvec4 uvFlags;
    uvec4 frame;
};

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

#endif
