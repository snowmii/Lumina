#ifndef LUMINA_RT_QUERY_GLSL
#define LUMINA_RT_QUERY_GLSL

#extension GL_EXT_ray_query : require
#extension GL_EXT_nonuniform_qualifier : require
#extension GL_EXT_buffer_reference2 : require
#extension GL_EXT_shader_explicit_arithmetic_types_int64 : require
#extension GL_KHR_memory_scope_semantics : require

#include "lumina_atlas_hit.glsl"
#include "triangle_record.glsl"

#ifdef LUMINA_BSDF_GLSL
#define LUMINA_PBR_EMISSION_ATLAS luminaMaterialAtlas
#endif

layout(set = 0, binding = 5) uniform accelerationStructureEXT sceneTlas;
layout(buffer_reference, std430, buffer_reference_align = 32) readonly buffer LuminaTriangleRecordBuffer {
    LuminaTriangleRecord records[];
};

layout(set = 0, binding = 6) uniform sampler tracerTextureSampler;
layout(set = 1, binding = 0) uniform texture2D textures[];
#define blockAtlas sampler2D(textures[0], tracerTextureSampler)

struct LuminaGeometryInfo {
    LuminaTriangleRecordBuffer fallbackRecords;
    uint textureIndex;
    uint layerOffset;
    uint quadCount;
    uint flags;
};
const uint LUMINA_INDEXED_TEXTURE_FLAG = 1u;
const uint LUMINA_GRAYSCALE_TEXTURE_FLAG = 4u;
const uint LUMINA_LAYER_STACK_BIT = 0x80000000u;

struct LuminaTextureLayer {
    vec2 uvMin;
    vec2 uvMax;
    uint textureIndex;
    uint tint;
};

layout(buffer_reference, std430, buffer_reference_align = 8) readonly buffer LuminaTextureLayers {
    uint count;
    uint hasSubstrate;
    LuminaTextureLayer layers[];
};

layout(std430, set = 0, binding = LUMINA_GEOMETRY_TABLE_BINDING) readonly buffer LuminaGeometryTable {
    LuminaGeometryInfo geometry[];
};

const uint LUMINA_PROXY_INSTANCE_MASK = 0x20u;
const uint LUMINA_VIEWER_INSTANCE_MASK = 0x80u;

#ifdef LUMINA_PROXY_REQUEST_BINDING
layout(std430, set = 0, binding = LUMINA_PROXY_REQUEST_BINDING) buffer LuminaProxyRequestBuffer {
    uint luminaProxyRequests[];
};

bool luminaHitProxy = false;

void luminaFlagProxySlot(uint slotId) {
    uint word = slotId >> 5u;
    uint bit = 1u << (slotId & 31u);
    if ((luminaProxyRequests[word] & bit) == 0u) atomicOr(luminaProxyRequests[word], bit);
}

float luminaIntersectSectionProxy(vec3 origin, vec3 direction, float tMin, float tMax) {
    float nearT = tMin;
    float farT = tMax;
    for (int axis = 0; axis < 3; ++axis) {
        if (direction[axis] == 0.0) {
            if (origin[axis] < 0.0 || origin[axis] > 16.0) return -1.0;
        } else {
            float a = -origin[axis] / direction[axis];
            float b = (16.0 - origin[axis]) / direction[axis];
            nearT = max(nearT, min(a, b));
            farT = min(farT, max(a, b));
            if (farT < nearT) return -1.0;
        }
    }
    return nearT;
}
#endif

#ifdef LUMINA_PROXY_REQUEST_BINDING
#define LUMINA_TRACE_PROXIES
const uint LUMINA_NEAREST_INSTANCE_MASK = 0xFFu;
#else
const uint LUMINA_NEAREST_INSTANCE_MASK = 0xFFu & ~LUMINA_PROXY_INSTANCE_MASK;
#endif

LuminaTriangleRecord luminaLoadTriangleRecord(LuminaGeometryInfo info, uint prim) {
    bool sharedSecond;
    uint index = luminaRecordIndex(prim, info.quadCount, sharedSecond);
    LuminaTriangleRecord record = info.fallbackRecords.records[index];
    record.uvFlags = luminaRecordUvFlags(record.uvFlags, sharedSecond);
    return record;
}

LuminaTriangle luminaLoadTriangle(LuminaGeometryInfo info, uint prim) {
    if (uint64_t(info.fallbackRecords) == 0ul) {
        return LuminaTriangle(vec2(0.0), vec2(0.0), vec2(0.0), vec3(0.0, 1.0, 0.0), vec3(1.0, 0.0, 0.0), 1.0, 0u, false, 0.0, vec3(1.0), false, false, false, vec4(0.0));
    }
    return luminaDecodeTriangleRecord(luminaLoadTriangleRecord(info, prim));
}

float luminaResolveEmissionLevel(float encodedLevel, vec2 uv, float lod) {
    if (encodedLevel >= 0.0) return encodedLevel;
#ifdef LUMINA_PBR_EMISSION_ATLAS
    return -encodedLevel * luminaSampleMaterialLod(LUMINA_PBR_EMISSION_ATLAS, uv, 1, lod).g;
#else
    return 0.0;
#endif
}

float luminaResolveEmissionLevel(float encodedLevel, vec2 uv) {
    return luminaResolveEmissionLevel(encodedLevel, uv, 0.0);
}

const float LUMINA_RAY_ORIGIN_EPSILON = 0.0001;
const float LUMINA_RAY_ORIGIN_MAX = 0.001;
const float LUMINA_RAY_T_MIN = 0.0;

vec3 luminaOffsetRayOrigin(vec3 surfacePos, vec3 worldNormal, vec3 direction) {
    float nd = dot(direction, worldNormal);
    float side = nd >= 0.0 ? 1.0 : -1.0;
    float scale = min(LUMINA_RAY_ORIGIN_MAX, LUMINA_RAY_ORIGIN_EPSILON / max(abs(nd), 0.1));
    return surfacePos + worldNormal * side * scale;
}

vec4 luminaTextureTexel(LuminaGeometryInfo info, vec2 uv, float lod) {
    if ((info.flags & LUMINA_INDEXED_TEXTURE_FLAG) == 0u) {
        return textureLod(blockAtlas, uv, lod);
    }
    uint index = info.textureIndex;
    vec4 texel = textureLod(nonuniformEXT(sampler2D(textures[nonuniformEXT(index)], tracerTextureSampler)), uv, lod);
    return (info.flags & LUMINA_GRAYSCALE_TEXTURE_FLAG) != 0u ? vec4(vec3(1.0), texel.r) : texel;
}

float luminaCandidateAlpha(LuminaGeometryInfo info, vec2 uv) {
    return luminaTextureTexel(info, uv, 0.0).a;
}

bool luminaHasTextureLayers(LuminaGeometryInfo info, uint packedMaterial) {
    return info.layerOffset != 0u && (packedMaterial & LUMINA_LAYER_STACK_BIT) != 0u;
}

uint luminaRecordMaterialFlags(LuminaGeometryInfo info, uint packedMaterial) {
    if ((info.flags & LUMINA_INDEXED_TEXTURE_FLAG) == 0u || luminaHasTextureLayers(info, packedMaterial)) {
        return info.flags;
    }
    return info.flags | (packedMaterial >> 24u);
}

vec4 luminaBlendTextureLayers(LuminaGeometryInfo info, LuminaTextureLayers stack, vec2 uv, float lod) {
    info.flags = LUMINA_INDEXED_TEXTURE_FLAG;
    vec4 color = vec4(0.0);
    for (uint i = 0u; i < stack.count; ++i) {
        LuminaTextureLayer layer = stack.layers[i];
        precise vec2 layerUv = layer.uvMin + (layer.uvMax - layer.uvMin) * uv;
        info.textureIndex = layer.textureIndex;
        vec4 texel = luminaTextureTexel(info, layerUv, lod);
        vec4 tint = unpackUnorm4x8(layer.tint);
        float alpha = i == 0u && stack.hasSubstrate != 0u ? 1.0 : texel.a * tint.a;
        color = mix(color, vec4(texel.rgb * tint.rgb, 1.0), alpha);
    }
    return color.a > 0.0 ? vec4(color.rgb / color.a, color.a) : color;
}

vec4 luminaRecordTexel(LuminaGeometryInfo info, uint packedMaterial, vec2 uv, float lod) {
    if ((info.flags & LUMINA_INDEXED_TEXTURE_FLAG) != 0u) {
        if (luminaHasTextureLayers(info, packedMaterial)) {
            uint offset = packedMaterial & ~LUMINA_LAYER_STACK_BIT;
            LuminaTextureLayers stack = LuminaTextureLayers(uint64_t(info.fallbackRecords) + uint64_t(info.layerOffset) + uint64_t(offset));
            return luminaBlendTextureLayers(info, stack, uv, lod);
        }
        info.textureIndex = packedMaterial & 0x00FFFFFFu;
        info.flags |= packedMaterial >> 24u;
    }
    return luminaTextureTexel(info, uv, lod);
}

vec3 luminaFeatureTranslucentTint(LuminaGeometryInfo geom, LuminaTriangleRecord record, vec2 uv) {
    uint packedMaterial = record.frame.y;
    uint matFlags = luminaRecordMaterialFlags(geom, packedMaterial);
    vec4 texel = luminaRecordTexel(geom, packedMaterial, uv, 0.0);
    vec4 tint = unpackUnorm4x8(record.frame.z);
    float alpha = texel.a * ((matFlags & 2u) != 0u ? tint.a : 1.0);
    vec3 linearColor = luminaAtlasSrgbToLinear(clamp(texel.rgb * tint.rgb, vec3(0.0), vec3(1.0)));
    return mix(vec3(1.0), linearColor, clamp(alpha, 0.0, 1.0));
}

struct LuminaBounceHit {
    uint instanceId;
    uvec2 triangleId;
    bool hit;
    float distance;
    vec3 position;
    vec3 geometricNormal;
    vec3 tangent;
    float tangentHandedness;
    vec2 uv;
    vec3 tint;
    vec4 texel;
    float emissionLevel;
    float lod;
    bool blockMaterial;
    bool particle;
    bool thin;
    bool submerged;
    float rain;
};

LuminaBounceHit luminaEmptyBounceHit() {
    LuminaBounceHit hit;
    hit.instanceId = 0xFFFFFFFFu;
    hit.triangleId = uvec2(0xFFFFFFFFu);
    hit.hit = false;
    hit.distance = 0.0;
    hit.position = vec3(0.0);
    hit.geometricNormal = vec3(0.0);
    hit.tangent = vec3(0.0);
    hit.tangentHandedness = 1.0;
    hit.uv = vec2(0.0);
    hit.tint = vec3(1.0);
    hit.texel = vec4(0.0);
    hit.emissionLevel = 0.0;
    hit.lod = 0.0;
    hit.blockMaterial = true;
    hit.particle = false;
    hit.thin = false;
    hit.submerged = false;
    hit.rain = 0.0;
    return hit;
}

vec2 luminaTriangleHitUv(LuminaTriangle tri, vec2 barycentric, vec3 worldPosition) {
    return tri.uv0 * (1.0 - barycentric.x - barycentric.y) + tri.uv1 * barycentric.x + tri.uv2 * barycentric.y;
}

LuminaBounceHit luminaMakeBounceHit(
    vec3 worldOrigin,
    vec3 direction,
    float hitT,
    LuminaTriangle tri,
    LuminaGeometryInfo geom,
    vec2 barycentric,
    float footprint
) {
    LuminaBounceHit hit = luminaEmptyBounceHit();
    hit.hit = true;
    hit.distance = hitT;
    hit.position = worldOrigin + direction * hitT;
    hit.uv = luminaTriangleHitUv(tri, barycentric, hit.position);
    hit.geometricNormal = tri.normal;
    hit.tangent = tri.tangent;
    hit.tangentHandedness = tri.handedness;
    hit.tint = tri.tint;
    hit.blockMaterial = (geom.flags & LUMINA_INDEXED_TEXTURE_FLAG) == 0u;
    hit.thin = tri.thin;
    hit.submerged = tri.submerged;
    hit.rain = luminaQuadRainReach(tri, barycentric);
    hit.emissionLevel = tri.emissionLevel;
    if (hit.blockMaterial && footprint <= 0.0) hit.texel = luminaTextureTexel(geom, hit.uv, 0.0);
    return hit;
}

#ifdef LUMINA_BSDF_GLSL
uvec2 luminaTriangleAttrIndex(rayQueryEXT query, bool committed);

LuminaWetness luminaSurfaceWetness(LuminaBounceHit hit, vec3 normal, float rainWetness) {
    if (hit.submerged) return LuminaWetness(1.0, 1.0, true);
    float facing = normal.y >= 0.0 ? mix(0.3, 1.0, normal.y) : 0.3 * (1.0 + normal.y);
    return LuminaWetness(rainWetness * facing, hit.rain, false);
}

LuminaHitSurface luminaSurfaceFromRayHit(
    LuminaBounceHit hit, vec3 normal, float handedness, vec3 outgoing, float rainWetness, vec3 worldPosition
) {
    if (hit.blockMaterial) {
        LuminaWetness wet = luminaSurfaceWetness(hit, normal, rainWetness);
        return luminaSurfaceFromHit(hit.texel, hit.tint, hit.uv, normal,
            hit.tangent, handedness, outgoing, hit.lod, wet, worldPosition, true);
    }
    LuminaHitSurface surface;
    surface.shadingNormal = normalize(normal);
    surface.material = luminaSurfaceFromPrimary(
        luminaSrgbToLinear(clamp(hit.texel.rgb * hit.tint, vec3(0.0), vec3(1.0))), vec3(0.04), 1.0, 1.0);
    surface.material.transmissionWeight = (hit.particle && abs(hit.emissionLevel) <= 0.001) ? 1.0 : 0.0;
    surface.material.ior = 1.5;
    surface.atlasEmission = 0.0;
    return surface;
}

void luminaFilterHit(LuminaTriangle tri, LuminaGeometryInfo geom, vec3 direction, float footprint, inout LuminaBounceHit hit) {
    if (footprint <= 0.0) return;
    vec2 atlasSize = vec2(textureSize(blockAtlas, 0));
    vec2 uvMin = min(tri.uv0, min(tri.uv1, tri.uv2));
    vec2 uvMax = max(tri.uv0, max(tri.uv1, tri.uv2));
    vec2 regionTexels = (uvMax - uvMin) * atlasSize;
    vec2 uvSpan = (uvMax - uvMin) * 0.5;

    float density = max(max(regionTexels.x, regionTexels.y), 16.0);
    float facing = max(abs(dot(hit.geometricNormal, direction)), 0.05);
    float texels = footprint * density / sqrt(facing);

    float maxLod = max(float(min(textureQueryLevels(blockAtlas), textureQueryLevels(luminaMaterialAtlas)) - 1), 0.0);
    float exactLod = clamp(log2(max(texels, 1.0)) + viewEyeOffset.w, 0.0, maxLod);
#ifdef LUMINA_SINGLE_MIP_FILTER
    float lod = min(floor(exactLod + 0.5), maxLod);
    vec2 inset = min(vec2(0.5) * exp2(lod) / atlasSize, uvSpan);
    vec2 uvClamped = clamp(hit.uv, uvMin + inset, uvMax - inset);
    hit.texel = textureLod(blockAtlas, uvClamped, lod);
    hit.uv = uvClamped;
    hit.lod = lod;
#else
    float lodLo = floor(exactLod);
    float lodHi = min(lodLo + 1.0, maxLod);
    float lodFrac = fract(exactLod);

    vec2 insetLo = min(vec2(0.5) * exp2(lodLo) / atlasSize, uvSpan);
    vec2 uvLo = clamp(hit.uv, uvMin + insetLo, uvMax - insetLo);
    hit.texel = textureLod(blockAtlas, uvLo, lodLo);
    if (lodFrac > 1.0e-3 && lodHi > lodLo) {
        vec2 insetHi = min(vec2(0.5) * exp2(lodHi) / atlasSize, uvSpan);
        vec2 uvHi = clamp(hit.uv, uvMin + insetHi, uvMax - insetHi);
        hit.texel = mix(hit.texel, textureLod(blockAtlas, uvHi, lodHi), lodFrac);
    }
    hit.uv = uvLo;
    hit.lod = exactLod;
#endif
}

vec2 luminaCommittedBary = vec2(0.0);

LuminaBounceHit luminaResolveHit(vec3 worldOrigin, vec3 direction, float hitT, uvec2 attr, vec2 bary,
    float footprint, LuminaGeometryInfo committedGeom, LuminaTriangle tri) {
    LuminaBounceHit result = luminaMakeBounceHit(worldOrigin, direction, hitT, tri, committedGeom, bary, footprint);
    result.triangleId = attr;
    if (result.blockMaterial) {
        luminaFilterHit(tri, committedGeom, direction, footprint, result);
    } else {
        uint packedMaterial = 0u;
        uint matFlags = committedGeom.flags;
        float vertexAlpha = 1.0;
        if (uint64_t(committedGeom.fallbackRecords) != 0ul) {
            LuminaTriangleRecord rec = luminaLoadTriangleRecord(committedGeom, attr.y);
            packedMaterial = rec.frame.y;
            matFlags = luminaRecordMaterialFlags(committedGeom, packedMaterial);
            vertexAlpha = unpackUnorm4x8(rec.frame.z).a;
        }
        result.particle = (matFlags & 16u) != 0u;
        result.texel = luminaRecordTexel(committedGeom, packedMaterial, result.uv, 0.0);
        if (result.particle) {
            result.texel.a *= vertexAlpha;
            result.geometricNormal = vec3(0.0, 1.0, 0.0);
        }
    }
    return result;
}

const uint LUMINA_NEAREST_MISS = 0u;
const uint LUMINA_NEAREST_PROXY = 1u;
const uint LUMINA_NEAREST_TRIANGLE = 2u;

struct LuminaNearest {
    uint kind;
    uint instanceId;
    uvec2 attr;
    vec2 bary;
    float t;
    bool dielectric;
    bool backFace;
};

#ifdef LUMINA_SOLID_DIELECTRICS
bool luminaInMedium = false;

float luminaGlassIor() { return traceParams.w > 0.0 ? traceParams.w : 1.5; }

vec3 luminaGlassTransmittance(vec4 texel, vec3 tint, float distance) {
    return luminaGlassBeerLambert(luminaAtlasSrgbToLinear(texel.rgb * tint), texel.a, distance);
}

float luminaGlassRunBlocks(uint triFlags) {
    uint code = (triFlags >> LUMINA_TRI_THICKNESS_SHIFT) & LUMINA_TRI_THICKNESS_MASK;
    return code > LUMINA_TRI_THICKNESS_PANE ? float(code - 1u) : 1.0;
}
#endif

uint luminaTraceNearest(vec3 worldOrigin, vec3 direction, float maxDistance, bool cameraRay, bool includeViewer,
    out LuminaNearest nearest) {
    nearest.kind = LUMINA_NEAREST_MISS;
    nearest.instanceId = 0xFFFFFFFFu;
    nearest.attr = uvec2(0xFFFFFFFFu);
    nearest.bary = vec2(0.0);
    nearest.t = 0.0;
    nearest.dielectric = false;
    nearest.backFace = false;
    float nearestT = maxDistance + 1.0;
#ifdef LUMINA_TRACE_PROXIES
    luminaHitProxy = false;
#endif
#ifdef LUMINA_PROFILE_TAKER
    LUMINA_PROFILE_BEGIN(queryInit);
#endif
    rayQueryEXT query;
    uint queryFlags = gl_RayFlagsSkipClosestHitShaderEXT | gl_RayFlagsCullBackFacingTrianglesEXT;
#ifdef LUMINA_SOLID_DIELECTRICS
    if (luminaInMedium) queryFlags = gl_RayFlagsSkipClosestHitShaderEXT;
    float dielectricT = -1.0;
#endif
    uint instanceMask = includeViewer ? LUMINA_NEAREST_INSTANCE_MASK
                                      : LUMINA_NEAREST_INSTANCE_MASK & ~LUMINA_VIEWER_INSTANCE_MASK;
    rayQueryInitializeEXT(
        query, sceneTlas, queryFlags, instanceMask,
        worldOrigin, LUMINA_RAY_T_MIN, direction, maxDistance
    );
#ifdef LUMINA_PROFILE_TAKER
    LUMINA_PROFILE_END(5, queryInit);
#endif

    while (true) {
#ifdef LUMINA_PROFILE_TAKER
        LUMINA_PROFILE_BEGIN(traversal);
#endif
        bool candidate = rayQueryProceedEXT(query);
#ifdef LUMINA_PROFILE_TAKER
        LUMINA_PROFILE_END(2, traversal);
#endif
        if (!candidate) break;
#ifdef LUMINA_PROFILE_TAKER
        LUMINA_PROFILE_BEGIN(candidateSetup);
#endif
#ifdef LUMINA_TRACE_PROXIES
        if (rayQueryGetIntersectionTypeEXT(query, false) == gl_RayQueryCandidateIntersectionAABBEXT) {
            float proxyT = luminaIntersectSectionProxy(
                rayQueryGetIntersectionObjectRayOriginEXT(query, false),
                rayQueryGetIntersectionObjectRayDirectionEXT(query, false), LUMINA_RAY_T_MIN, nearestT);
            if (proxyT >= 0.0 && proxyT < nearestT) {
                nearestT = proxyT;
                rayQueryGenerateIntersectionEXT(query, proxyT);
            }
#ifdef LUMINA_PROFILE_TAKER
            LUMINA_PROFILE_END(6, candidateSetup);
#endif
            continue;
        }
#endif
        if (rayQueryGetIntersectionTypeEXT(query, false) != gl_RayQueryCandidateIntersectionTriangleEXT) {
#ifdef LUMINA_PROFILE_TAKER
            LUMINA_PROFILE_END(6, candidateSetup);
#endif
            continue;
        }
        float hitT = rayQueryGetIntersectionTEXT(query, false);
        if (hitT >= nearestT) {
#ifdef LUMINA_PROFILE_TAKER
            LUMINA_PROFILE_END(6, candidateSetup);
#endif
            continue;
        }
        uint geometrySlot = rayQueryGetIntersectionInstanceCustomIndexEXT(query, false) & 0xFFFFFFu;
        uint geom = rayQueryGetIntersectionGeometryIndexEXT(query, false);
        uint prim = rayQueryGetIntersectionPrimitiveIndexEXT(query, false);
        LuminaGeometryInfo g = geometry[geometrySlot + geom];
        LuminaTriangleRecordBuffer curFallbackRecords = g.fallbackRecords;
        vec2 bary = rayQueryGetIntersectionBarycentricsEXT(query, false);
#ifdef LUMINA_PROFILE_TAKER
        LUMINA_PROFILE_END(6, candidateSetup);
        LUMINA_PROFILE_BEGIN(alphaTest);
#endif
        if (uint64_t(curFallbackRecords) == 0ul) {
#ifdef LUMINA_PROFILE_TAKER
            LUMINA_PROFILE_END(3, alphaTest);
#endif
            continue;
        }
        bool sharedSecond;
        uint recordIndex = luminaRecordIndex(prim, g.quadCount, sharedSecond);
        LuminaTriangleRecord rec = curFallbackRecords.records[recordIndex];
        uvec4 uvFlags = luminaRecordUvFlags(rec.uvFlags, sharedSecond);
        uint layer = luminaRecordLayer(uvFlags);
        bool feature = (g.flags & LUMINA_INDEXED_TEXTURE_FLAG) != 0u;
        bool glass = layer == 1u && !feature;
        bool featureTranslucent = layer == 1u && feature;
#ifdef LUMINA_SOLID_DIELECTRICS
        bool frontFace = rayQueryGetIntersectionFrontFaceEXT(query, false);
        bool water = (uvFlags.w & LUMINA_TRI_FLAG_WATER) != 0u;
        if (glass && water && (uvFlags.w & LUMINA_TRI_FLAG_SUBMERGED) != 0u) continue;
        if (glass && !frontFace && (uvFlags.w & LUMINA_TRI_FLAG_GLASS_SEAM) != 0u) continue;
        if (glass && (!frontFace || water)) {
            nearestT = hitT;
            dielectricT = hitT;
            rayQueryConfirmIntersectionEXT(query);
            continue;
        }
        if (!frontFace) continue;
#else
        if (glass && (uvFlags.w & LUMINA_TRI_FLAG_WATER) != 0u) {
#ifdef LUMINA_PROFILE_TAKER
            LUMINA_PROFILE_END(3, alphaTest);
#endif
            continue;
        }
#endif
        uint packedMaterial = rec.frame.y;
        uint matFlags = luminaRecordMaterialFlags(g, packedMaterial);
        vec2 uv = luminaRecordBarycentricUv(uvFlags, bary);
        float alpha = luminaRecordTexel(g, packedMaterial, uv, 0.0).a;
        if ((matFlags & 2u) != 0u) {
            alpha *= unpackUnorm4x8(rec.frame.z).a;
        }
        bool opaque;
        bool transmits;
        if ((matFlags & 16u) != 0u) {
            opaque = alpha >= 0.01;
            transmits = false;
        } else if (featureTranslucent) {
            opaque = alpha >= LUMINA_FEATURE_OPAQUE_ALPHA;
            transmits = !opaque && alpha >= 0.01;
        } else {
            luminaHitOpacity(vec4(0.0, 0.0, 0.0, alpha), glass ? 0.0 : float(layer), opaque, transmits);
        }
#ifdef LUMINA_PROFILE_TAKER
        LUMINA_PROFILE_END(3, alphaTest);
#endif
#ifdef LUMINA_SOLID_DIELECTRICS
        bool glassInterface = (glass && !opaque) || (featureTranslucent && transmits);
        if (!glassInterface && !opaque && !transmits) continue;
        dielectricT = glassInterface ? hitT : -1.0;
#else
        if ((glass || featureTranslucent) && !opaque) continue;
        if (!opaque && !transmits) continue;
#endif
#ifdef LUMINA_PROFILE_TAKER
        LUMINA_PROFILE_BEGIN(confirmHit);
#endif
        nearestT = hitT;
        rayQueryConfirmIntersectionEXT(query);
#ifdef LUMINA_PROFILE_TAKER
        LUMINA_PROFILE_END(7, confirmHit);
#endif
    }
#ifdef LUMINA_TRACE_PROXIES
    if (rayQueryGetIntersectionTypeEXT(query, true) == gl_RayQueryCommittedIntersectionGeneratedEXT) {
        luminaFlagProxySlot(uint(rayQueryGetIntersectionInstanceIdEXT(query, true)));
        luminaHitProxy = true;
        nearest.kind = LUMINA_NEAREST_PROXY;
        return nearest.kind;
    }
#endif
    if (rayQueryGetIntersectionTypeEXT(query, true) == gl_RayQueryCommittedIntersectionNoneEXT) {
        return nearest.kind;
    }
    nearest.kind = LUMINA_NEAREST_TRIANGLE;
    nearest.instanceId = uint(rayQueryGetIntersectionInstanceIdEXT(query, true));
    nearest.t = rayQueryGetIntersectionTEXT(query, true);
    nearest.attr = luminaTriangleAttrIndex(query, true);
#ifdef LUMINA_SOLID_DIELECTRICS
    nearest.dielectric = nearest.t == dielectricT;
    nearest.backFace = nearest.dielectric && !rayQueryGetIntersectionFrontFaceEXT(query, true);
#endif
    nearest.bary = rayQueryGetIntersectionBarycentricsEXT(query, true);
    return nearest.kind;
}

uint luminaTraceNearest(vec3 worldOrigin, vec3 direction, float maxDistance, bool cameraRay, out LuminaNearest nearest) {
    return luminaTraceNearest(worldOrigin, direction, maxDistance, cameraRay, !cameraRay, nearest);
}

LuminaBounceHit luminaResolveNearest(vec3 worldOrigin, vec3 direction, LuminaNearest nearest, float footprint) {
    LuminaGeometryInfo committedGeom = geometry[nearest.attr.x];
    return luminaResolveHit(worldOrigin, direction, nearest.t, nearest.attr, nearest.bary, footprint,
        committedGeom, luminaLoadTriangle(committedGeom, nearest.attr.y));
}

bool luminaRayQueryNearestMaterial(
    vec3 worldOrigin,
    vec3 direction,
    float maxDistance,
    float coneWidth,
    float coneSpread,
    bool cameraRay,
    out LuminaBounceHit result
) {
    LuminaNearest nearest;
    if (luminaTraceNearest(worldOrigin, direction, maxDistance, cameraRay, nearest) != LUMINA_NEAREST_TRIANGLE) {
        result = luminaEmptyBounceHit();
        return false;
    }
#ifdef LUMINA_PROFILE_TAKER
    LUMINA_PROFILE_BEGIN(finalHit);
#endif
    luminaCommittedBary = nearest.bary;
    result = luminaResolveNearest(worldOrigin, direction, nearest, coneWidth + nearest.t * coneSpread);
    result.instanceId = nearest.instanceId;
#ifdef LUMINA_PROFILE_TAKER
    LUMINA_PROFILE_END(4, finalHit);
#endif
    return true;
}

bool luminaSssSolidQuery(
    vec3 origin,
    vec3 direction,
    float maxDist,
    bool boundaryProbe,
    out float hitT,
    out vec3 hitNormal,
    out bool hitHasSss
) {
    rayQueryEXT query;
    uint facingFlags = boundaryProbe ? gl_RayFlagsTerminateOnFirstHitEXT : gl_RayFlagsCullBackFacingTrianglesEXT;
    rayQueryInitializeEXT(query, sceneTlas,
        gl_RayFlagsSkipClosestHitShaderEXT | gl_RayFlagsCullNoOpaqueEXT | facingFlags,
        0x1Fu | LUMINA_VIEWER_INSTANCE_MASK, origin, LUMINA_RAY_T_MIN, direction, maxDist);
    while (rayQueryProceedEXT(query)) {
    }
    if (rayQueryGetIntersectionTypeEXT(query, true) != gl_RayQueryCommittedIntersectionTriangleEXT) {
        return false;
    }
    if (boundaryProbe) return true;
    hitT = rayQueryGetIntersectionTEXT(query, true);
    uint geometrySlot = rayQueryGetIntersectionInstanceCustomIndexEXT(query, true) & 0xFFFFFFu;
    uint geom = rayQueryGetIntersectionGeometryIndexEXT(query, true);
    uint prim = rayQueryGetIntersectionPrimitiveIndexEXT(query, true);
    LuminaGeometryInfo committedGeom = geometry[geometrySlot + geom];
    if (uint64_t(committedGeom.fallbackRecords) == 0ul) return false;
    LuminaTriangleRecord record = luminaLoadTriangleRecord(committedGeom, prim);
    uint matFlags = luminaRecordMaterialFlags(committedGeom, record.frame.y);
    if ((matFlags & 24u) != 0u || luminaRecordLayer(record.uvFlags) != 0u) return false;
    vec2 bary = rayQueryGetIntersectionBarycentricsEXT(query, true);
    hitNormal = luminaDecodeDirection(record.frame.x);
    vec2 uv = luminaRecordBarycentricUv(record.uvFlags, bary);
    vec4 materialProps = luminaSampleMaterialLod(luminaMaterialAtlas, uv, 1, 0.0);
    uint packedProps = uint(round(materialProps.a * 255.0));
    hitHasSss = (packedProps & 192u) == 0u && (packedProps & 63u) > 0u;
    return true;
}

float luminaSampleBurleyRadius(float d, inout uint seed) {
    float u = luminaNextFloat(seed);
    if (u < 0.2777438) {
        float t = (u / 0.2777438) * 0.99752125;
        return -d * log(1.0 - t);
    }
    float t = ((u - 0.2777438) / (1.0 - 0.2777438)) * 0.86466472;
    return -3.0 * d * log(1.0 - t);
}

bool luminaTraceSubsurfaceWalk(
    vec3 entry,
    vec3 normal,
    float meanFreePath,
    inout uint seed,
    out vec3 exitPos,
    out vec3 exitNormal
) {
    float d = meanFreePath * 0.5;
    float rMax = 6.0 * d;
    float r = luminaSampleBurleyRadius(d, seed);
    float phi = 2.0 * LUMINA_BSDF_PI * luminaNextFloat(seed);

    vec3 tangent, bitangent;
    luminaOrthonormalBasis(normal, tangent, bitangent);

    float uAxis = luminaNextFloat(seed);
    vec3 projNormal, projT, projB;
    if (uAxis < 0.60) {
        projNormal = normal;
        projT = tangent;
        projB = bitangent;
    } else if (uAxis < 0.75) {
        projNormal = uAxis < 0.675 ? tangent : -tangent;
        projT = bitangent;
        projB = normal;
    } else if (uAxis < 0.90) {
        projNormal = uAxis < 0.825 ? bitangent : -bitangent;
        projT = normal;
        projB = tangent;
    } else {
        projNormal = -normal;
        projT = tangent;
        projB = bitangent;
    }

    float halfLen = max(sqrt(max(rMax * rMax - r * r, 0.0)), 0.01);
    vec3 diskOffset = (cos(phi) * projT + sin(phi) * projB) * r;
    vec3 probeOrigin = entry + diskOffset + projNormal * halfLen;
    vec3 probeDir = -projNormal;
    float probeLength = 2.0 * halfLen;
    vec3 candidatePos, candidateNormal;
    for (int probe = 0; probe < 2; ++probe) {
        float hitT;
        vec3 hitNormal;
        bool hitHasSss;
        bool boundaryProbe = probe == 1;
        bool hit = luminaSssSolidQuery(probeOrigin, probeDir, probeLength, boundaryProbe, hitT, hitNormal, hitHasSss);
        if (boundaryProbe) {
            if (hit) break;
            exitPos = candidatePos;
            exitNormal = candidateNormal;
            return true;
        }
        if (!hit || !hitHasSss || dot(probeDir, hitNormal) >= 0.0) break;

        candidatePos = probeOrigin + probeDir * hitT;
        candidateNormal = hitNormal;
        vec3 chord = candidatePos - entry;
        const float inset = LUMINA_RAY_ORIGIN_EPSILON;
        if (dot(chord, normal) > inset || dot(chord, hitNormal) < -inset) break;

        probeOrigin = entry - normal * inset;
        vec3 interiorChord = (candidatePos - hitNormal * inset) - probeOrigin;
        probeLength = length(interiorChord);
        if (probeLength <= inset) break;
        probeDir = interiorChord / probeLength;
    }

    exitPos = entry;
    exitNormal = normal;
    return false;
}

#endif

uvec2 luminaTriangleAttrIndex(rayQueryEXT query, bool committed) {
    uint geometrySlot;
    uint geom;
    uint prim;
    if (committed) {
        geometrySlot = rayQueryGetIntersectionInstanceCustomIndexEXT(query, true) & 0xFFFFFFu;
        geom = rayQueryGetIntersectionGeometryIndexEXT(query, true);
        prim = rayQueryGetIntersectionPrimitiveIndexEXT(query, true);
    } else {
        geometrySlot = rayQueryGetIntersectionInstanceCustomIndexEXT(query, false) & 0xFFFFFFu;
        geom = rayQueryGetIntersectionGeometryIndexEXT(query, false);
        prim = rayQueryGetIntersectionPrimitiveIndexEXT(query, false);
    }
    return uvec2(geometrySlot + geom, prim);
}

#endif
