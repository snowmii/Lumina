#ifndef LUMINA_RT_QUERY_GLSL
#define LUMINA_RT_QUERY_GLSL

#extension GL_EXT_ray_query : require

// Camera-block-relative TLAS (instance transform -cameraBlock). Origins match software DDA.
layout(set = 0, binding = 5) uniform accelerationStructureEXT sceneTlas;
layout(std430, set = 0, binding = LUMINA_NON_OPAQUE_ATTR_BINDING) readonly buffer LuminaNonOpaqueAttrs {
    float luminaNonOpaqueAttrs[];
};

vec4 luminaUnpackAttrRgba(float packed, float alpha) {
    uint bits = uint(packed);
    return vec4(float(bits & 255u), float((bits >> 8) & 255u),
                float((bits >> 16) & 255u), alpha * 255.0) / 255.0;
}

vec3 luminaTranslucentTransmission(vec4 surface) {
    float opticalDepth = clamp(surface.a, 0.0, 1.0);
    return exp(log(clamp(surface.rgb, vec3(1.0 / 255.0), vec3(1.0))) * opticalDepth) * 0.96;
}

vec3 luminaRayQueryVisibility(vec3 worldOrigin, vec3 direction, float maxDistance) {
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
        if (rayQueryGetIntersectionTypeEXT(query, false) != gl_RayQueryCandidateIntersectionTriangleEXT) continue;
        uint attr = (rayQueryGetIntersectionInstanceCustomIndexEXT(query, false)
            + rayQueryGetIntersectionPrimitiveIndexEXT(query, false)) * 16u;
        vec2 barycentric = rayQueryGetIntersectionBarycentricsEXT(query, false);
        vec3 weights = vec3(1.0 - barycentric.x - barycentric.y, barycentric);
        vec2 uv = vec2(
            dot(weights, vec3(luminaNonOpaqueAttrs[attr + 2u], luminaNonOpaqueAttrs[attr + 4u], luminaNonOpaqueAttrs[attr + 6u])),
            dot(weights, vec3(luminaNonOpaqueAttrs[attr + 3u], luminaNonOpaqueAttrs[attr + 5u], luminaNonOpaqueAttrs[attr + 7u]))
        );
        vec4 tint = luminaUnpackAttrRgba(luminaNonOpaqueAttrs[attr + 8u], luminaNonOpaqueAttrs[attr + 11u]) * weights.x
            + luminaUnpackAttrRgba(luminaNonOpaqueAttrs[attr + 9u], luminaNonOpaqueAttrs[attr + 12u]) * weights.y
            + luminaUnpackAttrRgba(luminaNonOpaqueAttrs[attr + 10u], luminaNonOpaqueAttrs[attr + 13u]) * weights.z;
        vec4 surface = textureLod(blockAtlas, uv, 0.0) * tint;
        if (luminaNonOpaqueAttrs[attr] < 1.5) {
            if (surface.a >= 0.5) rayQueryConfirmIntersectionEXT(query);
        } else if (surface.a >= 0.1) {
            transmission *= luminaTranslucentTransmission(surface);
            if (dot(transmission, transmission) <= 0.000001) return vec3(0.0);
        }
    }
    if (rayQueryGetIntersectionTypeEXT(query, true) != gl_RayQueryCommittedIntersectionNoneEXT) {
        return vec3(0.0);
    }
    return transmission;
}

vec3 luminaRayQuerySun(vec3 worldOrigin, vec3 sunDirection) {
    return luminaRayQueryVisibility(worldOrigin, sunDirection, LUMINA_SUN_MAX_DISTANCE);
}

vec3 luminaRayQueryToLight(vec3 worldOrigin, vec3 direction, float maxDistance) {
    return luminaRayQueryVisibility(worldOrigin, direction, max(maxDistance - 0.002, 0.001));
}

#endif
