#ifndef LUMINA_SCENE_GEOMETRY_GLSL
#define LUMINA_SCENE_GEOMETRY_GLSL

#extension GL_EXT_ray_query : require
#extension GL_EXT_buffer_reference2 : require
#extension GL_EXT_nonuniform_qualifier : require

#include "core/math.glsl"
#include "scene/triangle_record.glsl"

layout(set = 0, binding = 5) uniform accelerationStructureEXT sceneTlas;
layout(set = 0, binding = 6) uniform sampler tracerTextureSampler;
layout(set = 1, binding = 0) uniform texture2D textures[];
layout(buffer_reference, std430, buffer_reference_align = 32) readonly buffer TriangleRecordBuffer { TriangleRecord records[]; };

struct GeometryInfo { uvec2 recordsAddress; uint lightBase, quadCountAndFlags; };
layout(std430, set = 0, binding = 7) readonly buffer GeometryTable { GeometryInfo geometry[]; };

const uint GEOM_INDEXED_TEXTURE_BIT = 1u << 31, GEOM_QUAD_COUNT_MASK = GEOM_INDEXED_TEXTURE_BIT - 1u;
const uint GEOM_VERTEX_ALPHA = 2u, GEOM_GRAYSCALE = 4u, GEOM_MATERIAL_TEXTURES = 8u, GEOM_PARTICLE = 16u, GEOM_DARKENS = 32u;
const uint GEOM_REPEAT_V = 64u, GEOM_UNLIT = 128u;
const float REPEAT_V_SCALE = 32.0;
const uint CUSTOM_INDEX_FEATURE_FLAG = 1u << 23, CUSTOM_INDEX_GEOM_MASK = CUSTOM_INDEX_FEATURE_FLAG - 1u;
const uint INSTANCE_MASK_PROXY = 0x20u, INSTANCE_MASK_BOUNCE = 0xFFu & ~INSTANCE_MASK_PROXY;
const uint INSTANCE_MASK_VIEWER = 0x80u, INSTANCE_MASK_CAMERA = 0xFFu & ~INSTANCE_MASK_VIEWER;
const float VISIBLE_ALPHA = 0.01, DRAWN_ALPHA = 0.1, CUTOUT_ALPHA = 0.5, FEATURE_OPAQUE_ALPHA = 127.0 / 255.0, GLASS_OPAQUE_ALPHA = 0.99;
const vec3 WATER_ABSORPTION = vec3(0.340, 0.0565, 0.00922);

bool geometryIsIndexed(GeometryInfo geom) { return (geom.quadCountAndFlags & GEOM_INDEXED_TEXTURE_BIT) != 0u; }
uint geometryQuadCount(GeometryInfo geom) { return geom.quadCountAndFlags & GEOM_QUAD_COUNT_MASK; }
vec4 blockTexel(vec2 uv) { return textureLod(sampler2D(textures[0], tracerTextureSampler), uv, 0.0); }
vec3 waterBeerLambert(float dist) { return exp(-WATER_ABSORPTION * max(dist, 0.0)); }
uint featureMaterialFlags(uint f) { return (f >> TRI_FEATURE_MATERIAL_SHIFT) & TRI_FEATURE_MATERIAL_MASK; }

vec2 featureUv(uint matFlags, vec2 uv) {
    return (matFlags & GEOM_REPEAT_V) != 0u ? vec2(uv.x, fract(uv.y * REPEAT_V_SCALE)) : uv;
}

vec4 featureTexel(uint flags, uint matFlags, vec2 uv) {
    vec4 t = textureLod(nonuniformEXT(sampler2D(textures[nonuniformEXT(flags >> TRI_FEATURE_TEXTURE_SHIFT)], tracerTextureSampler)), uv, 0.0);
    return (matFlags & GEOM_GRAYSCALE) != 0u ? vec4(vec3(1.0), t.r) : t;
}

/** Vanilla multiplies the picture by twice this colour. Here it is a black film that lets the same share through. */
vec4 darkeningFilm(vec4 c) {
    return vec4(vec3(0.0), c.a < DRAWN_ALPHA ? 0.0 : 1.0 - luminance(srgbToLinear(min(c.rgb * 2.0, 1.0))));
}

vec4 featureColor(TriangleRecord rec, uint matFlags, vec2 uv) {
    vec4 tint = unpackUnorm4x8(rec.frame.z);
    if ((matFlags & GEOM_VERTEX_ALPHA) == 0u) tint.a = 1.0;
    vec4 color = featureTexel(rec.uvFlags.w, matFlags, uv) * tint;
    return (matFlags & GEOM_DARKENS) != 0u ? darkeningFilm(color) : color;
}

float cutoutAlpha(uint matFlags) { return (matFlags & GEOM_PARTICLE) != 0u ? DRAWN_ALPHA : CUTOUT_ALPHA; }

/** Its light is known from the record alone, so a camera ray can add it and go on. Anything else has to be lit first. */
bool addsKnownLight(TriangleRecord rec, uint matFlags) {
    return (rec.frame.w & 0xFFFFu) != 0u || (matFlags & GEOM_DARKENS) != 0u;
}

float surfaceAlpha(TriangleRecord rec, bool isFeature, vec2 bary) {
    vec2 uv = decodeBarycentricUv(rec.uvFlags, bary);
    if (!isFeature) return blockTexel(uv).a;
    uint matFlags = featureMaterialFlags(rec.uvFlags.w);
    return featureColor(rec, matFlags, featureUv(matFlags, uv)).a;
}

TriangleRecord loadTriangleRecord(GeometryInfo geom, uint prim, out bool sharedSecond) {
    uint idx = recordIndexOf(prim, geometryQuadCount(geom), sharedSecond);
    TriangleRecord rec = TriangleRecordBuffer(packUint2x32(geom.recordsAddress)).records[idx];
    rec.uvFlags = adjustUvFlags(rec.uvFlags, sharedSecond);
    return rec;
}

TriangleRecord loadTriangleRecord(GeometryInfo geom, uint prim) { bool u; return loadTriangleRecord(geom, prim, u); }

void buildTangentBasis(uint packedT, uint flags, vec3 gn, bool front, out vec3 t, out vec3 b) {
    float hand = ((flags & TRI_FLAG_LEFT_HANDED) != 0u ? -1.0 : 1.0) * (front ? 1.0 : -1.0);
    t = (flags & TRI_FLAG_TANGENT) != 0u ? decodeOctDirection(packedT) : vec3(0.0);
    t -= gn * dot(gn, t);
    float len2 = dot(t, t);
    if (len2 <= 1.0e-12) orthonormalBasis(gn, t, b); else t *= inversesqrt(len2);
    b = -cross(gn, t) * hand;
}

void buildFaceFrame(uvec4 frame, uint flags, vec3 wo, out vec3 gn, out vec3 t, out vec3 b) {
    vec3 rawN = decodeOctDirection(frame.x);
    bool front = dot(rawN, wo) >= 0.0;
    gn = front ? rawN : -rawN;
    buildTangentBasis(frame.y, flags, gn, front, t, b);
}

#ifdef TRACE_PROXIES
float intersectSectionProxy(vec3 o, vec3 d, float tMin, float tMax) {
    vec3 invD = 1.0 / mix(d, vec3(1.0e-30), equal(d, vec3(0.0))), t0 = -o * invD, t1 = (16.0 - o) * invD;
    vec3 lo = min(t0, t1), hi = max(t0, t1);
    float nearT = max(tMin, max(lo.x, max(lo.y, lo.z)));
    return min(tMax, min(hi.x, min(hi.y, hi.z))) >= nearT ? nearT : -1.0;
}
#endif

#endif
