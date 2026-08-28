#ifndef LUMINA_RT_QUERY_GLSL
#define LUMINA_RT_QUERY_GLSL

#extension GL_EXT_ray_query : require

#ifndef LUMINA_EMISSIVE_RADIANCE
#define LUMINA_EMISSIVE_RADIANCE 3.14159265359
#endif

#include "lumina_atlas_hit.glsl"

layout(set = 0, binding = 5) uniform accelerationStructureEXT sceneTlas;
layout(std430, set = 0, binding = LUMINA_NON_OPAQUE_ATTR_BINDING) readonly buffer LuminaNonOpaqueAttrs {
    float luminaNonOpaqueAttrs[];
};

const float LUMINA_RAY_ORIGIN_EPSILON = 0.0001;
const float LUMINA_RAY_T_MIN = 0.0;

vec3 luminaOffsetRayOrigin(vec3 surfacePos, vec3 worldNormal, vec3 direction) {
    float side = dot(direction, worldNormal) >= 0.0 ? 1.0 : -1.0;
    return surfacePos + worldNormal * side * LUMINA_RAY_ORIGIN_EPSILON;
}

/** Texture-aware glass/cutout transmission: RGB is what gets through. */
vec3 luminaTranslucentTransmission(vec4 surface) {
    float alpha = clamp(surface.a, 0.0, 1.0);
    vec3 color = luminaAtlasSrgbToLinear(
        clamp(surface.rgb, vec3(1.0 / 255.0), vec3(1.0))
    );
    // More opaque → stronger texture tint / energy loss; clear → nearly lossless.
    return mix(vec3(1.0), color, alpha);
}

void luminaFetchTriangleHit(
    uint attr, vec2 barycentric,
    out float lightLevel, out vec4 texel
) {
    lightLevel = luminaNonOpaqueAttrs[attr + 1u];
    vec3 w = vec3(1.0 - barycentric.x - barycentric.y, barycentric);
    vec2 uv = vec2(
        dot(w, vec3(luminaNonOpaqueAttrs[attr + 2u], luminaNonOpaqueAttrs[attr + 4u], luminaNonOpaqueAttrs[attr + 6u])),
        dot(w, vec3(luminaNonOpaqueAttrs[attr + 3u], luminaNonOpaqueAttrs[attr + 5u], luminaNonOpaqueAttrs[attr + 7u]))
    );
    texel = textureLod(blockAtlas, uv, 0.0);
}

void luminaFetchTriangleShading(
    uint attr, vec2 barycentric,
    out float lightLevel, out vec4 texel, out vec2 uv,
    out vec3 geometricNormal, out vec3 tangent, out float handedness, out vec3 tint
) {
    lightLevel = luminaNonOpaqueAttrs[attr + 1u];
    vec3 w = vec3(1.0 - barycentric.x - barycentric.y, barycentric);
    uv = vec2(
        dot(w, vec3(luminaNonOpaqueAttrs[attr + 2u], luminaNonOpaqueAttrs[attr + 4u], luminaNonOpaqueAttrs[attr + 6u])),
        dot(w, vec3(luminaNonOpaqueAttrs[attr + 3u], luminaNonOpaqueAttrs[attr + 5u], luminaNonOpaqueAttrs[attr + 7u]))
    );
    texel = textureLod(blockAtlas, uv, 0.0);
    geometricNormal = vec3(
        luminaNonOpaqueAttrs[attr + 8u],
        luminaNonOpaqueAttrs[attr + 9u],
        luminaNonOpaqueAttrs[attr + 10u]
    );
    tangent = vec3(
        luminaNonOpaqueAttrs[attr + 11u],
        luminaNonOpaqueAttrs[attr + 12u],
        luminaNonOpaqueAttrs[attr + 13u]
    );
    handedness = luminaNonOpaqueAttrs[attr + 14u];
    tint = vec3(
        luminaNonOpaqueAttrs[attr + 15u],
        luminaNonOpaqueAttrs[attr + 16u],
        luminaNonOpaqueAttrs[attr + 17u]
    );
}

bool luminaAttrTranslucentLayer(uint attr) {
    return luminaNonOpaqueAttrs[attr] > 0.5;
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
};

struct LuminaDirectedPathResult {
    vec3 emissiveRadiance;
    vec3 escapeThroughput;
    LuminaBounceHit opaqueHit;
    float firstEmissiveDistance;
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
    return hit;
}

LuminaBounceHit luminaMakeBounceHit(
    vec3 worldOrigin,
    vec3 direction,
    float hitT,
    uint attr,
    vec2 barycentric,
    vec3 transmission
) {
    LuminaBounceHit hit = luminaEmptyBounceHit();
    hit.hit = true;
    hit.distance = hitT;
    hit.position = worldOrigin + direction * hitT;
    hit.transmission = transmission;
    luminaFetchTriangleShading(
        attr, barycentric,
        hit.lightLevel, hit.texel, hit.uv,
        hit.geometricNormal, hit.tangent, hit.tangentHandedness, hit.tint
    );
    hit.blasRevision = luminaNonOpaqueAttrs[attr + 18u];
    return hit;
}

uint luminaInstanceOpaqueTriCount(rayQueryEXT query, bool committed) {
    if (committed) {
        return rayQueryGetIntersectionInstanceShaderBindingTableRecordOffsetEXT(query, true) & 0xFFFFFFu;
    }
    return rayQueryGetIntersectionInstanceShaderBindingTableRecordOffsetEXT(query, false) & 0xFFFFFFu;
}

uint luminaTriangleAttrIndex(rayQueryEXT query, bool committed) {
    uint attrBase;
    uint opaqueTris;
    uint geom;
    uint prim;
    if (committed) {
        attrBase = rayQueryGetIntersectionInstanceCustomIndexEXT(query, true) & 0xFFFFFFu;
        opaqueTris = rayQueryGetIntersectionInstanceShaderBindingTableRecordOffsetEXT(query, true) & 0xFFFFFFu;
        geom = rayQueryGetIntersectionGeometryIndexEXT(query, true);
        prim = rayQueryGetIntersectionPrimitiveIndexEXT(query, true);
    } else {
        attrBase = rayQueryGetIntersectionInstanceCustomIndexEXT(query, false) & 0xFFFFFFu;
        opaqueTris = rayQueryGetIntersectionInstanceShaderBindingTableRecordOffsetEXT(query, false) & 0xFFFFFFu;
        geom = rayQueryGetIntersectionGeometryIndexEXT(query, false);
        prim = rayQueryGetIntersectionPrimitiveIndexEXT(query, false);
    }
    uint tri = (geom == 0u) ? prim : (opaqueTris + prim);
    return (attrBase + tri) * 19u;
}

#ifdef LUMINA_BSDF_GLSL
bool luminaPrimarySurfaceFromBlas(
    vec3 surfacePos,
    vec3 geometricNormal,
    out LuminaHitSurface surface
) {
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
        uint attr = luminaTriangleAttrIndex(query, false);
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
    uint attr = luminaTriangleAttrIndex(query, true);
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
    return true;
}
#endif

#define LUMINA_ANY_HIT_VISIBILITY(query, transmission, earlyOut) \
    if (rayQueryGetIntersectionTypeEXT(query, false) == gl_RayQueryCandidateIntersectionTriangleEXT) { \
        uint _attr = luminaTriangleAttrIndex(query, false); \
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

    float eventT[LUMINA_PATH_MAX_EVENTS];
    vec3 eventLi[LUMINA_PATH_MAX_EVENTS];
    vec3 eventTransmit[LUMINA_PATH_MAX_EVENTS];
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

        uint attr = luminaTriangleAttrIndex(query, false);
        vec2 bary = rayQueryGetIntersectionBarycentricsEXT(query, false);
        float lightLevel;
        vec4 texel;
        luminaFetchTriangleHit(attr, bary, lightLevel, texel);
        bool translucentLayer = luminaAttrTranslucentLayer(attr);
        bool bright = luminaHasBrightness(lightLevel);
        bool opaque;
        bool transmits;
        luminaHitOpacity(texel, translucentLayer, opaque, transmits);

        if (!bright && !opaque && !transmits) {
            continue;
        }

        vec3 li = luminaDirectBrightness(texel, lightLevel, blockLightIntensity);
        vec3 transmit = transmits ? luminaTranslucentTransmission(texel) : vec3(1.0);

        if (opaque) {
            rayQueryConfirmIntersectionEXT(query);
            blockerT = hitT;
            result.opaqueHit = luminaMakeBounceHit(worldOrigin, direction, hitT, attr, bary, vec3(1.0));
            int kept = 0;
            for (int i = 0; i < LUMINA_PATH_MAX_EVENTS; ++i) {
                if (i >= eventCount) break;
                if (eventT[i] < blockerT) {
                    eventT[kept] = eventT[i];
                    eventLi[kept] = eventLi[i];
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
                if (hitT < eventT[i]) {
                    slot = i;
                    break;
                }
            }
            for (int i = eventCount; i > slot; --i) {
                eventT[i] = eventT[i - 1];
                eventLi[i] = eventLi[i - 1];
                eventTransmit[i] = eventTransmit[i - 1];
                eventOpaque[i] = eventOpaque[i - 1];
            }
            eventT[slot] = hitT;
            eventLi[slot] = li;
            eventTransmit[slot] = transmit;
            eventOpaque[slot] = opaque;
            eventCount++;
        } else if (hitT < eventT[eventCount - 1]) {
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
                eventOpaque[i] = eventOpaque[i - 1];
            }
            eventT[slot] = hitT;
            eventLi[slot] = li;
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
                    eventLi[kept] = eventLi[i];
                    eventTransmit[kept] = eventTransmit[i];
                    eventOpaque[kept] = eventOpaque[i];
                    kept++;
                }
            }
            eventCount = kept;
            uint attr = luminaTriangleAttrIndex(query, true);
            vec2 bary = rayQueryGetIntersectionBarycentricsEXT(query, true);
            float lightLevel;
            vec4 texel;
            luminaFetchTriangleHit(attr, bary, lightLevel, texel);
            result.opaqueHit = luminaMakeBounceHit(
                worldOrigin, direction, committedT, attr, bary, vec3(1.0)
            );
            if (eventCount < LUMINA_PATH_MAX_EVENTS) {
                eventT[eventCount] = committedT;
                eventLi[eventCount] = luminaDirectBrightness(texel, lightLevel, blockLightIntensity);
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
        if (eventT[i] >= blockerT && !eventOpaque[i]) {
            continue;
        }
        if (dot(eventLi[i], eventLi[i]) > 1.0e-12) {
            result.emissiveRadiance += throughput * eventLi[i];
            result.firstEmissiveDistance = min(result.firstEmissiveDistance, eventT[i]);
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

float luminaRayQueryDirectedPath(
    vec3 worldOrigin,
    vec3 direction,
    float maxDistance,
    float blockLightIntensity,
    out vec3 outRadiance,
    out vec3 outThroughput
) {
    LuminaDirectedPathResult path = luminaRayQueryDirectedPathEx(
        worldOrigin, direction, maxDistance, blockLightIntensity
    );
    outRadiance = path.emissiveRadiance;
    outThroughput = path.escapeThroughput;

    if (dot(outRadiance, outRadiance) <= 1.0e-12 && dot(outThroughput, outThroughput) <= 1.0e-12) {
        return maxDistance + 1.0;
    }
    if (dot(outRadiance, outRadiance) <= 1.0e-12) {
        return maxDistance;
    }
    return path.firstEmissiveDistance;
}

// Ambient directed-path duplicate without emissive accumulation or emissive blocking.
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

        uint attr = luminaTriangleAttrIndex(query, false);
        float lightLevel;
        vec4 texel;
        luminaFetchTriangleHit(
            attr, rayQueryGetIntersectionBarycentricsEXT(query, false), lightLevel, texel
        );
        bool translucentLayer = luminaAttrTranslucentLayer(attr);
        bool opaque;
        bool transmits;
        luminaHitOpacity(texel, translucentLayer, opaque, transmits);

        if (!opaque && !transmits) {
            continue;
        }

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
                if (hitT < eventT[i]) {
                    slot = i;
                    break;
                }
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
                if (hitT < eventT[i]) {
                    slot = i;
                    break;
                }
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
        if (eventT[i] >= blockerT && !eventOpaque[i]) {
            continue;
        }
        if (eventOpaque[i]) {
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
        outThroughput = throughput;
    }
}

float luminaRayQueryAmbient(
    vec3 worldOrigin,
    vec3 direction,
    float maxDistance,
    float blockLightIntensity,
    out vec3 outRadiance
) {
    vec3 unusedThroughput;
    return luminaRayQueryDirectedPath(
        worldOrigin, direction, maxDistance, blockLightIntensity, outRadiance, unusedThroughput
    );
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
        uint attr = luminaTriangleAttrIndex(query, false);
        float t = rayQueryGetIntersectionTEXT(query, false);
        if (t < bestSurfaceT) {
            bestSurfaceT = t;
            blasRevision = luminaNonOpaqueAttrs[attr + 18u];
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
        uint attr = luminaTriangleAttrIndex(query, true);
        if (t < bestSurfaceT) {
            blasRevision = luminaNonOpaqueAttrs[attr + 18u];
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
