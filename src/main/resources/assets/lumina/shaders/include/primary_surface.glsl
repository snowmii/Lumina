struct PrimarySurface {
    vec3 surfacePos;
    vec3 shadingNormal;
    vec3 geometricNormal;
    vec3 outgoingDirection;
    vec3 albedo;
    LuminaSurface material;
    bool isDielectric;
    bool frontFace;
    float primaryEmission;
    vec4 opticalTexel;
};

vec3 directionalSpecularGuide(LuminaSurface material, vec3 normal, vec3 outgoing) {
    float nDotV = clamp(abs(dot(normal, outgoing)), 0.0, 1.0);
    return luminaExactDelta(material) ? luminaSchlickFresnel(material.specularF0, nDotV)
        : luminaEnvBRDFApprox(material.specularF0, luminaClampRoughness(material.linearRoughness), nDotV);
}
bool reconstructPrimarySurface(ivec2 pixel, vec2 uv, out PrimarySurface surface) {
    vec4 rasterPosition = texelFetch(positionTex, pixel, 0);
    vec4 primaryOpticalTexel = texelFetch(primaryOpticalTex, pixel, 0);
    bool isDielectric = primaryOpticalTexel.x > 0.5;

    if (!luminaPrimaryDepthMatches(rasterPosition.w, texelFetch(sceneDepthTex, pixel, 0).r, isDielectric)
        || !luminaFinite(rasterPosition.xyz)) {
        return false;
    }

    vec4 specularTexel = texelFetch(specularTex, pixel, 0);
    vec4 primaryMaterialTexel = texelFetch(primaryMaterialTex, pixel, 0);
    vec4 normalRoughness = texelFetch(normalTex, pixel, 0);

    vec3 shadingNormal = normalRoughness.xyz;
    if (dot(shadingNormal, shadingNormal) < 0.01) {
        shadingNormal = reconstructViewNormalFromNeighborPositions(positionTex, uv, rasterPosition.xyz);
    }
    shadingNormal = normalize(shadingNormal);

    vec4 geoTexel = texelFetch(geometricNormalTex, pixel, 0);
    vec3 geometricNormal = geoTexel.xyz;
    if (dot(geometricNormal, geometricNormal) < 0.01) {
        geometricNormal = shadingNormal;
    }
    geometricNormal = normalize(geometricNormal);

    surface.shadingNormal = normalize(mat3(viewToWorld) * shadingNormal);
    surface.geometricNormal = normalize(mat3(viewToWorld) * geometricNormal);
    surface.surfacePos = cameraOffset.xyz + mat3(viewToWorld) * rasterPosition.xyz;

    vec3 eyePos = cameraOffset.xyz + mat3(viewToWorld) * viewEyeOffset.xyz;
    surface.outgoingDirection = normalize(eyePos - surface.surfacePos);

    surface.frontFace = dot(surface.geometricNormal, surface.outgoingDirection) >= 0.0;
    if (!surface.frontFace) {
        surface.geometricNormal = -surface.geometricNormal;
        surface.shadingNormal = -surface.shadingNormal;
        shadingNormal = -shadingNormal;
    }
    // Particles keep world up: their billboards turn with the camera, and an eye-facing flip
    // split each one at eye height into sky- and ground-lit halves. Their two-sided diffuse is
    // symmetric in the eye's side, so mirror the eye into the up hemisphere for the front-only
    // BSDF sampler. The camera ray itself is taken from the eye, not this direction.
    if (!isDielectric && geoTexel.w >= 3.0) {
        surface.geometricNormal = vec3(0.0, 1.0, 0.0);
        surface.shadingNormal = vec3(0.0, 1.0, 0.0);
        surface.outgoingDirection.y = abs(surface.outgoingDirection.y);
        surface.frontFace = true;
    }

    // Raster normals face the eye, and fluid meshes include reverse-wound faces.
    // Neither normal sign nor gl_FrontFacing identifies a submerged camera's exit.
    if (isDielectric && primaryOpticalTexel.x > 1.5) {
        surface.frontFace = (samplingInfo.z & 16) == 0;
    }

    surface.albedo = primaryMaterialTexel.rgb;
    surface.isDielectric = isDielectric;
    float diffuseWeight = primaryMaterialTexel.a;
    if (surface.isDielectric && primaryOpticalTexel.x > 1.5) {
        // Water has neutral base color and zero diffuse albedo
        surface.albedo = vec3(1.0);
        diffuseWeight = 0.0;
    }

    vec3 rawF0 = surface.isDielectric
        ? vec3(pow((primaryOpticalTexel.z - 1.0) / max(primaryOpticalTexel.z + 1.0, 1.0e-4), 2.0))
        : primaryOpticalTexel.yzw;

    float primaryAlpha = normalRoughness.a;
    surface.material = luminaSurfaceFromPrimary(
        surface.albedo, rawF0, primaryAlpha, diffuseWeight
    );
    float thinSheetSss = 0.0;
    if (!surface.isDielectric) {
        bool isCutout = (geoTexel.w >= 2.0);
        if (isCutout) {
            if (primaryOpticalTexel.x >= -1.0) {
                thinSheetSss = clamp(-primaryOpticalTexel.x, 0.0, 1.0);
            } else {
                // Only partial-coverage particles encode x < -1; they are two-sided.
                thinSheetSss = (specularTexel.a > 0.001) ? 0.0 : 1.0;
            }
        }
    }
    surface.material.transmissionWeight = surface.isDielectric ? primaryOpticalTexel.y : thinSheetSss;
    // PrimaryOptical is RGBA16F; restore water's exact atlas IOR for boundary matching.
    surface.material.ior = surface.isDielectric
        ? (primaryOpticalTexel.x > 1.5 ? LUMINA_WATER_IOR : primaryOpticalTexel.z) : 1.5;

    // Keep Lumina-only emission out of RR guide alpha; specularTexel.a carries emission for both.
    surface.primaryEmission = specularTexel.a;
    surface.opticalTexel = primaryOpticalTexel;

    return true;
}

bool reconstructPrimarySurface(vec2 uv, out PrimarySurface surface) {
    return reconstructPrimarySurface(ivec2(uv * vec2(textureSize(sceneDepthTex, 0))), uv, surface);
}
