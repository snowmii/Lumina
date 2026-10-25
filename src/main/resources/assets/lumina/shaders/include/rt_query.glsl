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
    LuminaPixelBuffer mediumCells; // Medium cell codes, 18³ bytes with a one-block border; 0 if none.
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
    if (uint64_t(info.fallbackRecords) == 0ul) {
        return LuminaTriangle(vec2(0.0), vec2(0.0), vec2(0.0), vec3(0.0, 1.0, 0.0), vec3(1.0, 0.0, 0.0), 1.0, 0u, false, false, 0.0, vec3(1.0));
    }
    return luminaDecodeTriangleRecord(info.fallbackRecords.records[info.primitiveRefBase + prim]);
}

bool luminaLoadCandidateRecord(
    LuminaGeometryInfo curGeom,
    uint curPrim,
    uint curFlags,
    out LuminaTriangleRecord rawRec
) {
    if (uint64_t(curGeom.fallbackRecords) == 0ul) return false;
    rawRec = curGeom.fallbackRecords.records[curGeom.primitiveRefBase + curPrim];
    return true;
}

LuminaTriangle luminaLoadTriangle(uvec2 attr) {
    return luminaLoadTriangle(geometry[attr.x], attr.y);
}

// Negative levels are per texel: |level| times the atlas emission weight (LabPBR or the vanilla rule).
float luminaResolveEmissionLevel(float encodedLevel, vec2 uv) {
    if (encodedLevel >= 0.0) return encodedLevel;
#ifdef LUMINA_PBR_EMISSION_ATLAS
    return -encodedLevel * textureLod(LUMINA_PBR_EMISSION_ATLAS, vec3(uv, 2.0), 0.0).g;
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

// Instance mask 0x20 is the player model. A ray starting inside the camera player's box (a held item,
// an object clipping into the body, the body itself) skips it instead of going black inside its boxes.
uint luminaRayMask(vec3 origin, uint mask) {
    return all(greaterThanEqual(origin, playerBoxMin.xyz)) && all(lessThanEqual(origin, playerBoxMax.xyz))
        ? mask & ~0x20u : mask;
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
    bool particle;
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
    hit.particle = false;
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
    if (hit.blockMaterial) {
        LuminaHitSurface surface = luminaSurfaceFromHit(hit.texel, hit.tint, hit.uv, normal,
            hit.tangent, handedness, outgoing, hit.lod);
        if (!hit.cutoutLayer && !hit.translucentLayer) {
            surface.material.transmissionWeight = 0.0;
        }
        return surface;
    }
    LuminaHitSurface surface;
    surface.shadingNormal = normalize(normal);
    surface.material = luminaSurfaceFromPrimary(
        luminaSrgbToLinear(clamp(hit.texel.rgb * hit.tint, vec3(0.0), vec3(1.0))), vec3(0.04), 1.0, 1.0);
    bool isThinSheet = hit.cutoutLayer || hit.translucentLayer || hit.particle;
    surface.material.transmissionWeight = isThinSheet ? ((hit.emissionLevel > 0.001) ? 0.0 : (hit.particle ? 1.0 : 0.45)) : 0.0;
    surface.material.ior = 1.5;
    surface.emissionRadiance = vec3(0.0);
    return surface;
}

// Ray-cone footprint selects the atlas mip and clamps the sample into the triangle's sprite.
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
        : -tri.emissionLevel * textureLod(luminaMaterialAtlas, vec3(hit.uv, 2.0), hit.lod).g;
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
    float nearestT = maxDistance + 1.0;
#ifdef LUMINA_PROFILE_TAKER
    LUMINA_PROFILE_BEGIN(queryInit);
#endif
    rayQueryEXT query;
    uint queryFlags = gl_RayFlagsSkipClosestHitShaderEXT;
    // Contact probes must inspect material layers even for hardware-opaque geometry.
    if (skipDielectrics) queryFlags |= gl_RayFlagsNoOpaqueEXT;
    rayQueryInitializeEXT(
        query, sceneTlas, queryFlags, luminaRayMask(worldOrigin, 0xFFu),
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
        if (skipDielectrics && layerType > 0.5 && layerType < 1.5) {
#ifdef LUMINA_PROFILE_TAKER
            LUMINA_PROFILE_END(3, alphaTest);
#endif
            continue;
        }
        // Glass coverage is independent of alpha, including completely clear texels.
        // Its color/optics are fetched only for the final committed hit. Particles keep alpha coverage.
        if (layerType > 0.5 && layerType < 1.5 && (curFlags & 16u) == 0u) {
#ifdef LUMINA_PROFILE_TAKER
            LUMINA_PROFILE_END(3, alphaTest);
#endif
            nearestT = hitT;
            rayQueryConfirmIntersectionEXT(query);
            continue;
        }
        float alpha;
        if ((curFlags & 1u) != 0u) {
            uint width = curTexturePixels.words[0];
            uint height = curTexturePixels.words[1];
            uvec2 px = min(uvec2(clamp(uv, vec2(0.0), vec2(1.0)) * vec2(width, height)), uvec2(width - 1u, height - 1u));
            alpha = unpackUnorm4x8(curTexturePixels.words[2u + px.y * width + px.x]).a;
        } else {
            alpha = textureLod(blockAtlas, uv, 0.0).a;
        }
        if ((curFlags & 2u) != 0u) {
            alpha *= unpackUnorm4x8(record.frame.w).a;
        }
        bool opaque;
        bool transmits;
        if ((curFlags & 16u) != 0u) {
            opaque = alpha >= 0.01;
            transmits = false;
        } else {
            luminaHitOpacity(vec4(0.0, 0.0, 0.0, alpha), layerType, opaque, transmits);
        }
#ifdef LUMINA_PROFILE_TAKER
        LUMINA_PROFILE_END(3, alphaTest);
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
        LUMINA_PROFILE_END(7, confirmHit);
#endif
    }
    if (rayQueryGetIntersectionTypeEXT(query, true) == gl_RayQueryCommittedIntersectionNoneEXT) {
        result = luminaEmptyBounceHit();
        return false;
    }
#ifdef LUMINA_PROFILE_TAKER
    LUMINA_PROFILE_BEGIN(finalHit);
#endif
    float hitT = rayQueryGetIntersectionTEXT(query, true);
    uvec2 attr = luminaTriangleAttrIndex(query, true);
    vec2 bary = rayQueryGetIntersectionBarycentricsEXT(query, true);
    float footprint = coneWidth + hitT * coneSpread;
    LuminaGeometryInfo committedGeom = geometry[attr.x];
    LuminaTriangle tri = luminaLoadTriangle(committedGeom, attr.y);
    if ((committedGeom.flags & 8u) != 0u) {
        mat3 objectToWorld = mat3(rayQueryGetIntersectionObjectToWorldEXT(query, true));
        mat3 worldToObject = mat3(rayQueryGetIntersectionWorldToObjectEXT(query, true));
        // Records store the triangle winding normal. Reflections reverse that winding;
        // the paired tangent handedness is unchanged when the normal follows it.
        float orientation = determinant(objectToWorld) < 0.0 ? -1.0 : 1.0;
        tri.normal = normalize(transpose(worldToObject) * tri.normal) * orientation;
        vec3 tangent = objectToWorld * tri.tangent;
        // Hit shading normalizes valid tangents and supplies a basis for missing ones.
        tri.tangent = tangent - tri.normal * dot(tri.normal, tangent);
    }
    result = luminaMakeBounceHit(worldOrigin, direction, hitT, tri, bary, footprint);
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
            // Billboards face the camera; shade with world up like the raster primary.
            result.geometricNormal = vec3(0.0, 1.0, 0.0);
        }
        result.emissionLevel = tri.emissionLevel;
    }
    if (result.translucentLayer && result.blockMaterial) {
        vec4 properties = textureLod(luminaMaterialAtlas, vec3(result.uv, 2.0), result.lod);
        result.transmissionWeight = clamp(properties.b, 0.0, 1.0);
        uint packedProperties = uint(round(properties.a * 255.0));
        float materialIor = mix(1.0, 3.0, float(packedProperties & 127u) / 127.0);
        result.isWater = materialIor < 1.38;
        result.ior = result.isWater ? materialIor : (traceParams.w > 0.0 ? traceParams.w : materialIor);
        if (tri.emissionLevel < 0.0) {
            result.emissionLevel = -tri.emissionLevel * properties.g;
        }
    }
#ifdef LUMINA_PROFILE_TAKER
    LUMINA_PROFILE_END(4, finalHit);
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

// Minecraft glass is a full block (faces on block boundaries) or a pane (faces at 7/16 and
// 9/16). Returns the slab thickness behind an axis-aligned entry face, or 0 when unknown.
// Scene positions are offset by whole blocks, so their fractions are block-local.
float luminaGlassThickness(vec3 position, vec3 faceNormal) {
    vec3 a = abs(faceNormal);
    if (max(a.x, max(a.y, a.z)) < 0.999) return 0.0;
    float coord = a.x > 0.999 ? position.x : (a.y > 0.999 ? position.y : position.z);
    float f = fract(coord + 0.004) - 0.004;
    if (abs(f) < 0.003) return 1.0;
    if (abs(f - 0.4375) < 0.003 || abs(f - 0.5625) < 0.003) return 0.125;
    return 0.0;
}

// Medium cell codes, matching SectionCapture.mediumCells. Waterlogged and partial blocks read as
// OTHER; water cells can still hold entities the map cannot see, so only glass shadow
// connections walk water (atWalkWater), and paths always trace it.
const uint LUMINA_CELL_AIR = 0u;
const uint LUMINA_CELL_WATER = 1u;
const uint LUMINA_CELL_GLASS = 2u; // 2..18: one code per glass block type
const uint LUMINA_CELL_OTHER = 255u;

uint luminaMediumCell(LuminaGeometryInfo info, ivec3 local) {
    uint index = uint(((local.y + 1) * 18 + (local.z + 1)) * 18 + (local.x + 1));
    return (info.mediumCells.words[index >> 2u] >> ((index & 3u) * 8u)) & 255u;
}

struct LuminaGlassCrossing {
    float distance;     // travelled inside the glass; 0: unresolved, trace inside instead
    vec3 position;      // on the exit face
    vec3 exitNormal;    // outward normal of the exit face
    vec3 direction;     // refracted out of the exit face
    float transmission; // exit Fresnel transmission
    uint exitCell;      // LUMINA_CELL_AIR or LUMINA_CELL_WATER
};

// Crosses glass from its entry face without a ray. Panes exit their far face; glass blocks walk
// their section's cells to the first cell of another kind. The exit refracts into that cell's
// medium; total internal reflection mirrors the direction and keeps walking.
// faceNormal points out of the entry face; insideDirection is already refracted.
LuminaGlassCrossing luminaCrossGlass(vec3 position, vec3 faceNormal, vec3 insideDirection, float ior, uint table) {
    LuminaGlassCrossing crossing;
    crossing.distance = 0.0;
    crossing.exitCell = LUMINA_CELL_AIR;
    float cosInside = dot(insideDirection, -faceNormal);
    float slab = luminaGlassThickness(position, faceNormal);
    if (slab <= 0.0 || cosInside <= 1.0e-3) return crossing;
    vec3 dir = insideDirection;
    vec3 exitNormal = -faceNormal;
    float travelled = slab / cosInside;
    vec3 exit = position + dir * travelled;
    if (slab < 1.0) {
        if (any(notEqual(floor(position + dir * 1.0e-3), floor(position + dir * (travelled - 1.0e-3))))) return crossing;
    } else {
        if (table == 0xFFFFFFFFu) return crossing;
        LuminaGeometryInfo info = geometry[table];
        if (uint64_t(info.mediumCells) == 0ul) return crossing;
        vec3 start = position - vec3((ivec3(info.sectionX, info.sectionY, info.sectionZ) - sceneData.xyz) * 16);
        vec3 p = start;
        ivec3 cell = ivec3(floor(p + dir * 1.0e-3));
        if (any(lessThan(cell, ivec3(-1))) || any(greaterThan(cell, ivec3(16)))) return crossing;
        uint glass = luminaMediumCell(info, cell);
        if (glass < LUMINA_CELL_GLASS || glass == LUMINA_CELL_OTHER) return crossing;
        travelled = 0.0;
        for (int i = 0; ; ++i) {
            if (i == 32) return crossing;
            vec3 far = vec3(cell) + step(vec3(0.0), dir);
            vec3 t = mix((far - p) / dir, vec3(1.0e30), lessThan(abs(dir), vec3(1.0e-6)));
            int axis = t.x < t.y ? (t.x < t.z ? 0 : 2) : (t.y < t.z ? 1 : 2);
            float segment = max(t[axis], 0.0);
            p += dir * segment;
            travelled += segment;
            ivec3 next = cell;
            next[axis] += dir[axis] > 0.0 ? 1 : -1;
            if (any(lessThan(next, ivec3(-1))) || any(greaterThan(next, ivec3(16)))) return crossing;
            uint code = luminaMediumCell(info, next);
            if (code == glass) { cell = next; continue; }
            if (code != LUMINA_CELL_AIR && code != LUMINA_CELL_WATER) return crossing;
            exitNormal = vec3(0.0);
            exitNormal[axis] = sign(dir[axis]);
            float outside = code == LUMINA_CELL_WATER ? LUMINA_WATER_IOR : 1.0;
            vec3 refracted = refract(dir, -exitNormal, ior / outside);
            if (dot(refracted, refracted) > 1.0e-8) {
                crossing.exitCell = code;
                break;
            }
            dir[axis] = -dir[axis]; // total internal reflection
        }
        exit = position + (p - start);
    }
    float outside = crossing.exitCell == LUMINA_CELL_WATER ? LUMINA_WATER_IOR : 1.0;
    vec3 refracted = refract(dir, -exitNormal, ior / outside);
    if (dot(refracted, refracted) <= 1.0e-8) return crossing; // TIR at a pane cannot happen
    crossing.distance = travelled;
    crossing.position = exit;
    crossing.exitNormal = exitNormal;
    crossing.direction = normalize(refracted);
    crossing.transmission = 1.0 - luminaDielectricFresnel(dot(dir, exitNormal), ior, outside);
    return crossing;
}

// Glass entered from air that luminaCrossGlass can cross. Its entry face has no coincident
// solid behind it, so it needs no contact probe.
bool luminaWalkableGlass(LuminaBounceHit hit, vec3 direction) {
    if (hit.isWater || dot(hit.geometricNormal, direction) >= 0.0) return false;
    float slab = luminaGlassThickness(hit.position, hit.geometricNormal);
    if (slab <= 0.0 || slab < 1.0) return slab > 0.0;
    LuminaGeometryInfo info = geometry[hit.triangleId.x];
    if (uint64_t(info.mediumCells) == 0ul) return false;
    ivec3 cell = ivec3(floor(hit.position + direction * 1.0e-3 -
        vec3((ivec3(info.sectionX, info.sectionY, info.sectionZ) - sceneData.xyz) * 16)));
    if (any(lessThan(cell, ivec3(-1))) || any(greaterThan(cell, ivec3(16)))) return false;
    uint code = luminaMediumCell(info, cell);
    return code >= LUMINA_CELL_GLASS && code != LUMINA_CELL_OTHER;
}

// Per-block divergence of a water hit's mapped normal in its plane: positive under crests, which
// focus transmitted light. Map +x follows the tangent (+u), +y the bitangent (-v).
// ponytail: assumes 16 texels per block (vanilla water); other pack resolutions only rescale it.
float luminaWaterNormalDivergence(LuminaBounceHit hit) {
    float lod = max(hit.lod, 0.0);
    vec2 step = exp2(lod) / vec2(textureSize(luminaMaterialAtlas, 0).xy);
    float dx = luminaDecodeNormalXY(textureLod(luminaMaterialAtlas, vec3(hit.uv + vec2(step.x, 0.0), 0.0), lod).rg).x -
        luminaDecodeNormalXY(textureLod(luminaMaterialAtlas, vec3(hit.uv - vec2(step.x, 0.0), 0.0), lod).rg).x;
    float dy = luminaDecodeNormalXY(textureLod(luminaMaterialAtlas, vec3(hit.uv - vec2(0.0, step.y), 0.0), lod).rg).y -
        luminaDecodeNormalXY(textureLod(luminaMaterialAtlas, vec3(hit.uv + vec2(0.0, step.y), 0.0), lod).rg).y;
    return (dx + dy) * 16.0 / (2.0 * exp2(lod));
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
