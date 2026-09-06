#ifndef LUMINA_TERRAIN_SURFACE_GLSL
#define LUMINA_TERRAIN_SURFACE_GLSL

// EnvBRDF directional specular albedo polynomial approximation (Ray Tracing Gems, Chapter 32 / Karis)
vec3 luminaEnvBRDFApprox(vec3 specularF0, float alpha, float nDotV) {
    nDotV = clamp(abs(nDotV), 0.0, 1.0);
    alpha = clamp(alpha, 0.0, 1.0);
    vec4 X = vec4(1.0, nDotV, nDotV * nDotV, nDotV * nDotV * nDotV);
    vec4 Y = vec4(1.0, alpha, alpha * alpha, alpha * alpha * alpha);

    float m1_x = 0.99044 * X.x - 1.28514 * X.y;
    float m1_y = 1.29678 * X.x - 0.755907 * X.y;
    float biasNum = m1_x * Y.x + m1_y * Y.y;

    float m2_x = 1.0 * X.x + 2.92338 * X.y + 59.4188 * X.w;
    float m2_y = 20.3225 * X.x - 27.0302 * X.y + 222.592 * X.w;
    float m2_w = 121.563 * X.x + 626.13 * X.y + 316.627 * X.w;
    float biasDen = m2_x * Y.x + m2_y * Y.y + m2_w * Y.w;

    float m3_x = 0.0365463 * X.x + 3.32707 * X.y;
    float m3_y = 9.0632 * X.x - 9.04756 * X.y;
    float scaleNum = m3_x * Y.x + m3_y * Y.y;

    float m4_x = 1.0 * X.x + 3.59685 * X.z - 1.36772 * X.w;
    float m4_y = 9.04401 * X.x - 16.3174 * X.z + 9.22949 * X.w;
    float m4_w = 5.56589 * X.x + 19.7886 * X.z - 20.2123 * X.w;
    float scaleDen = m4_x * Y.x + m4_y * Y.y + m4_w * Y.w;

    float bias = biasNum / max(biasDen, 1.0e-7);
    float scale = scaleNum / max(scaleDen, 1.0e-7);
    bias *= clamp(specularF0.g * 50.0, 0.0, 1.0);
    return clamp(specularF0 * max(0.0, scale) + max(0.0, bias), 0.0, 1.0);
}

void luminaWriteTerrainSurface(
    vec4 texel,
    vec4 tint,
    LuminaMaterial material,
    vec3 viewPosition,
    vec2 uv,
    float vanillaEmissionLevel,
    float vanillaSkylightLevel
) {
    vec3 dpdx = dFdx(viewPosition);
    vec3 dpdy = dFdy(viewPosition);
    vec2 duvdx = dFdx(uv);
    vec2 duvdy = dFdy(uv);
    vec3 geometricNormal = normalize(cross(dpdx, dpdy));
    vec3 V = normalize(-viewPosition);
    if (dot(geometricNormal, V) < 0.0) {
        geometricNormal = -geometricNormal;
    }
    float determinant = duvdx.x * duvdy.y - duvdx.y * duvdy.x;
    float orientation = determinant < 0.0 ? -1.0 : 1.0;
    vec3 tangentRaw = dpdx * duvdy.y - dpdy * duvdx.y;
    vec3 bitangentRaw = -dpdx * duvdy.x + dpdy * duvdx.x;
    vec3 tangent = tangentRaw * inversesqrt(max(dot(tangentRaw, tangentRaw), 1.0e-30)) * orientation;
    vec3 bitangent = -bitangentRaw * inversesqrt(max(dot(bitangentRaw, bitangentRaw), 1.0e-30)) * orientation;
    // Flat canonical normal (0, 0, 1) produces geometricNormal exactly.
    vec3 normal = normalize(
        tangent * material.tangentNormal.x
            + bitangent * material.tangentNormal.y
            + geometricNormal * material.tangentNormal.z
    );
    // ponytail: no POM yet; back-facing mapped normals use the visible geometry instead.
    if (dot(normal, geometricNormal) <= 0.0 || dot(normal, V) <= 0.0) {
        normal = geometricNormal;
    }
    float nDotV = max(dot(normal, V), 0.0);
    vec3 baseColor = luminaSrgbToLinear((texel * tint).rgb);
    float emissionStrength = material.emissionMapped ? material.emissionStrength : vanillaEmissionLevel;
    // Keep the raster depth at FP32 precision so later foreground draws can invalidate this surface.
    luminaPosition = vec4(viewPosition, gl_FragCoord.z);
    luminaPrimaryMaterial = vec4(baseColor, material.diffuseWeight);
    luminaGeometricNormal = vec4(geometricNormal, clamp(vanillaSkylightLevel, 0.0, 15.0));
#ifdef LUMINA_TRANSLUCENT_LAYER
    // Glass guide contract: delta reflection/refraction along geometric normal.
    float nDotVGeom = clamp(abs(dot(geometricNormal, V)), 0.0, 1.0);
    float eta = 1.0 / max(material.ior, 1.0e-4);
    float sinT2 = eta * eta * max(1.0 - nDotVGeom * nDotVGeom, 0.0);
    float r = 1.0;
    if (sinT2 < 1.0) {
        float cosT = sqrt(max(1.0 - sinT2, 0.0));
        float rs = (nDotVGeom - material.ior * cosT) / max(nDotVGeom + material.ior * cosT, 1.0e-8);
        float rp = (cosT - material.ior * nDotVGeom) / max(cosT + material.ior * nDotVGeom, 1.0e-8);
        r = clamp(0.5 * (rs * rs + rp * rp), 0.0, 1.0);
    }
#ifdef LUMINA_HOLLOW_GLASS
    // Thin-wall parallel interface summation for hollow glass: 2R / (1 + R)
    float specReflectance = (2.0 * r) / max(1.0 + r, 1.0e-4);
#else
    // Exact dielectric Fresnel reflection weight for solid glass
    float specReflectance = r;
#endif
    luminaDiffuseAlbedo = vec4(0.0, 0.0, 0.0, 1.0);
    luminaSpecularAlbedo = vec4(vec3(specReflectance), emissionStrength);
    // x marks dielectric behavior (1.0); y/z carry transmission/IOR; w preserves raster alpha.
    luminaPrimaryOptical = vec4(
        1.0, material.transmissionWeight, material.ior, clamp(texel.a * tint.a, 0.0, 1.0)
    );
    // Normal guide for glass is unbumped geometricNormal with roughness 0.0 (delta).
    luminaNormal = vec4(geometricNormal, 0.0);
#else
    // Mirror predicate matching bsdf.glsl exactly using local BT.709 luminance
    float diffuseLuminance = dot(baseColor, vec3(0.2126, 0.7152, 0.0722));
    bool isMirror = material.linearRoughness <= (1.0 / 255.0) &&
        (diffuseLuminance * material.diffuseWeight <= 1.0e-8);
    float transportAlpha = isMirror ? 0.0 : clamp(material.linearRoughness, 0.045, 1.0);
    vec3 specAlbedo;
    if (isMirror) {
        float m = clamp(1.0 - nDotV, 0.0, 1.0);
        float m5 = m * m * m * m * m;
        specAlbedo = material.specularF0 + (vec3(1.0) - material.specularF0) * m5;
    } else {
        specAlbedo = luminaEnvBRDFApprox(material.specularF0, transportAlpha, nDotV);
    }
    luminaDiffuseAlbedo = vec4(baseColor * material.diffuseWeight, 1.0);
    // Specular alpha carries primary emission strength for takers.
    luminaSpecularAlbedo = vec4(specAlbedo, emissionStrength);
    // x = 0.0 marks opaque; yzw carries true specularF0 for takers to avoid double-Fresnel.
    luminaPrimaryOptical = vec4(0.0, material.specularF0);
    // Guide linear roughness is sqrt(transportAlpha) for DLSS RR packed normal-roughness.
    luminaNormal = vec4(normal, isMirror ? 0.0 : sqrt(transportAlpha));
#endif
}

void luminaWriteTerrainSurface(
    vec4 texel,
    vec4 tint,
    LuminaMaterial material,
    vec3 viewPosition,
    vec2 uv,
    float vanillaEmissionLevel
) {
    luminaWriteTerrainSurface(texel, tint, material, viewPosition, uv, vanillaEmissionLevel, 0.0);
}

#endif
