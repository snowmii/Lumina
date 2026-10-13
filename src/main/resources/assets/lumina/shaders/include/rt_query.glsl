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
const uint LUMINA_REF_FLAG_TILED = 2u;
const uint LUMINA_REF_FLAG_PLACEMENT_SHADING = 4u;

layout(buffer_reference, std430, buffer_reference_align = 4) readonly buffer LuminaPixelBuffer {
    uint words[];
};
struct LuminaGeometryInfo {
    LuminaResolvedRecordBuffer resolvedRecords;
    LuminaResolvedShadingBuffer resolvedShading;
    LuminaTriangleRecordBuffer fallbackRecords;
    LuminaAttributeBuffer shading;
    uint64_t directLights; // Reserved former emitter-catalog pointer; always zero.
    LuminaPixelBuffer texturePixels;
    uint primitiveRefBase;
    uint primitiveCount;
    uint flags;
    uint revision;
    int sectionX;
    int sectionY;
    int sectionZ;
    uint directLightCount; // Reserved former emitter count; always zero.
};
#ifndef LUMINA_MAX_SECTION_GEOMETRIES
#define LUMINA_MAX_SECTION_GEOMETRIES 8u
#endif
const uint LUMINA_GEOM_FLAG_DIRECT = 4u;

layout(std430, set = 0, binding = LUMINA_GEOMETRY_TABLE_BINDING) readonly buffer LuminaGeometryTable {
    LuminaGeometryInfo geometry[];
};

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

/** Direct records avoid a per-triangle pointer table; canonical placements retain indirection. */
LuminaTriangle luminaLoadTriangle(LuminaGeometryInfo info, uint prim) {
    uint index = info.primitiveRefBase + prim;
    uint64_t packed = luminaRecordReference(info, index);
    uint refFlags = uint(packed) & 0xFu;
    uint64_t recordAddr = packed & ~uint64_t(0xFu);
    LuminaTriangleRecordBuffer records = LuminaTriangleRecordBuffer(recordAddr);
    LuminaTriangle tri = luminaDecodeTriangleRecord(records.records[0]);
    if ((refFlags & LUMINA_REF_FLAG_PLACEMENT_SHADING) != 0u) {
        uint shadingBase = info.resolvedShading.shadingBase[index];
        tri.emissionLevel = info.shading.values[shadingBase];
        tri.tint = vec3(
            info.shading.values[shadingBase + 1u],
            info.shading.values[shadingBase + 2u],
            info.shading.values[shadingBase + 3u]
        );
    }
    return tri;
}

LuminaTriangle luminaLoadTriangle(uvec2 attr) {
    return luminaLoadTriangle(geometry[attr.x], attr.y);
}

float luminaResolveEmissionLevel(float encodedLevel, vec2 uv) {
    if (encodedLevel >= 0.0) return encodedLevel;
#ifdef LUMINA_PBR_EMISSION_ATLAS
    return textureLod(LUMINA_PBR_EMISSION_ATLAS, vec3(uv, 2.0), 0.0).g;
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
    // Grazing sun (wall nearly perpendicular to the ray) needs a larger
    // normal push or the query stays on the source face and skips the
    // adjacent occluder. Cap at 0.001 so concave-edge hits still register.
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

// Dynamic textures use owned RGBA8 snapshots. Block-atlas geometry retains its existing sampler/PBR path.
vec4 luminaTextureTexel(LuminaGeometryInfo info, vec2 uv) {
    if ((info.flags & 1u) == 0u) return textureLod(blockAtlas, uv, 0.0);
    uint width = info.texturePixels.words[0];
    uint height = info.texturePixels.words[1];
    uvec2 pixel = min(uvec2(clamp(uv, vec2(0.0), vec2(1.0)) * vec2(width, height)), uvec2(width - 1u, height - 1u));
    return unpackUnorm4x8(info.texturePixels.words[2u + pixel.y * width + pixel.x]);
}


/** Candidate alpha tests need only the two UV/material words. */
void luminaFetchCandidateUv(
    LuminaGeometryInfo info, uint prim, vec2 barycentric, vec3 worldPosition,
    out vec2 uv, out float layerType
) {
    uint index = info.primitiveRefBase + prim;
    uint64_t packed = luminaRecordReference(info, index);
    uint64_t recordAddr = packed & ~uint64_t(0xFu);
    LuminaTriangleRecordBuffer records = LuminaTriangleRecordBuffer(recordAddr);
    LuminaTriangleRecord record = records.records[0];
    uvec4 uv01 = record.uv01;
    uvec4 uv2Meta = record.uv2Meta;
    uv = luminaRecordBarycentricUv(uv01, uv2Meta, barycentric);
    layerType = luminaRecordLayer(uv2Meta);
}

/** Vertex tint for transmitting candidates (cutout/glass) along visibility rays. */

/** Texture-aware glass/cutout transmission: RGB and alpha control what gets through. */
void luminaFetchTriangleCandidate(
    LuminaGeometryInfo info, uint prim, vec2 barycentric, vec3 worldPosition,
    out vec2 uv, out vec4 texel, out float layerType
) {
    luminaFetchCandidateUv(info, prim, barycentric, worldPosition, uv, layerType);
    texel = luminaTextureTexel(info, uv);
}

void luminaFetchTriangleCandidate(
    uvec2 attr, vec2 barycentric, vec3 worldPosition,
    out vec2 uv, out vec4 texel, out float layerType
) {
    luminaFetchTriangleCandidate(geometry[attr.x], attr.y, barycentric, worldPosition, uv, texel, layerType);
}

void luminaFetchTriangleCandidate(
    LuminaGeometryInfo info, uint prim, vec2 barycentric, vec3 worldPosition,
    out vec2 uv, out vec4 texel, out bool translucentLayer
) {
    float layerType;
    luminaFetchTriangleCandidate(info, prim, barycentric, worldPosition, uv, texel, layerType);
    translucentLayer = layerType > 0.5 && layerType < 1.5;
}

void luminaFetchTriangleCandidate(
    uvec2 attr, vec2 barycentric, vec3 worldPosition,
    out vec2 uv, out vec4 texel, out bool translucentLayer
) {
    float layerType;
    luminaFetchTriangleCandidate(geometry[attr.x], attr.y, barycentric, worldPosition, uv, texel, layerType);
    translucentLayer = layerType > 0.5 && layerType < 1.5;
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
    bool translucentLayer;
    bool cutoutLayer;
    bool isWater;
    float transmissionWeight;
    float ior;
    float lod;
    bool blockMaterial;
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
    hit.translucentLayer = false;
    hit.cutoutLayer = false;
    hit.isWater = false;
    hit.transmissionWeight = 1.0;
    hit.ior = 1.5;
    hit.lod = 0.0;
    hit.blockMaterial = true;
    return hit;
}

/** Interpolated hit UV. */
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
    hit.translucentLayer = tri.layer == 1u;
    hit.cutoutLayer = tri.layer == 2u;
    // Positive ray footprints are sampled once at their final UV/LOD by luminaFilterHit.
    bool sampleMaterial = footprint <= 0.0;
    hit.emissionLevel = sampleMaterial ? luminaResolveEmissionLevel(tri.emissionLevel, hit.uv) : 0.0;
    hit.texel = sampleMaterial ? textureLod(blockAtlas, hit.uv, 0.0) : vec4(0.0);
    return hit;
}

#ifdef LUMINA_BSDF_GLSL
uvec2 luminaTriangleAttrIndex(rayQueryEXT query, bool committed);

LuminaHitSurface luminaSurfaceFromRayHit(LuminaBounceHit hit, vec3 normal, float handedness, vec3 outgoing) {
    if (hit.blockMaterial) return luminaSurfaceFromHit(hit.texel, hit.tint, hit.uv, normal,
        hit.tangent, handedness, outgoing, hit.lod);
    LuminaHitSurface surface;
    surface.shadingNormal = normalize(normal);
    surface.material = luminaSurfaceFromPrimary(
        luminaSrgbToLinear(clamp(hit.texel.rgb * hit.tint, vec3(0.0), vec3(1.0))), vec3(0.04), 1.0, 1.0);
    surface.material.transmissionWeight = 0.0;
    surface.material.ior = 1.5;
    surface.emissionRadiance = vec3(0.0);
    return surface;
}

// Ray-cone footprint selects the atlas mip and clamps the sample into the triangle's sprite.
// Relief is disabled on ray hits: primary views use raster parallax (material.glsl); marching
// POM inside secondary bounces would cost up to 69 texture fetches per hit.
void luminaFilterHit(LuminaTriangle tri, vec3 direction, float footprint, inout LuminaBounceHit hit) {
    if (footprint <= 0.0) return;
    vec2 atlasSize = vec2(textureSize(blockAtlas, 0));
    vec2 uvMin = min(tri.uv0, min(tri.uv1, tri.uv2));
    vec2 uvMax = max(tri.uv0, max(tri.uv1, tri.uv2));
    vec2 regionTexels = (uvMax - uvMin) * atlasSize;

    // Density: in Minecraft, standard block face textures have ~16 texels per block meter (or larger with HD packs).
    float density = max(max(regionTexels.x, regionTexels.y), 16.0);
    float facing = max(abs(dot(hit.geometricNormal, direction)), 0.05);
    float texels = footprint * density / facing;

    float maxLod = float(min(textureQueryLevels(blockAtlas), textureQueryLevels(luminaMaterialAtlas)) - 1);
    hit.lod = clamp(floor(log2(max(texels, 1.0)) + 0.5), 0.0, max(maxLod, 0.0));

    // Keep the selected mip's texel centre inside the triangle's atlas region.
    vec2 inset = min(vec2(0.5) * exp2(hit.lod) / atlasSize, (uvMax - uvMin) * 0.5);
    hit.uv = clamp(hit.uv, uvMin + inset, uvMax - inset);
    hit.texel = textureLod(blockAtlas, hit.uv, hit.lod);
    hit.emissionLevel = tri.emissionLevel >= 0.0 ? tri.emissionLevel
        : textureLod(luminaMaterialAtlas, vec3(hit.uv, 2.0), hit.lod).g;
}

bool luminaRayQueryNearestMaterial(
    vec3 worldOrigin,
    vec3 direction,
    float maxDistance,
    float coneWidth,
    float coneSpread,
    bool skipDielectrics,
    out LuminaBounceHit result
) {
#ifdef LUMINA_PROFILE_TAKER
    LUMINA_PROFILE_BEGIN(queryInit);
#endif
    result = luminaEmptyBounceHit();
    float nearestT = maxDistance + 1.0;
    rayQueryEXT query;
    uint queryFlags = gl_RayFlagsSkipClosestHitShaderEXT;
    // Contact probes must inspect material layers even for hardware-opaque geometry.
    if (skipDielectrics) queryFlags |= gl_RayFlagsNoOpaqueEXT;
    rayQueryInitializeEXT(
        query, sceneTlas, queryFlags, 0xFFu,
        worldOrigin, LUMINA_RAY_T_MIN, direction, maxDistance
    );
#ifdef LUMINA_PROFILE_TAKER
    LUMINA_PROFILE_END(16, queryInit);
#endif
    uint lastTableIndex = 0xFFFFFFFFu;
    uint curFlags = 0u;
    LuminaResolvedRecordBuffer curResolvedRecords;
    LuminaTriangleRecordBuffer curFallbackRecords;
    uint curPrimitiveRefBase = 0u;

    while (true) {
#ifdef LUMINA_PROFILE_TAKER
        LUMINA_PROFILE_BEGIN(traversal);
#endif
        bool candidate = rayQueryProceedEXT(query);
#ifdef LUMINA_PROFILE_TAKER
        LUMINA_PROFILE_END(13, traversal);
#endif
        if (!candidate) break;
#ifdef LUMINA_PROFILE_TAKER
        LUMINA_PROFILE_BEGIN(candidateSetup);
#endif
        if (rayQueryGetIntersectionTypeEXT(query, false) != gl_RayQueryCandidateIntersectionTriangleEXT) {
#ifdef LUMINA_PROFILE_TAKER
            LUMINA_PROFILE_END(17, candidateSetup);
#endif
            continue;
        }
        float hitT = rayQueryGetIntersectionTEXT(query, false);
        if (hitT >= nearestT) {
#ifdef LUMINA_PROFILE_TAKER
            LUMINA_PROFILE_END(17, candidateSetup);
#endif
            continue;
        }
        uint geometrySlot = rayQueryGetIntersectionInstanceCustomIndexEXT(query, false) & 0xFFFFFFu;
        uint geom = rayQueryGetIntersectionGeometryIndexEXT(query, false);
        uint prim = rayQueryGetIntersectionPrimitiveIndexEXT(query, false);
        uint tableIndex = geometrySlot + geom;
        if (tableIndex != lastTableIndex) {
            lastTableIndex = tableIndex;
            curFlags = geometry[tableIndex].flags;
            curPrimitiveRefBase = geometry[tableIndex].primitiveRefBase;
            curResolvedRecords = geometry[tableIndex].resolvedRecords;
            curFallbackRecords = geometry[tableIndex].fallbackRecords;
        }
        vec2 bary = rayQueryGetIntersectionBarycentricsEXT(query, false);
#ifdef LUMINA_PROFILE_TAKER
        LUMINA_PROFILE_END(17, candidateSetup);
        LUMINA_PROFILE_BEGIN(alphaTest);
#endif
        uint index = curPrimitiveRefBase + prim;
        uint64_t packed = luminaRecordReference(curFlags, curResolvedRecords, curFallbackRecords, index);
        uint64_t recordAddr = packed & ~uint64_t(0xFu);
        LuminaTriangleRecordBuffer records = LuminaTriangleRecordBuffer(recordAddr);
        LuminaTriangleRecord record = records.records[0];

        uvec4 uv01 = record.uv01;
        uvec4 uv2Meta = record.uv2Meta;
        vec2 uv = luminaRecordBarycentricUv(uv01, uv2Meta, bary);
        float layerType = luminaRecordLayer(uv2Meta);
        if (skipDielectrics && layerType > 0.5 && layerType < 1.5) {
#ifdef LUMINA_PROFILE_TAKER
            LUMINA_PROFILE_END(14, alphaTest);
#endif
            continue;
        }
        float alpha = luminaCandidateAlpha(geometry[tableIndex], uv);
        if ((curFlags & 2u) != 0u) {
            alpha *= unpackUnorm4x8(record.frame.w).a;
        }
        bool opaque;
        bool transmits;
        luminaHitOpacity(vec4(0.0, 0.0, 0.0, alpha), layerType, opaque, transmits);
#ifdef LUMINA_PROFILE_TAKER
        LUMINA_PROFILE_END(14, alphaTest);
#endif
        if (!opaque && !transmits) continue;
#ifdef LUMINA_PROFILE_TAKER
        LUMINA_PROFILE_BEGIN(confirmHit);
#endif
        nearestT = hitT;
        // Confirming accepted non-opaque candidates lets ray query choose them against
        // generated opaque intersections. Read only the final committed nearest surface.
        rayQueryConfirmIntersectionEXT(query);
#ifdef LUMINA_PROFILE_TAKER
        LUMINA_PROFILE_END(18, confirmHit);
#endif
    }
    if (rayQueryGetIntersectionTypeEXT(query, true) == gl_RayQueryCommittedIntersectionNoneEXT) {
        return false;
    }
#ifdef LUMINA_PROFILE_TAKER
    LUMINA_PROFILE_BEGIN(finalHit);
#endif
    float hitT = rayQueryGetIntersectionTEXT(query, true);
    uvec2 attr = luminaTriangleAttrIndex(query, true);
    vec2 bary = rayQueryGetIntersectionBarycentricsEXT(query, true);
    float footprint = coneWidth + hitT * coneSpread;
    LuminaTriangle tri = luminaLoadTriangle(attr);
    if ((geometry[attr.x].flags & 8u) != 0u) {
        mat3 objectToWorld = mat3(rayQueryGetIntersectionObjectToWorldEXT(query, true));
        mat3 worldToObject = mat3(rayQueryGetIntersectionWorldToObjectEXT(query, true));
        // Records store the triangle winding normal. Reflections reverse that winding;
        // the paired tangent handedness is unchanged when the normal follows it.
        float orientation = determinant(objectToWorld) < 0.0 ? -1.0 : 1.0;
        tri.normal = normalize(transpose(worldToObject) * tri.normal) * orientation;
        vec3 tangent = objectToWorld * tri.tangent;
        tri.tangent = normalize(tangent - tri.normal * dot(tri.normal, tangent));
    }
    result = luminaMakeBounceHit(worldOrigin, direction, hitT, tri, bary, footprint);
    result.triangleId = attr;
    result.blockMaterial = (geometry[attr.x].flags & 1u) == 0u;
    if (result.blockMaterial) {
        luminaFilterHit(tri, direction, footprint, result);
    } else {
        result.texel = luminaTextureTexel(geometry[attr.x], result.uv);
        result.emissionLevel = 0.0;
    }
    if (result.translucentLayer) {
        vec4 properties = textureLod(luminaMaterialAtlas, vec3(result.uv, 2.0), result.lod);
        result.transmissionWeight = clamp(properties.b, 0.0, 1.0);
        uint packedProperties = uint(round(properties.a * 255.0));
        float materialIor = mix(1.0, 3.0, float(packedProperties & 127u) / 127.0);
        result.isWater = materialIor < 1.38;
        result.ior = result.isWater ? materialIor : (traceParams.w > 0.0 ? traceParams.w : materialIor);
        if (tri.emissionLevel < 0.0) {
            result.emissionLevel = properties.g;
        }
    }
#ifdef LUMINA_PROFILE_TAKER
    LUMINA_PROFILE_END(15, finalHit);
#endif
    return true;
}

bool luminaRayQueryNearestMaterial(
    vec3 worldOrigin, vec3 direction, float maxDistance, float coneWidth, float coneSpread,
    out LuminaBounceHit result
) {
    return luminaRayQueryNearestMaterial(worldOrigin, direction, maxDistance, coneWidth, coneSpread, false, result);
}

// At a shared glass/solid plane, traversal may commit either triangle. Once the
// glass is selected, the ordinary outgoing offset would skip the solid entirely.
// Re-query just the offset-sized neighbourhood, ignoring dielectric candidates.
bool luminaResolveDielectricContact(
    vec3 direction, float footprint, float coneSpread, inout LuminaBounceHit hit
) {
    if (!hit.translucentLayer) return false;
    float reach = 2.0 * LUMINA_RAY_ORIGIN_MAX;
    LuminaBounceHit contact;
    if (!luminaRayQueryNearestMaterial(hit.position - direction * reach, direction,
        2.0 * reach, footprint, coneSpread, true, contact)) return false;
    contact.distance = max(0.0, hit.distance + contact.distance - reach);
    hit = contact;
    return true;
}

vec3 luminaDielectricInterfaceNormal(LuminaBounceHit hit, vec3 direction) {
    vec3 n = normalize(hit.geometricNormal);
    bool entering = dot(direction, n) < 0.0;
    if (!hit.isWater) return entering ? n : -n;
    vec3 t = hit.tangent - n * dot(n, hit.tangent);
    if (dot(t, t) <= 1.0e-12) {
        vec3 unusedBitangent;
        luminaOrthonormalBasis(n, t, unusedBitangent);
    } else {
        t = normalize(t);
    }
    vec3 b = -normalize(cross(n, t)) * hit.tangentHandedness;
    vec3 mapped = luminaDecodeNormalXY(textureLod(luminaMaterialAtlas, vec3(hit.uv, 0.0), hit.lod).rg);
    vec3 normal = normalize(t * mapped.x + b * mapped.y + n * mapped.z);
    if (!entering) { normal = -normal; n = -n; }
    return dot(normal, -direction) > 0.0 ? normal : n;
}

// dielectricsBlock: glass/water occlude instead of tinting (block-light NEE, whose BSDF counterpart refracts).
bool luminaTraceVisibility(
    vec3 origin,
    vec3 sunDir,
    float maxDistance,
    bool dielectricsBlock,
    out vec3 accumulatedTransmission
) {
    accumulatedTransmission = vec3(1.0);
    rayQueryEXT query;
    rayQueryInitializeEXT(
        query, sceneTlas,
        gl_RayFlagsSkipClosestHitShaderEXT | gl_RayFlagsTerminateOnFirstHitEXT,
        0xFFu, origin, LUMINA_RAY_T_MIN, sunDir, maxDistance
    );
    uint lastTableIndex = 0xFFFFFFFFu;
    uint curFlags = 0u;
    LuminaResolvedRecordBuffer curResolvedRecords;
    LuminaTriangleRecordBuffer curFallbackRecords;
    uint curPrimitiveRefBase = 0u;

    while (rayQueryProceedEXT(query)) {
        if (rayQueryGetIntersectionTypeEXT(query, false) != gl_RayQueryCandidateIntersectionTriangleEXT) continue;

        uint geometrySlot = rayQueryGetIntersectionInstanceCustomIndexEXT(query, false) & 0xFFFFFFu;
        uint geom = rayQueryGetIntersectionGeometryIndexEXT(query, false);
        uint prim = rayQueryGetIntersectionPrimitiveIndexEXT(query, false);
        uint tableIndex = geometrySlot + geom;
        if (tableIndex != lastTableIndex) {
            lastTableIndex = tableIndex;
            curFlags = geometry[tableIndex].flags;
            curPrimitiveRefBase = geometry[tableIndex].primitiveRefBase;
            curResolvedRecords = geometry[tableIndex].resolvedRecords;
            curFallbackRecords = geometry[tableIndex].fallbackRecords;
        }
        vec2 bary = rayQueryGetIntersectionBarycentricsEXT(query, false);
        vec3 hitPosition = origin + sunDir * rayQueryGetIntersectionTEXT(query, false);

        uint index = curPrimitiveRefBase + prim;
        uint64_t packed = luminaRecordReference(curFlags, curResolvedRecords, curFallbackRecords, index);
        uint refFlags = uint(packed) & 0xFu;
        uint64_t recordAddr = packed & ~uint64_t(0xFu);
        LuminaTriangleRecordBuffer records = LuminaTriangleRecordBuffer(recordAddr);
        LuminaTriangleRecord record = records.records[0];

        uvec4 uv01 = record.uv01;
        uvec4 uv2Meta = record.uv2Meta;
        vec2 uv = luminaRecordBarycentricUv(uv01, uv2Meta, bary);
        float layerType = luminaRecordLayer(uv2Meta);
        float alpha = luminaCandidateAlpha(geometry[tableIndex], uv);
        if ((curFlags & 2u) != 0u) {
            alpha *= unpackUnorm4x8(record.frame.w).a;
        }
        bool opaque;
        bool transmits;
        luminaHitOpacity(vec4(0.0, 0.0, 0.0, alpha), layerType, opaque, transmits);
        if (!opaque && !transmits) continue;

        if (opaque || dielectricsBlock) {
            // Visibility needs any blocker, not the nearest blocker.
            rayQueryTerminateEXT(query);
            return false;
        } else if (transmits) {
            vec3 tint;
            if ((refFlags & LUMINA_REF_FLAG_PLACEMENT_SHADING) != 0u) {
                uint shadingBase = geometry[tableIndex].resolvedShading.shadingBase[index];
                LuminaAttributeBuffer shading = geometry[tableIndex].shading;
                tint = vec3(
                    shading.values[shadingBase + 1u],
                    shading.values[shadingBase + 2u],
                    shading.values[shadingBase + 3u]
                );
            } else {
                tint = unpackUnorm4x8(record.frame.w).rgb;
            }
            // Dielectric (glass/water)
            vec4 props = textureLod(luminaMaterialAtlas, vec3(uv, 2.0), 0.0);
            uint packedProps = uint(round(props.a * 255.0));
            float ior = mix(1.0, 3.0, float(packedProps & 127u) / 127.0);
            bool isWater = ior < 1.38;
            vec3 boundaryColor = isWater ? vec3(1.0) : luminaTranslucentTransmittance(
                luminaSrgbToLinear(clamp(luminaTextureTexel(geometry[tableIndex], uv).rgb * tint, vec3(0.0), vec3(1.0))),
                alpha
            );
            accumulatedTransmission *= boundaryColor;
            if (dot(accumulatedTransmission, accumulatedTransmission) <= 1.0e-6) {
                rayQueryTerminateEXT(query);
                return false;
            }
        }
    }
    if (rayQueryGetIntersectionTypeEXT(query, true) != gl_RayQueryCommittedIntersectionNoneEXT) {
        return false;
    }
    return dot(accumulatedTransmission, accumulatedTransmission) > 1.0e-6;
}

bool luminaTraceSunVisibility(vec3 origin, vec3 sunDir, float maxDistance, out vec3 accumulatedTransmission) {
    return luminaTraceVisibility(origin, sunDir, maxDistance, false, accumulatedTransmission);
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
