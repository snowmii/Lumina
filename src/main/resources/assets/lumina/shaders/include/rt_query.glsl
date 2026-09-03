#ifndef LUMINA_RT_QUERY_GLSL
#define LUMINA_RT_QUERY_GLSL

#extension GL_EXT_ray_query : require
#extension GL_EXT_buffer_reference2 : require

#include "lumina_atlas_hit.glsl"

#ifdef LUMINA_BSDF_GLSL
#define LUMINA_PBR_EMISSION_ATLAS luminaPropertiesAtlas
#endif

layout(set = 0, binding = 5) uniform accelerationStructureEXT sceneTlas;
layout(buffer_reference, std430, buffer_reference_align = 4) readonly buffer LuminaAttributeBuffer {
    float values[];
};
layout(buffer_reference, std430, buffer_reference_align = 4) readonly buffer LuminaPositionBuffer {
    float values[];
};
layout(buffer_reference, std430, buffer_reference_align = 4) readonly buffer LuminaLightCellBuffer {
    uint values[];
};
layout(buffer_reference, std430, buffer_reference_align = 4) readonly buffer LuminaPrimitiveRefBuffer {
    uint values[];
};
struct LuminaPlacementInfo {
    uint meshId;
    uint shadingOffset;
    uint flags;
    uint reserved;
};
layout(buffer_reference, std430, buffer_reference_align = 4) readonly buffer LuminaPlacementBuffer {
    LuminaPlacementInfo values[];
};
struct LuminaCanonicalMeshInfo {
    LuminaAttributeBuffer attrs;
    uint attrBase;
    uint primitiveCount;
    uint flags;
    uint reserved;
};
layout(buffer_reference, std430, buffer_reference_align = 8) readonly buffer LuminaCanonicalMeshTable {
    LuminaCanonicalMeshInfo meshes[];
};
layout(buffer_reference, std430, buffer_reference_align = 8) readonly buffer LuminaCanonicalMeshPointer {
    LuminaCanonicalMeshTable table;
};
struct LuminaGeometryInfo {
    LuminaPrimitiveRefBuffer primitiveRefs;
    LuminaPlacementBuffer placements;
    LuminaCanonicalMeshPointer meshes;
    LuminaAttributeBuffer fallbackAttrs;
    LuminaAttributeBuffer shading;
    LuminaPositionBuffer positions;
    LuminaLightCellBuffer lightCells;
    uint primitiveRefBase;
    uint primitiveCount;
    uint flags;
    uint revision;
    int sectionX;
    int sectionY;
    int sectionZ;
    uint reserved;
};
#ifndef LUMINA_MAX_SECTION_GEOMETRIES
#define LUMINA_MAX_SECTION_GEOMETRIES 2u
#endif
layout(std430, set = 0, binding = LUMINA_GEOMETRY_TABLE_BINDING) readonly buffer LuminaGeometryTable {
    LuminaGeometryInfo geometry[];
};

float luminaAttrValue(uvec2 attr, uint component) {
    LuminaGeometryInfo info = geometry[attr.x];
    uint ref = attr.y;
    if ((ref & 0x80000000u) != 0u) {
        return info.fallbackAttrs.values[(ref & 0x7FFFFFFFu) * 19u + component];
    }
    uint placementIndex = ref >> 16u;
    uint primitiveIndex = ref & 0xFFFFu;
    LuminaPlacementInfo placement = info.placements.values[placementIndex];
    LuminaCanonicalMeshInfo mesh = info.meshes.table.meshes[placement.meshId];
    return mesh.attrs.values[mesh.attrBase + primitiveIndex * 15u + component];
}
float luminaShadingValue(uvec2 attr, uint component) {
    LuminaGeometryInfo info = geometry[attr.x];
    uint ref = attr.y;
    if ((ref & 0x80000000u) != 0u) {
        return info.fallbackAttrs.values[(ref & 0x7FFFFFFFu) * 19u + (component == 0u ? 1u : 14u + component)];
    }
    uint placementIndex = ref >> 16u;
    uint primitive = ref & 0xFFFFu;
    LuminaPlacementInfo placement = info.placements.values[placementIndex];
    return info.shading.values[placement.shadingOffset + (primitive >> 1u) * 4u + component];
}
bool luminaGeometryFallback(uvec2 attr) { return (attr.y & 0x80000000u) != 0u; }
float luminaTriangleRevision(uvec2 attr) {
    LuminaGeometryInfo info = geometry[attr.x];
    return luminaGeometryFallback(attr)
        ? info.fallbackAttrs.values[(attr.y & 0x7FFFFFFFu) * 19u + 18u]
        : float(info.revision);
}

float luminaResolveEmissionLevel(float encodedLevel, vec2 uv) {
    if (encodedLevel >= 0.0) return encodedLevel;
#ifdef LUMINA_PBR_EMISSION_ATLAS
    return textureLod(LUMINA_PBR_EMISSION_ATLAS, uv, 0.0).g;
#else
    return 0.0;
#endif
}

const float LUMINA_RAY_ORIGIN_EPSILON = 0.0001;
const float LUMINA_RAY_T_MIN = 0.0;

vec3 luminaOffsetRayOrigin(vec3 surfacePos, vec3 worldNormal, vec3 direction) {
    float side = dot(direction, worldNormal) >= 0.0 ? 1.0 : -1.0;
    return surfacePos + worldNormal * side * LUMINA_RAY_ORIGIN_EPSILON;
}

/** Texture-aware glass/cutout transmission: RGB and alpha control what gets through. */
vec3 luminaTranslucentTransmission(vec4 surface) {
    vec3 color = luminaAtlasSrgbToLinear(
        clamp(surface.rgb, vec3(1.0 / 255.0), vec3(1.0))
    );
    return mix(vec3(1.0), color, sqrt(clamp(surface.a, 0.0, 1.0)));
}

void luminaFetchTriangleCandidate(
    uvec2 attr, vec2 barycentric,
    out vec2 uv, out vec4 texel, out bool translucentLayer
) {
    LuminaGeometryInfo info = geometry[attr.x];
    uint ref = attr.y;
    uint attributeBase;
    if ((ref & 0x80000000u) != 0u) {
        attributeBase = (ref & 0x7FFFFFFFu) * 19u;
        translucentLayer = info.fallbackAttrs.values[attributeBase] > 0.5;
        vec3 w = vec3(1.0 - barycentric.x - barycentric.y, barycentric);
        uv = vec2(
            dot(w, vec3(info.fallbackAttrs.values[attributeBase + 2u], info.fallbackAttrs.values[attributeBase + 4u], info.fallbackAttrs.values[attributeBase + 6u])),
            dot(w, vec3(info.fallbackAttrs.values[attributeBase + 3u], info.fallbackAttrs.values[attributeBase + 5u], info.fallbackAttrs.values[attributeBase + 7u]))
        );
    } else {
        uint placementIndex = ref >> 16u;
        uint primitiveIndex = ref & 0xFFFFu;
        LuminaPlacementInfo placement = info.placements.values[placementIndex];
        LuminaCanonicalMeshInfo mesh = info.meshes.table.meshes[placement.meshId];
        attributeBase = mesh.attrBase + primitiveIndex * 15u;
        translucentLayer = mesh.attrs.values[attributeBase] > 0.5;
        vec3 w = vec3(1.0 - barycentric.x - barycentric.y, barycentric);
        uv = vec2(
            dot(w, vec3(mesh.attrs.values[attributeBase + 2u], mesh.attrs.values[attributeBase + 4u], mesh.attrs.values[attributeBase + 6u])),
            dot(w, vec3(mesh.attrs.values[attributeBase + 3u], mesh.attrs.values[attributeBase + 5u], mesh.attrs.values[attributeBase + 7u]))
        );
    }
    texel = textureLod(blockAtlas, uv, 0.0);
}

float luminaBlockLight(LuminaGeometryInfo info, vec3 worldPosition, vec3 geometricNormal) {
    vec3 sectionOrigin = vec3(ivec3(info.sectionX, info.sectionY, info.sectionZ) - sceneData.xyz) * 16.0;
    ivec3 cell = clamp(ivec3(floor(worldPosition - sectionOrigin - geometricNormal * 0.01)), ivec3(0), ivec3(15));
    uint index = uint(cell.x + cell.y * 16 + cell.z * 256);
    uint level = (info.lightCells.values[index >> 2u] >> ((index & 3u) * 8u)) & 0xFFu;
    return float(level & 0xFu) / 15.0;
}

float luminaSkyLight(LuminaGeometryInfo info, vec3 worldPosition, vec3 geometricNormal) {
    vec3 sectionOrigin = vec3(ivec3(info.sectionX, info.sectionY, info.sectionZ) - sceneData.xyz) * 16.0;
    ivec3 cell = clamp(ivec3(floor(worldPosition - sectionOrigin + geometricNormal * 0.1)), ivec3(0), ivec3(15));
    uint index = uint(cell.x + cell.y * 16 + cell.z * 256);
    uint level = (info.lightCells.values[index >> 2u] >> ((index & 3u) * 8u)) & 0xFFu;
    return float((level >> 4u) & 0xFu);
}

void luminaFetchTriangleShading(
    uvec2 attr, vec2 barycentric, vec3 worldPosition,
    out float emissionLevel, out float blockLight, out float skyLight,
    out vec4 texel, out vec2 uv,
    out vec3 geometricNormal, out vec3 tangent, out float handedness, out vec3 tint
) {
    vec3 w = vec3(1.0 - barycentric.x - barycentric.y, barycentric);
    uv = vec2(
        dot(w, vec3(luminaAttrValue(attr, 2u), luminaAttrValue(attr, 4u), luminaAttrValue(attr, 6u))),
        dot(w, vec3(luminaAttrValue(attr, 3u), luminaAttrValue(attr, 5u), luminaAttrValue(attr, 7u)))
    );
    emissionLevel = luminaResolveEmissionLevel(luminaShadingValue(attr, 0u), uv);
    texel = textureLod(blockAtlas, uv, 0.0);
    geometricNormal = vec3(
        luminaAttrValue(attr, 8u),
        luminaAttrValue(attr, 9u),
        luminaAttrValue(attr, 10u)
    );
    tangent = vec3(
        luminaAttrValue(attr, 11u),
        luminaAttrValue(attr, 12u),
        luminaAttrValue(attr, 13u)
    );
    handedness = luminaAttrValue(attr, 14u);
    tint = vec3(
        luminaShadingValue(attr, 1u),
        luminaShadingValue(attr, 2u),
        luminaShadingValue(attr, 3u)
    );
    blockLight = luminaBlockLight(geometry[attr.x], worldPosition, geometricNormal);
    skyLight = luminaSkyLight(geometry[attr.x], worldPosition, geometricNormal);
}

bool luminaAttrTranslucentLayer(uvec2 attr) {
    return luminaAttrValue(attr, 0u) > 0.5;
}

struct LuminaBounceHit {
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
    float blockLight;
    float skyLight;
    float blasRevision;
    vec3 transmission;
    bool translucentLayer;
    float transmissionWeight;
    float ior;
    uint physicalPrimitive;
    uvec2 attr;
};

LuminaBounceHit luminaEmptyBounceHit() {
    LuminaBounceHit hit;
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
    hit.blockLight = 0.0;
    hit.skyLight = 0.0;
    hit.blasRevision = 0.0;
    hit.transmission = vec3(1.0);
    hit.translucentLayer = false;
    hit.transmissionWeight = 1.0;
    hit.ior = 1.5;
    hit.physicalPrimitive = 0u;
    hit.attr = uvec2(0u);
    return hit;
}

LuminaBounceHit luminaMakeBounceHit(
    vec3 worldOrigin,
    vec3 direction,
    float hitT,
    uvec2 attr,
    vec2 barycentric,
    vec3 transmission
) {
    LuminaBounceHit hit = luminaEmptyBounceHit();
    hit.hit = true;
    hit.distance = hitT;
    hit.position = worldOrigin + direction * hitT;
    hit.transmission = transmission;
    hit.attr = attr;
    luminaFetchTriangleShading(
        attr, barycentric, hit.position,
        hit.emissionLevel, hit.blockLight, hit.skyLight, hit.texel, hit.uv,
        hit.geometricNormal, hit.tangent, hit.tangentHandedness, hit.tint
    );
    hit.blasRevision = luminaTriangleRevision(attr);
    return hit;
}

#ifdef LUMINA_BSDF_GLSL
uint luminaTrianglePhysicalPrimitive(rayQueryEXT query, bool committed);
uvec2 luminaTriangleAttrIndex(rayQueryEXT query, bool committed);
// Giver/taker boundary query. Unlike legacy visibility/path walkers, it confirms
// the nearest accepted translucent hit so transport can choose reflection/refraction.
bool luminaRayQueryNearestMaterial(
    vec3 worldOrigin,
    vec3 direction,
    float maxDistance,
    out LuminaBounceHit result
) {
    result = luminaEmptyBounceHit();
    float nearestT = maxDistance + 1.0;
    rayQueryEXT query;
    rayQueryInitializeEXT(
        query, sceneTlas, gl_RayFlagsSkipClosestHitShaderEXT, 0xFFu,
        worldOrigin, LUMINA_RAY_T_MIN, direction, maxDistance
    );
    while (rayQueryProceedEXT(query)) {
        if (rayQueryGetIntersectionTypeEXT(query, false) != gl_RayQueryCandidateIntersectionTriangleEXT) continue;
        float hitT = rayQueryGetIntersectionTEXT(query, false);
        if (hitT >= nearestT) continue;
        uvec2 attr = luminaTriangleAttrIndex(query, false);
        vec2 bary = rayQueryGetIntersectionBarycentricsEXT(query, false);
        vec2 uv;
        vec4 texel;
        bool translucentLayer;
        luminaFetchTriangleCandidate(attr, bary, uv, texel, translucentLayer);
        bool opaque;
        bool transmits;
        luminaHitOpacity(texel, translucentLayer, opaque, transmits);
        if (!opaque && !transmits) continue;
        nearestT = hitT;
        // Confirming accepted non-opaque candidates lets ray query choose them against
        // generated opaque intersections. Read only the final committed nearest surface.
        rayQueryConfirmIntersectionEXT(query);
    }
    if (rayQueryGetIntersectionTypeEXT(query, true) == gl_RayQueryCommittedIntersectionNoneEXT) {
        return false;
    }
    float hitT = rayQueryGetIntersectionTEXT(query, true);
    uvec2 attr = luminaTriangleAttrIndex(query, true);
    vec2 bary = rayQueryGetIntersectionBarycentricsEXT(query, true);
    result = luminaMakeBounceHit(worldOrigin, direction, hitT, attr, bary, vec3(1.0));
    result.physicalPrimitive = luminaTrianglePhysicalPrimitive(query, true);
    result.translucentLayer = luminaAttrTranslucentLayer(attr);
    if (result.translucentLayer) {
        vec4 properties = textureLod(luminaPropertiesAtlas, result.uv, 0.0);
        result.transmissionWeight = clamp(properties.b, 0.0, 1.0);
        result.ior = mix(1.0, 3.0, clamp(properties.a, 0.0, 1.0));
    }
    return true;
}

bool luminaRayQuerySunVisible(
    vec3 worldOrigin,
    vec3 direction,
    float maxDistance
) {
    rayQueryEXT query;
    rayQueryInitializeEXT(
        query, sceneTlas, gl_RayFlagsTerminateOnFirstHitEXT | gl_RayFlagsSkipClosestHitShaderEXT, 0xFFu,
        worldOrigin, LUMINA_RAY_T_MIN, direction, maxDistance
    );
    while (rayQueryProceedEXT(query)) {
        if (rayQueryGetIntersectionTypeEXT(query, false) != gl_RayQueryCandidateIntersectionTriangleEXT) continue;
        uvec2 attr = luminaTriangleAttrIndex(query, false);
        vec2 bary = rayQueryGetIntersectionBarycentricsEXT(query, false);
        vec2 uv;
        vec4 texel;
        bool translucentLayer;
        luminaFetchTriangleCandidate(attr, bary, uv, texel, translucentLayer);
        bool opaque;
        bool transmits;
        luminaHitOpacity(texel, translucentLayer, opaque, transmits);
        if (opaque) {
            rayQueryConfirmIntersectionEXT(query);
        }
    }
    return rayQueryGetIntersectionTypeEXT(query, true) == gl_RayQueryCommittedIntersectionNoneEXT;
}

bool luminaTraceSunVisibility(
    vec3 origin,
    vec3 sunDir,
    float maxDistance,
    bool hollowGlass,
    inout uint seed,
    out vec3 accumulatedTransmission
) {
    accumulatedTransmission = vec3(1.0);
    vec3 currentOrigin = origin;
    vec3 currentDir = sunDir;
    float remainingDistance = maxDistance;
    bool inMedium = false;
    float mediumIor = 1.0;
    vec3 mediumColor = vec3(1.0);

    for (int queryStep = 0; queryStep < 16; ++queryStep) {
        if (remainingDistance <= 1.0e-4 || dot(accumulatedTransmission, accumulatedTransmission) <= 1.0e-12) {
            return false;
        }
        LuminaBounceHit path;
        bool hit = luminaRayQueryNearestMaterial(currentOrigin, currentDir, remainingDistance, path);

        if (!hit) {
            vec3 segment = inMedium ? luminaBeerLambert(mediumColor, remainingDistance) : vec3(1.0);
            accumulatedTransmission *= segment;
            return dot(accumulatedTransmission, accumulatedTransmission) > 1.0e-12;
        }

        accumulatedTransmission *= inMedium ? luminaBeerLambert(mediumColor, path.distance) : vec3(1.0);
        remainingDistance -= path.distance;
        if (remainingDistance <= 1.0e-4 || dot(accumulatedTransmission, accumulatedTransmission) <= 1.0e-12) {
            return false;
        }

        if (path.translucentLayer) {
            vec3 interfaceNormal = dot(currentDir, path.geometricNormal) < 0.0
                ? normalize(path.geometricNormal) : -normalize(path.geometricNormal);
            bool entering = dot(currentDir, path.geometricNormal) < 0.0;
            float nextIor = entering ? path.ior : 1.0;
            LuminaDielectricSample dielectric = hollowGlass
                ? luminaSampleThinDielectric(
                    currentDir, interfaceNormal, path.ior, path.transmissionWeight, seed
                )
                : luminaSampleDielectric(
                    currentDir, interfaceNormal, inMedium ? mediumIor : 1.0,
                    nextIor, path.transmissionWeight, seed
                );
            if (!dielectric.valid) return false;
            vec3 boundaryColor = luminaTranslucentTransmittance(
                luminaSrgbToLinear(clamp(path.texel.rgb * path.tint, vec3(0.0), vec3(1.0))),
                path.texel.a
            );
            if (dielectric.refracted && hollowGlass) {
                accumulatedTransmission *= boundaryColor;
            } else if (dielectric.refracted) {
                if (entering) {
                    inMedium = true;
                    mediumIor = path.ior;
                    mediumColor = boundaryColor;
                } else {
                    inMedium = false;
                    mediumIor = 1.0;
                    mediumColor = vec3(1.0);
                }
            }
            currentDir = dielectric.direction;
            currentOrigin = luminaOffsetRayOrigin(
                path.position, normalize(path.geometricNormal), dielectric.direction
            );
            continue;
        }

        // Opaque obstacle in direct path to sun: blocked
        return false;
    }
    return false;
}
#endif

uint luminaTrianglePhysicalPrimitive(rayQueryEXT query, bool committed) {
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
    uint tableIndex = geometrySlot * LUMINA_MAX_SECTION_GEOMETRIES + geom;
    return geometry[tableIndex].primitiveRefBase + prim;
}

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
    uint tableIndex = geometrySlot * LUMINA_MAX_SECTION_GEOMETRIES + geom;
    LuminaGeometryInfo info = geometry[tableIndex];
    return uvec2(tableIndex, info.primitiveRefs.values[info.primitiveRefBase + prim]);
}

#endif
