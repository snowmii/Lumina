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

vec3 luminaTranslucentTransmission(vec4 surface) {
    float weight = clamp(surface.a, 0.0, 1.0) * 0.5;
    return mix(vec3(1.0), clamp(surface.rgb, vec3(1.0 / 255.0), vec3(1.0)), weight) * 0.98;
}

void luminaFetchNonOpaque(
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

#define LUMINA_ANY_HIT_VISIBILITY(query, transmission, blockEmissive, earlyOut) \
    if (rayQueryGetIntersectionTypeEXT(query, false) == gl_RayQueryCandidateIntersectionTriangleEXT) { \
        uint _attr = (rayQueryGetIntersectionInstanceCustomIndexEXT(query, false) \
            + rayQueryGetIntersectionPrimitiveIndexEXT(query, false)) * 16u; \
        float _level; vec4 _texel; \
        luminaFetchNonOpaque(_attr, rayQueryGetIntersectionBarycentricsEXT(query, false), _level, _texel); \
        if (luminaHitEmissive(_texel, _level)) { \
            if (blockEmissive) rayQueryConfirmIntersectionEXT(query); \
        } else if (luminaHitBlocks(_texel, _level)) { \
            rayQueryConfirmIntersectionEXT(query); \
        } else if (luminaHitTransmits(_texel, _level)) { \
            float _hitT = rayQueryGetIntersectionTEXT(query, false); \
            if (_hitT > 0.02) { \
                transmission *= luminaTranslucentTransmission(_texel); \
                if (dot(transmission, transmission) <= 0.000001) { earlyOut } \
            } \
        } \
    }

vec3 luminaRayQueryVisibility(
    vec3 worldOrigin, vec3 direction, float maxDistance, bool blockEmissive
) {
    rayQueryEXT query;
    rayQueryInitializeEXT(
        query,
        sceneTlas,
        gl_RayFlagsTerminateOnFirstHitEXT | gl_RayFlagsSkipClosestHitShaderEXT,
        0xFFu,
        worldOrigin,
        0.001,
        direction,
        maxDistance
    );
    vec3 transmission = vec3(1.0);
    while (rayQueryProceedEXT(query)) {
        LUMINA_ANY_HIT_VISIBILITY(query, transmission, blockEmissive, return vec3(0.0);)
    }
    if (rayQueryGetIntersectionTypeEXT(query, true) != gl_RayQueryCommittedIntersectionNoneEXT) {
        return vec3(0.0);
    }
    return transmission;
}

vec3 luminaRayQuerySun(vec3 worldOrigin, vec3 sunDirection) {
    float coveredDistance = min(LUMINA_SUN_MAX_DISTANCE, float(cameraBlockPosition.w));
    return luminaRayQueryVisibility(worldOrigin, sunDirection, coveredDistance, true);
}

vec3 luminaRayQueryToLight(vec3 worldOrigin, vec3 direction, float maxDistance) {
    return luminaRayQueryVisibility(
        worldOrigin, direction, max(maxDistance - 0.002, 0.001), false
    );
}

float luminaRayQueryAmbient(
    vec3 worldOrigin,
    vec3 direction,
    float maxDistance,
    float blockLightIntensity,
    out vec3 outRadiance
) {
    outRadiance = vec3(0.0);
    rayQueryEXT query;
    rayQueryInitializeEXT(
        query,
        sceneTlas,
        gl_RayFlagsSkipClosestHitShaderEXT,
        0xFFu,
        worldOrigin,
        0.001,
        direction,
        maxDistance
    );
    float firstLightT = maxDistance + 1.0;
    vec3 lightRadiance = vec3(0.0);
    while (rayQueryProceedEXT(query)) {
        if (rayQueryGetIntersectionTypeEXT(query, false) != gl_RayQueryCandidateIntersectionTriangleEXT) {
            continue;
        }
        float hitT = rayQueryGetIntersectionTEXT(query, false);
        if (hitT <= 0.001) {
            continue;
        }
        uint attr = (rayQueryGetIntersectionInstanceCustomIndexEXT(query, false)
            + rayQueryGetIntersectionPrimitiveIndexEXT(query, false)) * 16u;
        float lightLevel;
        vec4 texel;
        luminaFetchNonOpaque(
            attr, rayQueryGetIntersectionBarycentricsEXT(query, false), lightLevel, texel
        );

        if (luminaHitEmissive(texel, lightLevel) && hitT < firstLightT) {
            lightRadiance = texel.rgb * texel.a
                * (lightLevel / 15.0) * LUMINA_EMISSIVE_RADIANCE * blockLightIntensity;
            firstLightT = hitT;
        }

        if (luminaHitBlocks(texel, lightLevel)) {
            rayQueryConfirmIntersectionEXT(query);
        }
    }

    float blockerT = rayQueryGetIntersectionTypeEXT(query, true)
        == gl_RayQueryCommittedIntersectionNoneEXT
        ? maxDistance + 1.0
        : rayQueryGetIntersectionTEXT(query, true);
    if (firstLightT > blockerT + 0.0001 || dot(lightRadiance, lightRadiance) <= 1.0e-8) {
        return maxDistance + 1.0;
    }

    vec3 visibility = luminaRayQueryToLight(worldOrigin, direction, firstLightT);
    outRadiance = visibility * lightRadiance;
    if (dot(outRadiance, outRadiance) <= 1.0e-8) {
        return maxDistance + 1.0;
    }
    return firstLightT;
}

bool luminaSurfaceEmissiveRadiance(
    vec3 surfacePos, vec3 worldNormal, float blockLightIntensity, out vec3 radiance
) {
    radiance = vec3(0.0);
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
    while (rayQueryProceedEXT(query)) {
        if (rayQueryGetIntersectionTypeEXT(query, false) != gl_RayQueryCandidateIntersectionTriangleEXT) {
            continue;
        }
        uint attr = (rayQueryGetIntersectionInstanceCustomIndexEXT(query, false)
            + rayQueryGetIntersectionPrimitiveIndexEXT(query, false)) * 16u;
        float lightLevel;
        vec4 texel;
        luminaFetchNonOpaque(
            attr, rayQueryGetIntersectionBarycentricsEXT(query, false), lightLevel, texel
        );
        if (luminaHitEmissive(texel, lightLevel)) {
            float t = rayQueryGetIntersectionTEXT(query, false);
            if (t < bestT) {
                bestT = t;
                radiance = texel.rgb * texel.a
                    * (lightLevel / 15.0) * LUMINA_EMISSIVE_RADIANCE * blockLightIntensity;
            }
        }
    }
    return dot(radiance, radiance) > 1.0e-8;
}

// Classify nearest TLAS material at reconstructed screen depth. Camera-ray ordering avoids
// neighboring/coplanar non-opaque faces stealing classification from visible surface.
int luminaProbeScreenMaterial(
    vec3 surfacePos, vec3 cameraPos, bool debugMaterial,
    out float emissiveLevel, out vec3 hitColor
) {
    emissiveLevel = 0.0;
    hitColor = vec3(0.0);
    vec3 direction = normalize(surfacePos - cameraPos);
    vec3 origin = surfacePos - direction * 0.05;
    rayQueryEXT query;
    rayQueryInitializeEXT(
        query,
        sceneTlas,
        gl_RayFlagsSkipClosestHitShaderEXT,
        0xFFu,
        origin,
        0.001,
        direction,
        0.10
    );
    float bestT = 1.0;
    int material = 0;
    while (rayQueryProceedEXT(query)) {
        if (rayQueryGetIntersectionTypeEXT(query, false) != gl_RayQueryCandidateIntersectionTriangleEXT) {
            continue;
        }
        float t = rayQueryGetIntersectionTEXT(query, false);
        // Probe starts 0.05 before reconstructed depth. Ignore geometry behind visible texel;
        // triangle-edge misses must not promote a deeper emissive into a bright seam.
        if (abs(t - 0.05) > 0.01 || t >= bestT) continue;
        uint attr = (rayQueryGetIntersectionInstanceCustomIndexEXT(query, false)
            + rayQueryGetIntersectionPrimitiveIndexEXT(query, false)) * 16u;
        float level;
        vec4 texel;
        luminaFetchNonOpaque(
            attr, rayQueryGetIntersectionBarycentricsEXT(query, false), level, texel
        );
        if (luminaHitEmissive(texel, level)) {
            bestT = t;
            material = 2;
            emissiveLevel = level;
            hitColor = texel.rgb;
        } else if (luminaHitTransmits(texel, level)) {
            bestT = t;
            material = 1;
            emissiveLevel = 0.0;
            hitColor = texel.rgb;
        } else if (luminaHitBlocks(texel, level)) {
            bestT = t;
            material = debugMaterial ? 5 : 0;
            emissiveLevel = 0.0;
            hitColor = texel.rgb;
        }
        // Alpha-rejected texels do not own screen pixel; continue to backing geometry.
    }
    if (rayQueryGetIntersectionTypeEXT(query, true) != gl_RayQueryCommittedIntersectionNoneEXT
        && rayQueryGetIntersectionTEXT(query, true) < bestT) {
        emissiveLevel = 0.0;
        return debugMaterial && material == 2 ? 4 : (debugMaterial ? material : 0);
    }
    return material;
}

bool luminaProbeSurfaceTranslucent(vec3 surfacePos, vec3 worldNormal) {
    vec3 n = normalize(worldNormal);
    rayQueryEXT query;
    rayQueryInitializeEXT(
        query,
        sceneTlas,
        gl_RayFlagsTerminateOnFirstHitEXT | gl_RayFlagsSkipClosestHitShaderEXT,
        0xFFu,
        surfacePos - n * 0.002,
        0.001,
        n,
        0.05
    );
    while (rayQueryProceedEXT(query)) {
        if (rayQueryGetIntersectionTypeEXT(query, false) != gl_RayQueryCandidateIntersectionTriangleEXT) {
            continue;
        }
        uint attr = (rayQueryGetIntersectionInstanceCustomIndexEXT(query, false)
            + rayQueryGetIntersectionPrimitiveIndexEXT(query, false)) * 16u;
        float level;
        vec4 texel;
        luminaFetchNonOpaque(
            attr, rayQueryGetIntersectionBarycentricsEXT(query, false), level, texel
        );
        if (luminaHitTransmits(texel, level)) {
            return true;
        }
        if (luminaHitBlocks(texel, level) || luminaHitEmissive(texel, level)) {
            rayQueryConfirmIntersectionEXT(query);
        }
    }
    return false;
}

bool luminaThroughTranslucent(
    vec3 surfacePos,
    vec3 intoScene,
    float maxDistance,
    out vec3 behindPos,
    out vec3 transmission,
    out bool behindIsEmissive,
    out vec3 emissiveRadiance,
    float blockLightIntensity
) {
    behindPos = surfacePos;
    transmission = vec3(1.0);
    behindIsEmissive = false;
    emissiveRadiance = vec3(0.0);
    vec3 origin = surfacePos + intoScene * 0.002;
    rayQueryEXT query;
    rayQueryInitializeEXT(
        query,
        sceneTlas,
        gl_RayFlagsSkipClosestHitShaderEXT,
        0xFFu,
        origin,
        0.001,
        intoScene,
        maxDistance
    );
    while (rayQueryProceedEXT(query)) {
        if (rayQueryGetIntersectionTypeEXT(query, false) != gl_RayQueryCandidateIntersectionTriangleEXT) {
            continue;
        }
        float hitT = rayQueryGetIntersectionTEXT(query, false);
        if (hitT <= 0.02) {
            continue;
        }
        uint attr = (rayQueryGetIntersectionInstanceCustomIndexEXT(query, false)
            + rayQueryGetIntersectionPrimitiveIndexEXT(query, false)) * 16u;
        float level;
        vec4 texel;
        luminaFetchNonOpaque(
            attr, rayQueryGetIntersectionBarycentricsEXT(query, false), level, texel
        );
        if (luminaHitBlocks(texel, level) || luminaHitEmissive(texel, level)) {
            rayQueryConfirmIntersectionEXT(query);
        } else if (luminaHitTransmits(texel, level)) {
            transmission *= luminaTranslucentTransmission(texel);
            if (dot(transmission, transmission) <= 0.000001) {
                transmission = vec3(1.0);
                return false;
            }
        }
    }
    if (rayQueryGetIntersectionTypeEXT(query, true) == gl_RayQueryCommittedIntersectionNoneEXT) {
        transmission = vec3(1.0);
        return false;
    }
    float t = rayQueryGetIntersectionTEXT(query, true);
    behindPos = origin + intoScene * t - intoScene * 0.002;

    uint sbt = rayQueryGetIntersectionInstanceShaderBindingTableRecordOffsetEXT(query, true);
    uint geom = rayQueryGetIntersectionGeometryIndexEXT(query, true);
    if (sbt != 0u && geom == 0u) {
        return true;
    }

    uint attr = (rayQueryGetIntersectionInstanceCustomIndexEXT(query, true)
        + rayQueryGetIntersectionPrimitiveIndexEXT(query, true)) * 16u;
    float level;
    vec4 texel;
    luminaFetchNonOpaque(
        attr, rayQueryGetIntersectionBarycentricsEXT(query, true), level, texel
    );
    if (luminaHitEmissive(texel, level)) {
        behindIsEmissive = true;
        emissiveRadiance = transmission * texel.rgb * texel.a
            * (level / 15.0) * LUMINA_EMISSIVE_RADIANCE * blockLightIntensity;
    }
    return true;
}

#endif
