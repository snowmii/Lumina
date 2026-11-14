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
bool reconstructPrimarySurface(ivec2 pixel, out PrimarySurface surface) {
    vec4 rasterPosition = texelFetch(positionTex, pixel, 0);
    vec4 primaryOpticalTexel = texelFetch(primaryOpticalTex, pixel, 0);
    bool isDielectric = primaryOpticalTexel.x > 0.5;

    if (!luminaPrimaryDepthMatches(rasterPosition.w, texelFetch(sceneDepthTex, pixel, 0).r, isDielectric)
        || !luminaFinite(rasterPosition.xyz)) {
        return false;
    }

    float primaryEmission = texelFetch(specularTex, pixel, 0).r;
    vec4 primaryMaterialTexel = texelFetch(primaryMaterialTex, pixel, 0);
    vec4 normalRoughness = texelFetch(normalTex, pixel, 0);

    vec3 shadingNormal = normalize(normalRoughness.xyz);

    vec4 geoTexel = texelFetch(geometricNormalTex, pixel, 0);
    vec3 geometricNormal = normalize(geoTexel.xyz);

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
    if (!isDielectric && geoTexel.w >= 3.0) {
        surface.geometricNormal = vec3(0.0, 1.0, 0.0);
        surface.shadingNormal = vec3(0.0, 1.0, 0.0);
        surface.outgoingDirection.y = abs(surface.outgoingDirection.y);
        surface.frontFace = true;
    }

    if (isDielectric && primaryOpticalTexel.x > 1.5) {
        surface.frontFace = (samplingInfo.z & 16) == 0;
    }

    surface.albedo = primaryMaterialTexel.rgb;
    surface.isDielectric = isDielectric;
    float diffuseWeight = primaryMaterialTexel.a;
    if (surface.isDielectric && primaryOpticalTexel.x > 1.5) {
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
        if (primaryOpticalTexel.x >= -1.0) {
            thinSheetSss = clamp(-primaryOpticalTexel.x, 0.0, 1.0);
        } else {
            thinSheetSss = (primaryEmission > 0.001) ? 0.0 : 1.0;
        }
    }
    surface.material.transmissionWeight = surface.isDielectric ? primaryOpticalTexel.y : thinSheetSss;
    surface.material.ior = surface.isDielectric
        ? (primaryOpticalTexel.x > 1.5 ? LUMINA_WATER_IOR : primaryOpticalTexel.z) : 1.5;

    surface.primaryEmission = primaryEmission;
    surface.opticalTexel = primaryOpticalTexel;

    return true;
}
