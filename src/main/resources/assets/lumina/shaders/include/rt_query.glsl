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
struct LuminaGeometryInfo {
    LuminaPrimitiveRefBuffer primitiveRefs;
    LuminaPlacementBuffer placements;
    LuminaCanonicalMeshTable meshes;
    LuminaAttributeBuffer fallbackAttrs;
    LuminaAttributeBuffer shading;
    LuminaPositionBuffer positions;
    uint primitiveRefBase;
    uint primitiveCount;
    uint flags;
    uint revision;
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
    LuminaCanonicalMeshInfo mesh = info.meshes.meshes[placement.meshId];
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
        LuminaCanonicalMeshInfo mesh = info.meshes.meshes[placement.meshId];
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

void luminaFetchTriangleHit(
    uvec2 attr, vec2 barycentric,
    out float lightLevel, out vec4 texel
) {
    vec2 uv;
    bool translucentLayer;
    luminaFetchTriangleCandidate(attr, barycentric, uv, texel, translucentLayer);
    lightLevel = luminaResolveEmissionLevel(luminaShadingValue(attr, 0u), uv);
}

void luminaFetchTriangleShading(
    uvec2 attr, vec2 barycentric,
    out float lightLevel, out vec4 texel, out vec2 uv,
    out vec3 geometricNormal, out vec3 tangent, out float handedness, out vec3 tint
) {
    vec3 w = vec3(1.0 - barycentric.x - barycentric.y, barycentric);
    uv = vec2(
        dot(w, vec3(luminaAttrValue(attr, 2u), luminaAttrValue(attr, 4u), luminaAttrValue(attr, 6u))),
        dot(w, vec3(luminaAttrValue(attr, 3u), luminaAttrValue(attr, 5u), luminaAttrValue(attr, 7u)))
    );
    lightLevel = luminaResolveEmissionLevel(luminaShadingValue(attr, 0u), uv);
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
    float lightLevel;
    float blasRevision;
    vec3 transmission;
    bool translucentLayer;
    float transmissionWeight;
    float ior;
    uint physicalPrimitive;
    uvec2 attr;
};

struct LuminaDirectedPathResult {
    vec3 emissiveRadiance;
    vec3 escapeThroughput;
    LuminaBounceHit opaqueHit;
    float firstEmissiveDistance;
    // First terminal source, kept separate from aggregate legacy radiance.
    vec3 firstEmissiveRawRadiance;
    vec3 firstEmissiveTransmission;
    vec3 firstEmissivePosition;
    float firstEmissiveBlasRevision;
    uvec2 firstEmissiveAttr;
    uint firstEmissivePhysicalPrimitive;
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
    hit.lightLevel = 0.0;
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
        attr, barycentric,
        hit.lightLevel, hit.texel, hit.uv,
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

#ifdef LUMINA_BSDF_GLSL
bool luminaPrimarySurfaceFromBlasEx(
    vec3 surfacePos,
    vec3 geometricNormal,
    out LuminaHitSurface surface,
    out vec3 accurateGeometricNormal,
    out float blasRevision
) {
    accurateGeometricNormal = normalize(geometricNormal);
    blasRevision = 0.0;
    vec3 direction = -normalize(geometricNormal);
    vec3 origin = surfacePos - direction * 0.01;
    rayQueryEXT query;
    rayQueryInitializeEXT(
        query,
        sceneTlas,
        gl_RayFlagsSkipClosestHitShaderEXT,
        0xFFu,
        origin,
        0.001,
        direction,
        0.02
    );
    while (rayQueryProceedEXT(query)) {
        if (rayQueryGetIntersectionTypeEXT(query, false) != gl_RayQueryCandidateIntersectionTriangleEXT) continue;
        uvec2 attr = luminaTriangleAttrIndex(query, false);
        float lightLevel;
        vec4 texel;
        luminaFetchTriangleHit(
            attr, rayQueryGetIntersectionBarycentricsEXT(query, false), lightLevel, texel
        );
        bool opaque;
        bool transmits;
        luminaHitOpacity(texel, luminaAttrTranslucentLayer(attr), opaque, transmits);
        if (opaque) rayQueryConfirmIntersectionEXT(query);
    }
    if (rayQueryGetIntersectionTypeEXT(query, true) == gl_RayQueryCommittedIntersectionNoneEXT) return false;

    float hitT = rayQueryGetIntersectionTEXT(query, true);
    uvec2 attr = luminaTriangleAttrIndex(query, true);
    LuminaBounceHit hit = luminaMakeBounceHit(
        origin,
        direction,
        hitT,
        attr,
        rayQueryGetIntersectionBarycentricsEXT(query, true),
        vec3(1.0)
    );
    vec3 hitNormal = hit.geometricNormal;
    float handedness = hit.tangentHandedness;
    if (dot(hitNormal, direction) > 0.0) {
        hitNormal = -hitNormal;
        handedness = -handedness;
    }
    surface = luminaSurfaceFromHit(
        hit.texel,
        hit.tint,
        hit.uv,
        hitNormal,
        hit.tangent,
        handedness
    );
    accurateGeometricNormal = hitNormal;
    blasRevision = hit.blasRevision;
    return true;
}

bool luminaPrimarySurfaceFromBlas(
    vec3 surfacePos,
    vec3 geometricNormal,
    out LuminaHitSurface surface
) {
    vec3 unusedGeometricNormal;
    float unusedBlasRevision;
    return luminaPrimarySurfaceFromBlasEx(
        surfacePos, geometricNormal, surface, unusedGeometricNormal, unusedBlasRevision
    );
}
#endif

#define LUMINA_ANY_HIT_VISIBILITY(query, transmission, earlyOut) \
    if (rayQueryGetIntersectionTypeEXT(query, false) == gl_RayQueryCandidateIntersectionTriangleEXT) { \
        uvec2 _attr = luminaTriangleAttrIndex(query, false); \
        float _level; vec4 _texel; \
        luminaFetchTriangleHit(_attr, rayQueryGetIntersectionBarycentricsEXT(query, false), _level, _texel); \
        bool _opaque; bool _transmits; \
        luminaHitOpacity(_texel, luminaAttrTranslucentLayer(_attr), _opaque, _transmits); \
        if (_opaque) { \
            rayQueryConfirmIntersectionEXT(query); \
        } else if (_transmits) { \
            transmission *= luminaTranslucentTransmission(_texel); \
            if (dot(transmission, transmission) <= 0.000001) { earlyOut } \
        } \
    }

vec3 luminaRayQueryVisibility(
    vec3 worldOrigin, vec3 direction, float maxDistance
) {
    rayQueryEXT query;
    rayQueryInitializeEXT(
        query,
        sceneTlas,
        gl_RayFlagsSkipClosestHitShaderEXT,
        0xFFu,
        worldOrigin,
        LUMINA_RAY_T_MIN,
        direction,
        maxDistance
    );
    vec3 transmission = vec3(1.0);
    while (rayQueryProceedEXT(query)) {
        LUMINA_ANY_HIT_VISIBILITY(query, transmission, return vec3(0.0);)
    }
    if (rayQueryGetIntersectionTypeEXT(query, true) != gl_RayQueryCommittedIntersectionNoneEXT) {
        return vec3(0.0);
    }
    return transmission;
}

vec3 luminaRayQueryToLight(vec3 worldOrigin, vec3 direction, float maxDistance) {
    return luminaRayQueryVisibility(worldOrigin, direction, maxDistance);
}

#ifndef LUMINA_PATH_MAX_EVENTS
#define LUMINA_PATH_MAX_EVENTS 16
#endif

LuminaDirectedPathResult luminaRayQueryDirectedPathEx(
    vec3 worldOrigin,
    vec3 direction,
    float maxDistance,
    float blockLightIntensity
) {
    LuminaDirectedPathResult result;
    result.emissiveRadiance = vec3(0.0);
    result.escapeThroughput = vec3(0.0);
    result.opaqueHit = luminaEmptyBounceHit();
    result.firstEmissiveDistance = maxDistance + 1.0;
    result.firstEmissiveRawRadiance = vec3(0.0);
    result.firstEmissiveTransmission = vec3(0.0);
    result.firstEmissivePosition = vec3(0.0);
    result.firstEmissiveBlasRevision = 0.0;
    result.firstEmissiveAttr = uvec2(0u);
    result.firstEmissivePhysicalPrimitive = 0u;

    float eventT[LUMINA_PATH_MAX_EVENTS];
    vec3 eventLi[LUMINA_PATH_MAX_EVENTS];
    vec3 eventTransmit[LUMINA_PATH_MAX_EVENTS];
    uvec2 eventAttr[LUMINA_PATH_MAX_EVENTS];
    uint eventPhysicalPrimitive[LUMINA_PATH_MAX_EVENTS];
    vec2 eventBary[LUMINA_PATH_MAX_EVENTS];
    bool eventOpaque[LUMINA_PATH_MAX_EVENTS];
    int eventCount = 0;
    float blockerT = maxDistance + 1.0;

    rayQueryEXT query;
    rayQueryInitializeEXT(
        query,
        sceneTlas,
        gl_RayFlagsSkipClosestHitShaderEXT,
        0xFFu,
        worldOrigin,
        LUMINA_RAY_T_MIN,
        direction,
        maxDistance
    );

    while (rayQueryProceedEXT(query)) {
        if (rayQueryGetIntersectionTypeEXT(query, false) != gl_RayQueryCandidateIntersectionTriangleEXT) {
            continue;
        }
        float hitT = rayQueryGetIntersectionTEXT(query, false);
        if (hitT >= blockerT) {
            continue;
        }

        uvec2 attr = luminaTriangleAttrIndex(query, false);
        vec2 bary = rayQueryGetIntersectionBarycentricsEXT(query, false);
        vec2 uv;
        vec4 texel;
        bool translucentLayer;
        luminaFetchTriangleCandidate(attr, bary, uv, texel, translucentLayer);
        float lightLevel = luminaResolveEmissionLevel(luminaShadingValue(attr, 0u), uv);
        bool bright = luminaHasBrightness(lightLevel);
        bool opaque;
        bool transmits;
        luminaHitOpacity(texel, translucentLayer, opaque, transmits);

        // Emission and opacity are independent: invisible emissive texels remain events.
        if (!bright && !opaque && !transmits) {
            continue;
        }

        if (opaque) {
            rayQueryConfirmIntersectionEXT(query);
            blockerT = hitT;
            int kept = 0;
            for (int i = 0; i < LUMINA_PATH_MAX_EVENTS; ++i) {
                if (i >= eventCount) break;
                if (eventT[i] < blockerT) {
                    eventT[kept] = eventT[i];
                    eventLi[kept] = eventLi[i];
                    eventTransmit[kept] = eventTransmit[i];
                    eventAttr[kept] = eventAttr[i];
                    eventPhysicalPrimitive[kept] = eventPhysicalPrimitive[i];
                    eventBary[kept] = eventBary[i];
                    eventOpaque[kept] = eventOpaque[i];
                    kept++;
                }
            }
            eventCount = kept;
            // Shade only the final committed opaque hit after traversal.
            continue;
        }

        vec3 transmit = transmits ? luminaTranslucentTransmission(texel) : vec3(1.0);
        if (eventCount < LUMINA_PATH_MAX_EVENTS) {
            vec3 li = luminaDirectBrightness(texel, lightLevel, blockLightIntensity);
            int slot = eventCount;
            for (int i = 0; i < LUMINA_PATH_MAX_EVENTS; ++i) {
                if (i >= eventCount) break;
                if (hitT < eventT[i]) {
                    slot = i;
                    break;
                }
            }
            for (int i = eventCount; i > slot; --i) {
                eventT[i] = eventT[i - 1];
                eventLi[i] = eventLi[i - 1];
                eventTransmit[i] = eventTransmit[i - 1];
                eventAttr[i] = eventAttr[i - 1];
                eventPhysicalPrimitive[i] = eventPhysicalPrimitive[i - 1];
                eventBary[i] = eventBary[i - 1];
                eventOpaque[i] = eventOpaque[i - 1];
            }
            eventT[slot] = hitT;
            eventLi[slot] = li;
            eventTransmit[slot] = transmit;
            eventAttr[slot] = attr;
            eventPhysicalPrimitive[slot] = luminaTrianglePhysicalPrimitive(query, false);
            eventBary[slot] = bary;
            eventOpaque[slot] = false;
            eventCount++;
        } else if (hitT < eventT[eventCount - 1]) {
            vec3 li = luminaDirectBrightness(texel, lightLevel, blockLightIntensity);
            int slot = eventCount - 1;
            for (int i = 0; i < LUMINA_PATH_MAX_EVENTS; ++i) {
                if (hitT < eventT[i]) {
                    slot = i;
                    break;
                }
            }
            for (int i = eventCount - 1; i > slot; --i) {
                eventT[i] = eventT[i - 1];
                eventLi[i] = eventLi[i - 1];
                eventTransmit[i] = eventTransmit[i - 1];
                eventAttr[i] = eventAttr[i - 1];
                eventPhysicalPrimitive[i] = eventPhysicalPrimitive[i - 1];
                eventBary[i] = eventBary[i - 1];
                eventOpaque[i] = eventOpaque[i - 1];
            }
            eventT[slot] = hitT;
            eventLi[slot] = li;
            eventTransmit[slot] = transmit;
            eventAttr[slot] = attr;
            eventPhysicalPrimitive[slot] = luminaTrianglePhysicalPrimitive(query, false);
            eventBary[slot] = bary;
            eventOpaque[slot] = false;
        }
    }

    if (rayQueryGetIntersectionTypeEXT(query, true) != gl_RayQueryCommittedIntersectionNoneEXT) {
        float committedT = rayQueryGetIntersectionTEXT(query, true);
        blockerT = committedT;
        int kept = 0;
        for (int i = 0; i < LUMINA_PATH_MAX_EVENTS; ++i) {
            if (i >= eventCount) break;
            if (eventT[i] < blockerT) {
                eventT[kept] = eventT[i];
                eventLi[kept] = eventLi[i];
                eventTransmit[kept] = eventTransmit[i];
                eventAttr[kept] = eventAttr[i];
                eventPhysicalPrimitive[kept] = eventPhysicalPrimitive[i];
                eventBary[kept] = eventBary[i];
                eventOpaque[kept] = eventOpaque[i];
                kept++;
            }
        }
        eventCount = kept;
        uvec2 attr = luminaTriangleAttrIndex(query, true);
        vec2 bary = rayQueryGetIntersectionBarycentricsEXT(query, true);
        result.opaqueHit = luminaMakeBounceHit(
            worldOrigin, direction, committedT, attr, bary, vec3(1.0)
        );
        if (eventCount < LUMINA_PATH_MAX_EVENTS) {
            eventT[eventCount] = committedT;
            eventLi[eventCount] = luminaDirectBrightness(
                result.opaqueHit.texel, result.opaqueHit.lightLevel, blockLightIntensity
            );
            eventTransmit[eventCount] = vec3(1.0);
            eventAttr[eventCount] = attr;
            eventPhysicalPrimitive[eventCount] = luminaTrianglePhysicalPrimitive(query, true);
            eventBary[eventCount] = bary;
            eventOpaque[eventCount] = true;
            eventCount++;
        }
    }

    vec3 throughput = vec3(1.0);
    bool blocked = false;
#ifdef LUMINA_BSDF_GLSL
    bool firstEmissiveSet = false;
#endif
    for (int i = 0; i < LUMINA_PATH_MAX_EVENTS; ++i) {
        if (i >= eventCount) break;
        if (eventT[i] >= blockerT && !eventOpaque[i]) {
            continue;
        }
        if (dot(eventLi[i], eventLi[i]) > 1.0e-12) {
            result.emissiveRadiance += throughput * eventLi[i];
            result.firstEmissiveDistance = min(result.firstEmissiveDistance, eventT[i]);
#ifdef LUMINA_BSDF_GLSL
            if (!firstEmissiveSet) {
                float eventLightLevel;
                vec4 eventTexel;
                vec2 eventUv;
                vec3 eventNormal;
                vec3 eventTangent;
                float eventHandedness;
                vec3 eventTint;
                luminaFetchTriangleShading(
                    eventAttr[i], eventBary[i], eventLightLevel, eventTexel, eventUv,
                    eventNormal, eventTangent, eventHandedness, eventTint
                );
                if (dot(eventNormal, direction) > 0.0) {
                    eventNormal = -eventNormal;
                    eventHandedness = -eventHandedness;
                }
                LuminaHitSurface eventSurface = luminaSurfaceFromHit(
                    eventTexel, eventTint, eventUv, eventNormal, eventTangent, eventHandedness
                );
                vec3 rawRadiance = eventSurface.emissionRadiance * blockLightIntensity;
                if (dot(rawRadiance, rawRadiance) <= 1.0e-12) rawRadiance = eventLi[i];
                result.firstEmissiveRawRadiance = rawRadiance;
                result.firstEmissiveTransmission = throughput;
                result.firstEmissivePosition = worldOrigin + direction * eventT[i];
                result.firstEmissiveBlasRevision = luminaTriangleRevision(eventAttr[i]);
                result.firstEmissiveAttr = eventAttr[i];
                result.firstEmissivePhysicalPrimitive = eventPhysicalPrimitive[i];
                firstEmissiveSet = true;
            }
#endif
        }
        if (eventOpaque[i]) {
            if (result.opaqueHit.hit) {
                result.opaqueHit.transmission = throughput;
            }
            blocked = true;
            break;
        }
        throughput *= eventTransmit[i];
        if (dot(throughput, throughput) <= 1.0e-12) {
            blocked = true;
            break;
        }
    }

    if (!blocked && blockerT > maxDistance) {
        result.escapeThroughput = throughput;
    }
    return result;
}

// Sun uses the accepted sorted nearest-N walker with emissive contribution disabled.
void luminaRayQueryDirectedPathSun(
    vec3 worldOrigin,
    vec3 direction,
    float maxDistance,
    out vec3 outThroughput
) {
    outThroughput = vec3(0.0);
    float eventT[LUMINA_PATH_MAX_EVENTS];
    vec3 eventTransmit[LUMINA_PATH_MAX_EVENTS];
    bool eventOpaque[LUMINA_PATH_MAX_EVENTS];
    int eventCount = 0;
    float blockerT = maxDistance + 1.0;

    rayQueryEXT query;
    rayQueryInitializeEXT(
        query, sceneTlas, gl_RayFlagsSkipClosestHitShaderEXT, 0xFFu,
        worldOrigin, LUMINA_RAY_T_MIN, direction, maxDistance
    );

    while (rayQueryProceedEXT(query)) {
        if (rayQueryGetIntersectionTypeEXT(query, false) != gl_RayQueryCandidateIntersectionTriangleEXT) continue;
        float hitT = rayQueryGetIntersectionTEXT(query, false);
        if (hitT >= blockerT) continue;

        uvec2 attr = luminaTriangleAttrIndex(query, false);
        vec2 uv;
        vec4 texel;
        bool translucentLayer;
        luminaFetchTriangleCandidate(
            attr, rayQueryGetIntersectionBarycentricsEXT(query, false), uv, texel, translucentLayer
        );
        bool opaque;
        bool transmits;
        luminaHitOpacity(texel, translucentLayer, opaque, transmits);
        if (!opaque && !transmits) continue;
        vec3 transmit = transmits ? luminaTranslucentTransmission(texel) : vec3(1.0);

        if (opaque) {
            rayQueryConfirmIntersectionEXT(query);
            blockerT = hitT;
            int kept = 0;
            for (int i = 0; i < LUMINA_PATH_MAX_EVENTS; ++i) {
                if (i >= eventCount) break;
                if (eventT[i] < blockerT) {
                    eventT[kept] = eventT[i];
                    eventTransmit[kept] = eventTransmit[i];
                    eventOpaque[kept] = eventOpaque[i];
                    kept++;
                }
            }
            eventCount = kept;
        }

        if (eventCount < LUMINA_PATH_MAX_EVENTS) {
            int slot = eventCount;
            for (int i = 0; i < LUMINA_PATH_MAX_EVENTS; ++i) {
                if (i >= eventCount) break;
                if (hitT < eventT[i]) { slot = i; break; }
            }
            for (int i = eventCount; i > slot; --i) {
                eventT[i] = eventT[i - 1];
                eventTransmit[i] = eventTransmit[i - 1];
                eventOpaque[i] = eventOpaque[i - 1];
            }
            eventT[slot] = hitT;
            eventTransmit[slot] = transmit;
            eventOpaque[slot] = opaque;
            eventCount++;
        } else if (hitT < eventT[eventCount - 1]) {
            int slot = eventCount - 1;
            for (int i = 0; i < LUMINA_PATH_MAX_EVENTS; ++i) {
                if (hitT < eventT[i]) { slot = i; break; }
            }
            for (int i = eventCount - 1; i > slot; --i) {
                eventT[i] = eventT[i - 1];
                eventTransmit[i] = eventTransmit[i - 1];
                eventOpaque[i] = eventOpaque[i - 1];
            }
            eventT[slot] = hitT;
            eventTransmit[slot] = transmit;
            eventOpaque[slot] = opaque;
        }
    }

    if (rayQueryGetIntersectionTypeEXT(query, true) != gl_RayQueryCommittedIntersectionNoneEXT) {
        float committedT = rayQueryGetIntersectionTEXT(query, true);
        if (committedT < blockerT) {
            blockerT = committedT;
            int kept = 0;
            for (int i = 0; i < LUMINA_PATH_MAX_EVENTS; ++i) {
                if (i >= eventCount) break;
                if (eventT[i] < blockerT) {
                    eventT[kept] = eventT[i];
                    eventTransmit[kept] = eventTransmit[i];
                    eventOpaque[kept] = eventOpaque[i];
                    kept++;
                }
            }
            eventCount = kept;
            if (eventCount < LUMINA_PATH_MAX_EVENTS) {
                eventT[eventCount] = committedT;
                eventTransmit[eventCount] = vec3(1.0);
                eventOpaque[eventCount] = true;
                eventCount++;
            }
        }
    }

    vec3 throughput = vec3(1.0);
    bool blocked = false;
    for (int i = 0; i < LUMINA_PATH_MAX_EVENTS; ++i) {
        if (i >= eventCount) break;
        if (eventT[i] >= blockerT && !eventOpaque[i]) continue;
        if (eventOpaque[i]) { blocked = true; break; }
        throughput *= eventTransmit[i];
        if (dot(throughput, throughput) <= 1.0e-12) { blocked = true; break; }
    }
    if (!blocked && blockerT > maxDistance) outThroughput = throughput;
}

vec3 luminaRayQuerySun(
    vec3 worldOrigin,
    vec3 direction,
    float maxDistance
) {
    vec3 throughput;
    luminaRayQueryDirectedPathSun(worldOrigin, direction, maxDistance, throughput);
    return throughput;
}

bool luminaSurfaceDirectBrightness(
    vec3 surfacePos,
    vec3 worldNormal,
    float blockLightIntensity,
    out vec3 radiance,
    out float blasRevision
) {
    radiance = vec3(0.0);
    blasRevision = 0.0;
    vec3 dir = -normalize(worldNormal);
    vec3 origin = surfacePos + worldNormal * 0.002;
    rayQueryEXT query;
    rayQueryInitializeEXT(
        query,
        sceneTlas,
        gl_RayFlagsSkipClosestHitShaderEXT,
        0xFFu,
        origin,
        0.001,
        dir,
        0.05
    );
    float bestT = 1.0;
    float bestSurfaceT = 1.0;
    while (rayQueryProceedEXT(query)) {
        if (rayQueryGetIntersectionTypeEXT(query, false) != gl_RayQueryCandidateIntersectionTriangleEXT) {
            continue;
        }
        uvec2 attr = luminaTriangleAttrIndex(query, false);
        float t = rayQueryGetIntersectionTEXT(query, false);
        if (t < bestSurfaceT) {
            bestSurfaceT = t;
            blasRevision = luminaTriangleRevision(attr);
        }
        float lightLevel;
        vec4 texel;
        luminaFetchTriangleHit(
            attr, rayQueryGetIntersectionBarycentricsEXT(query, false), lightLevel, texel
        );
        if (!luminaHasBrightness(lightLevel)) continue;
        if (t < bestT) {
            bestT = t;
            radiance = luminaDirectBrightness(texel, lightLevel, blockLightIntensity);
        }
    }
    if (rayQueryGetIntersectionTypeEXT(query, true) != gl_RayQueryCommittedIntersectionNoneEXT) {
        float t = rayQueryGetIntersectionTEXT(query, true);
        uvec2 attr = luminaTriangleAttrIndex(query, true);
        if (t < bestSurfaceT) {
            blasRevision = luminaTriangleRevision(attr);
        }
        if (t < bestT) {
            float lightLevel;
            vec4 texel;
            luminaFetchTriangleHit(
                attr, rayQueryGetIntersectionBarycentricsEXT(query, true), lightLevel, texel
            );
            radiance = luminaDirectBrightness(texel, lightLevel, blockLightIntensity);
        }
    }
    return dot(radiance, radiance) > 1.0e-8;
}

bool luminaSurfaceDirectBrightness(
    vec3 surfacePos, vec3 worldNormal, float blockLightIntensity, out vec3 radiance
) {
    float unusedBlasRevision;
    return luminaSurfaceDirectBrightness(
        surfacePos, worldNormal, blockLightIntensity, radiance, unusedBlasRevision
    );
}

#endif
