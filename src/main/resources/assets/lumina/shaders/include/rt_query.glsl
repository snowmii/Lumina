#ifndef LUMINA_RT_QUERY_GLSL
#define LUMINA_RT_QUERY_GLSL

#extension GL_EXT_ray_query : require
#extension GL_EXT_buffer_reference2 : require
#extension GL_EXT_shader_explicit_arithmetic_types_int64 : require

#include "lumina_atlas_hit.glsl"
#include "triangle_record.glsl"

#ifdef LUMINA_BSDF_GLSL
#define LUMINA_PBR_EMISSION_ATLAS luminaMaterialAtlas
#endif

layout(set = 0, binding = 5) uniform accelerationStructureEXT sceneTlas;
layout(buffer_reference, std430, buffer_reference_align = 4) readonly buffer LuminaAttributeBuffer {
    float values[];
};
layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer LuminaTriangleRecordBuffer {
    LuminaTriangleRecord records[];
};
layout(buffer_reference, std430, buffer_reference_align = 8) readonly buffer LuminaResolvedRecordBuffer {
    uint64_t packedRecordAddress[];
};
layout(buffer_reference, std430, buffer_reference_align = 4) readonly buffer LuminaResolvedShadingBuffer {
    uint shadingBase[];
};

layout(buffer_reference, std430, buffer_reference_align = 4) readonly buffer LuminaPixelBuffer {
    uint words[];
};
struct LuminaGeometryInfo {
    LuminaResolvedRecordBuffer resolvedRecords;
    LuminaResolvedShadingBuffer resolvedShading;
    LuminaTriangleRecordBuffer fallbackRecords;
    LuminaAttributeBuffer shading;
    LuminaPixelBuffer mediumCells;
    LuminaPixelBuffer texturePixels;
    uint primitiveRefBase;
    uint primitiveCount;
    uint flags;
    uint revision;
    int sectionX;
    int sectionY;
    int sectionZ;
    uint directLightCount;
};
#ifndef LUMINA_MAX_SECTION_GEOMETRIES
#define LUMINA_MAX_SECTION_GEOMETRIES 8u
#endif
const uint LUMINA_GEOM_FLAG_DIRECT = 4u;

layout(std430, set = 0, binding = LUMINA_GEOMETRY_TABLE_BINDING) readonly buffer LuminaGeometryTable {
    LuminaGeometryInfo geometry[];
};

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

uint64_t luminaRecordReference(uint flags, LuminaResolvedRecordBuffer resolved,
    LuminaTriangleRecordBuffer directRecords, uint index) {
    if ((flags & LUMINA_GEOM_FLAG_DIRECT) != 0u) {
        return uint64_t(directRecords) + uint64_t(index) * uint64_t(48);
    }
    return resolved.packedRecordAddress[index];
}

uint64_t luminaRecordReference(LuminaGeometryInfo info, uint index) {
    return luminaRecordReference(info.flags, info.resolvedRecords, info.fallbackRecords, index);
}

LuminaTriangle luminaLoadTriangle(LuminaGeometryInfo info, uint prim) {
    if (uint64_t(info.fallbackRecords) == 0ul) {
        return LuminaTriangle(vec2(0.0), vec2(0.0), vec2(0.0), vec3(0.0, 1.0, 0.0), vec3(1.0, 0.0, 0.0), 1.0, 0u, false, false, 0.0, vec3(1.0), false, false, false, vec4(0.0));
    }
    return luminaDecodeTriangleRecord(info.fallbackRecords.records[info.primitiveRefBase + prim]);
}

float luminaResolveEmissionLevel(float encodedLevel, vec2 uv) {
    if (encodedLevel >= 0.0) return encodedLevel;
#ifdef LUMINA_PBR_EMISSION_ATLAS
    return -encodedLevel * luminaSampleMaterialLod(LUMINA_PBR_EMISSION_ATLAS, uv, 1, 0.0).g;
#else
    return 0.0;
#endif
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

float luminaCandidateAlpha(LuminaGeometryInfo info, vec2 uv) {
    if ((info.flags & 1u) != 0u) {
        uint width = info.texturePixels.words[0];
        uint height = info.texturePixels.words[1];
        uvec2 pixel = min(uvec2(clamp(uv, vec2(0.0), vec2(1.0)) * vec2(width, height)), uvec2(width - 1u, height - 1u));
        return unpackUnorm4x8(info.texturePixels.words[2u + pixel.y * width + pixel.x]).a;
    }
    return textureLod(blockAtlas, uv, 0.0).a;
}

vec4 luminaTextureTexel(LuminaGeometryInfo info, vec2 uv) {
    if ((info.flags & 1u) == 0u) return textureLod(blockAtlas, uv, 0.0);
    uint width = info.texturePixels.words[0];
    uint height = info.texturePixels.words[1];
    uvec2 pixel = min(uvec2(clamp(uv, vec2(0.0), vec2(1.0)) * vec2(width, height)), uvec2(width - 1u, height - 1u));
    return unpackUnorm4x8(info.texturePixels.words[2u + pixel.y * width + pixel.x]);
}

struct LuminaBounceHit {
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
    bool cutoutLayer;
    float lod;
    bool blockMaterial;
    bool particle;
    bool thin;
    bool submerged;
    float rain;
};

LuminaBounceHit luminaEmptyBounceHit() {
    LuminaBounceHit hit;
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
    hit.cutoutLayer = false;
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
    hit.cutoutLayer = tri.layer == 2u;
    hit.thin = tri.thin;
    hit.submerged = tri.submerged;
    hit.rain = luminaQuadRainReach(tri, barycentric);
    bool sampleMaterial = footprint <= 0.0;
    hit.emissionLevel = sampleMaterial ? luminaResolveEmissionLevel(tri.emissionLevel, hit.uv) : 0.0;
    hit.texel = sampleMaterial ? textureLod(blockAtlas, hit.uv, 0.0) : vec4(0.0);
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
    bool isThinSheet = hit.cutoutLayer || hit.particle;
    surface.material.transmissionWeight = isThinSheet ? ((hit.emissionLevel > 0.001) ? 0.0 : (hit.particle ? 1.0 : 0.45)) : 0.0;
    surface.material.ior = 1.5;
    surface.emissionRadiance = vec3(0.0);
    return surface;
}

void luminaFilterHit(LuminaTriangle tri, vec3 direction, float footprint, inout LuminaBounceHit hit) {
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
    hit.emissionLevel = tri.emissionLevel >= 0.0 ? tri.emissionLevel
        : -tri.emissionLevel * luminaSampleMaterialLod(luminaMaterialAtlas, hit.uv, 1, hit.lod).g;
}

#ifndef LUMINA_GLASS_SLOTS
#define LUMINA_GLASS_SLOTS 2
#endif
const uint LUMINA_GLASS_REFLECTIVE = 1u << 24u;
const uint LUMINA_GLASS_AXIS_SHIFT = 25u;
const uint LUMINA_GLASS_VALID = 1u << 27u;

float luminaGlassT[LUMINA_GLASS_SLOTS];
uint luminaGlassData[LUMINA_GLASS_SLOTS];

vec3 luminaGlassTint(vec4 texel, LuminaTriangleRecord record) {
    vec3 tinted = clamp(texel.rgb * unpackUnorm4x8(record.frame.w).rgb, vec3(0.0), vec3(1.0));
    return luminaTranslucentTransmittance(luminaSrgbToLinear(tinted), texel.a);
}

float luminaGlassSlabReflectance(float cosIncident, float ior) {
    float r = luminaDielectricFresnel(cosIncident, 1.0, ior);
    return 2.0 * r / (1.0 + r);
}

uint luminaGlassCrossingData(vec4 texel, LuminaTriangleRecord record) {
    vec3 n = abs(luminaRecordNormal(record));
    uint axis = n.x >= max(n.y, n.z) ? 0u : (n.y >= n.z ? 1u : 2u);
    uint reflective = (record.uv2Meta.z & LUMINA_TRI_FLAG_REFLECTIVE) != 0u ? LUMINA_GLASS_REFLECTIVE : 0u;
    return (packUnorm4x8(vec4(luminaGlassTint(texel, record), 0.0)) & 0xFFFFFFu)
        | reflective | (axis << LUMINA_GLASS_AXIS_SHIFT) | LUMINA_GLASS_VALID;
}

void luminaClearGlassCrossings() {
    for (int i = 0; i < LUMINA_GLASS_SLOTS; ++i) luminaGlassData[i] = 0u;
}

void luminaRecordGlassCrossing(float t, uint data) {
    for (int i = 0; i < LUMINA_GLASS_SLOTS; ++i) {
        if (luminaGlassData[i] == 0u || t < luminaGlassT[i]) {
            float slotT = luminaGlassT[i];
            uint slotData = luminaGlassData[i];
            luminaGlassT[i] = t;
            luminaGlassData[i] = data;
            t = slotT;
            data = slotData;
        }
    }
}

void luminaDropGlassCrossingsBeyond(float t) {
    for (int i = 0; i < LUMINA_GLASS_SLOTS; ++i) {
        if (luminaGlassT[i] >= t) luminaGlassData[i] = 0u;
    }
}

vec2 luminaCommittedBary = vec2(0.0);
bool luminaCommittedInstanced = false;

LuminaBounceHit luminaResolveHit(vec3 worldOrigin, vec3 direction, float hitT, uvec2 attr, vec2 bary,
    float footprint, LuminaGeometryInfo committedGeom, LuminaTriangle tri) {
#ifdef LUMINA_PROXY_REQUEST_BINDING
    bool terrainHit = (committedGeom.flags & 8u) == 0u;
    if (terrainHit) luminaFlagProxySlot(attr.x >> 1u);
#endif
    LuminaBounceHit result = luminaMakeBounceHit(worldOrigin, direction, hitT, tri, bary, footprint);
    result.triangleId = attr;
    result.blockMaterial = (committedGeom.flags & 1u) == 0u;
    result.particle = (committedGeom.flags & 16u) != 0u;
    if (result.blockMaterial) {
        luminaFilterHit(tri, direction, footprint, result);
    } else {
        result.texel = luminaTextureTexel(committedGeom, result.uv);
        if (result.particle) {
            LuminaTriangleRecord rec = committedGeom.fallbackRecords.records[committedGeom.primitiveRefBase + attr.y];
            result.texel.a *= unpackUnorm4x8(rec.frame.w).a;
            result.geometricNormal = vec3(0.0, 1.0, 0.0);
        }
        result.emissionLevel = tri.emissionLevel;
    }
    return result;
}

bool luminaRayQueryNearestMaterial(
    vec3 worldOrigin,
    vec3 direction,
    float maxDistance,
    float coneWidth,
    float coneSpread,
    out LuminaBounceHit result
) {
    float nearestT = maxDistance + 1.0;
#ifdef LUMINA_PROXY_REQUEST_BINDING
    luminaHitProxy = false;
#endif
#ifdef LUMINA_PROFILE_TAKER
    LUMINA_PROFILE_BEGIN(queryInit);
#endif
    rayQueryEXT query;
    uint queryFlags = gl_RayFlagsSkipClosestHitShaderEXT | gl_RayFlagsCullBackFacingTrianglesEXT;
    rayQueryInitializeEXT(
        query, sceneTlas, queryFlags, 0xFFu,
        worldOrigin, LUMINA_RAY_T_MIN, direction, maxDistance
    );
#ifdef LUMINA_PROFILE_TAKER
    LUMINA_PROFILE_END(5, queryInit);
#endif
    uint lastTableIndex = 0xFFFFFFFFu;
    uint curFlags = 0u;
    LuminaTriangleRecordBuffer curFallbackRecords;
    uint curPrimitiveRefBase = 0u;
    LuminaPixelBuffer curTexturePixels = LuminaPixelBuffer(0ul);
    luminaClearGlassCrossings();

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
#ifdef LUMINA_PROXY_REQUEST_BINDING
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
        uint tableIndex = geometrySlot + geom;
        if (tableIndex != lastTableIndex) {
            lastTableIndex = tableIndex;
            LuminaGeometryInfo g = geometry[tableIndex];
            curFlags = g.flags;
            curFallbackRecords = g.fallbackRecords;
            curPrimitiveRefBase = g.primitiveRefBase;
            curTexturePixels = g.texturePixels;
        }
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
        LuminaTriangleRecord record = curFallbackRecords.records[curPrimitiveRefBase + prim];
        uvec4 uv01 = record.uv01;
        uvec4 uv2Meta = record.uv2Meta;
        vec2 uv = luminaRecordBarycentricUv(uv01, uv2Meta, bary);
        float layerType = luminaRecordLayer(uv2Meta);
        bool glass = layerType > 0.5 && layerType < 1.5;
        if (glass && (uv2Meta.z & LUMINA_TRI_FLAG_WATER) != 0u) {
#ifdef LUMINA_PROFILE_TAKER
            LUMINA_PROFILE_END(3, alphaTest);
#endif
            continue;
        }
        vec4 texel;
        if ((curFlags & 1u) != 0u) {
            uint width = curTexturePixels.words[0];
            uint height = curTexturePixels.words[1];
            uvec2 px = min(uvec2(clamp(uv, vec2(0.0), vec2(1.0)) * vec2(width, height)), uvec2(width - 1u, height - 1u));
            texel = unpackUnorm4x8(curTexturePixels.words[2u + px.y * width + px.x]);
        } else {
            texel = textureLod(blockAtlas, uv, 0.0);
        }
        float alpha = texel.a;
        if ((curFlags & 2u) != 0u) {
            alpha *= unpackUnorm4x8(record.frame.w).a;
        }
        bool opaque;
        bool transmits;
        if ((curFlags & 16u) != 0u) {
            opaque = alpha >= 0.01;
            transmits = false;
        } else {
            luminaHitOpacity(vec4(0.0, 0.0, 0.0, alpha), glass ? 0.0 : layerType, opaque, transmits);
        }
#ifdef LUMINA_PROFILE_TAKER
        LUMINA_PROFILE_END(3, alphaTest);
#endif
        if (glass && !opaque) {
            luminaRecordGlassCrossing(hitT, luminaGlassCrossingData(texel, record));
            continue;
        }
        if (!opaque && !transmits) continue;
#ifdef LUMINA_PROFILE_TAKER
        LUMINA_PROFILE_BEGIN(confirmHit);
#endif
        nearestT = hitT;
        rayQueryConfirmIntersectionEXT(query);
#ifdef LUMINA_PROFILE_TAKER
        LUMINA_PROFILE_END(7, confirmHit);
#endif
    }
#ifdef LUMINA_PROXY_REQUEST_BINDING
    if (rayQueryGetIntersectionTypeEXT(query, true) == gl_RayQueryCommittedIntersectionGeneratedEXT) {
        luminaFlagProxySlot((rayQueryGetIntersectionInstanceCustomIndexEXT(query, true) & 0xFFFFFFu) >> 1u);
        luminaHitProxy = true;
        result = luminaEmptyBounceHit();
        return false;
    }
#endif
    if (rayQueryGetIntersectionTypeEXT(query, true) == gl_RayQueryCommittedIntersectionNoneEXT) {
        result = luminaEmptyBounceHit();
        return false;
    }
#ifdef LUMINA_PROFILE_TAKER
    LUMINA_PROFILE_BEGIN(finalHit);
#endif
    float hitT = rayQueryGetIntersectionTEXT(query, true);
    luminaDropGlassCrossingsBeyond(hitT);
    uvec2 attr = luminaTriangleAttrIndex(query, true);
    vec2 bary = rayQueryGetIntersectionBarycentricsEXT(query, true);
    LuminaGeometryInfo committedGeom = geometry[attr.x];
    LuminaTriangle tri = luminaLoadTriangle(committedGeom, attr.y);
    luminaCommittedBary = bary;
    luminaCommittedInstanced = (committedGeom.flags & 8u) != 0u;
    if ((committedGeom.flags & 8u) != 0u) {
        mat3 objectToWorld = mat3(rayQueryGetIntersectionObjectToWorldEXT(query, true));
        mat3 worldToObject = mat3(rayQueryGetIntersectionWorldToObjectEXT(query, true));
        float orientation = determinant(objectToWorld) < 0.0 ? -1.0 : 1.0;
        tri.normal = normalize(transpose(worldToObject) * tri.normal) * orientation;
        vec3 tangent = objectToWorld * tri.tangent;
        tri.tangent = tangent - tri.normal * dot(tri.normal, tangent);
    }
    result = luminaResolveHit(worldOrigin, direction, hitT, attr, bary, coneWidth + hitT * coneSpread,
        committedGeom, tri);
#ifdef LUMINA_PROFILE_TAKER
    LUMINA_PROFILE_END(4, finalHit);
#endif
    return true;
}

bool luminaSssSolidQuery(
    vec3 origin,
    vec3 direction,
    float maxDist,
    out float hitT,
    out vec3 hitNormal,
    out bool hitHasSss
) {
    rayQueryEXT query;
    rayQueryInitializeEXT(query, sceneTlas, gl_RayFlagsSkipClosestHitShaderEXT, 0x1Fu,
        origin, LUMINA_RAY_T_MIN, direction, maxDist);
    while (rayQueryProceedEXT(query)) {
    }
    if (rayQueryGetIntersectionTypeEXT(query, true) != gl_RayQueryCommittedIntersectionTriangleEXT) {
        return false;
    }
    hitT = rayQueryGetIntersectionTEXT(query, true);
    uint geometrySlot = rayQueryGetIntersectionInstanceCustomIndexEXT(query, true) & 0xFFFFFFu;
    uint geom = rayQueryGetIntersectionGeometryIndexEXT(query, true);
    uint prim = rayQueryGetIntersectionPrimitiveIndexEXT(query, true);
    LuminaGeometryInfo committedGeom = geometry[geometrySlot + geom];
    if (uint64_t(committedGeom.fallbackRecords) == 0ul || (committedGeom.flags & 24u) != 0u) return false;
    LuminaTriangleRecord record = committedGeom.fallbackRecords.records[committedGeom.primitiveRefBase + prim];
    if (luminaRecordLayer(record.uv2Meta) > 0.5) return false;
    vec2 bary = rayQueryGetIntersectionBarycentricsEXT(query, true);
    hitNormal = normalize(luminaRecordNormal(record));
    vec2 uv = luminaRecordBarycentricUv(record.uv01, record.uv2Meta, bary);
    vec4 materialProps = luminaSampleMaterialLod(luminaMaterialAtlas, uv, 1, 0.0);
    uint packedProps = uint(round(materialProps.a * 255.0));
    hitHasSss = (packedProps & 192u) == 0u && (packedProps & 63u) > 0u;
    return true;
}

const int LUMINA_SSS_WALK_LEG = 0;
const int LUMINA_SSS_NORMAL_PROBE_LEG = 1;
const int LUMINA_SSS_ENTRY_PROBE_LEG = 2;
const int LUMINA_SSS_MAX_QUERIES = 64;

void luminaTraceSubsurfaceWalk(
    vec3 entry,
    vec3 normal,
    float meanFreePath,
    inout uint seed,
    out vec3 exitPos,
    out vec3 exitNormal
) {
    vec3 pos = entry - normal * 0.002;
    vec3 dir = luminaToWorld(luminaSampleCosineHemisphere(seed), -normal);
    vec3 walkEnd = pos;
    int leg = LUMINA_SSS_WALK_LEG;
    int step = 0;
    int seg = 0;
    float remaining = -log(1.0 - luminaNextFloat(seed)) * meanFreePath;
    bool legOver = false;
    bool airCheck = false;
    vec3 pendingPoint = vec3(0.0);
    vec3 pendingNormal = vec3(0.0);

    for (int queryIndex = 0; queryIndex < LUMINA_SSS_MAX_QUERIES; ++queryIndex) {
        if (!airCheck) {
            while (legOver || remaining <= 1.0e-5 || seg >= (leg == LUMINA_SSS_WALK_LEG ? 4 : 3)) {
                legOver = false;
                seg = 0;
                if (leg == LUMINA_SSS_WALK_LEG) {
                    dir = luminaSampleSphere(seed);
                    if (++step < LUMINA_SSS_STEPS) {
                        remaining = -log(1.0 - luminaNextFloat(seed)) * meanFreePath;
                        continue;
                    }
                    leg = LUMINA_SSS_NORMAL_PROBE_LEG;
                    walkEnd = pos;
                    dir = normal;
                    remaining = max(meanFreePath * 9.0, 0.9);
                    continue;
                }
                vec3 toEntry = entry - walkEnd;
                float distToEntry = length(toEntry);
                if (leg == LUMINA_SSS_ENTRY_PROBE_LEG || !(distToEntry > 1.0e-4)) {
                    exitPos = entry;
                    exitNormal = normal;
                    return;
                }
                leg = LUMINA_SSS_ENTRY_PROBE_LEG;
                pos = walkEnd;
                dir = toEntry / distToEntry;
                remaining = distToEntry + 0.02;
            }
        }

        float hitT;
        vec3 hitNormal;
        bool hitSss;
        bool hit = luminaSssSolidQuery(
            airCheck ? pendingPoint + pendingNormal * 0.002 : pos,
            airCheck ? vec3(0.0, 1.0, 0.0) : dir,
            airCheck ? 0.95 : remaining,
            hitT, hitNormal, hitSss);

        if (airCheck) {
            airCheck = false;
            if (!(hit && hitNormal.y > 0.5)) {
                exitPos = pendingPoint;
                exitNormal = pendingNormal;
                return;
            }
            if (hitSss) {
                pos = pendingPoint + pendingNormal * 0.002;
            } else if (leg == LUMINA_SSS_WALK_LEG) {
                pos = pendingPoint - pendingNormal * 0.002;
                dir = reflect(dir, -pendingNormal);
            } else {
                legOver = true;
            }
            continue;
        }

        ++seg;
        if (!hit) {
            if (leg == LUMINA_SSS_WALK_LEG) pos += dir * remaining;
            legOver = true;
            continue;
        }
        vec3 hitPoint = pos + dir * hitT;
        remaining = max(remaining - hitT, 0.0);
        if (dot(dir, hitNormal) > 0.0) {
            if (hitSss) {
                airCheck = true;
                pendingPoint = hitPoint;
                pendingNormal = hitNormal;
            } else if (leg == LUMINA_SSS_WALK_LEG) {
                pos = hitPoint - hitNormal * 0.002;
                dir = reflect(dir, -hitNormal);
            } else {
                legOver = true;
            }
        } else if (hitSss) {
            pos = hitPoint - hitNormal * 0.002;
        } else if (leg == LUMINA_SSS_WALK_LEG) {
            pos = hitPoint + hitNormal * 0.002;
            dir = reflect(dir, hitNormal);
        } else {
            legOver = true;
        }
    }

    exitPos = entry;
    exitNormal = normal;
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
