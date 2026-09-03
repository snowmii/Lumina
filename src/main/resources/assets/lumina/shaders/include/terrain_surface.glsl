#ifndef LUMINA_TERRAIN_SURFACE_GLSL
#define LUMINA_TERRAIN_SURFACE_GLSL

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
    geometricNormal = gl_FrontFacing ? geometricNormal : -geometricNormal;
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
    vec3 baseColor = luminaSrgbToLinear((texel * tint).rgb);
    float emissionStrength = material.emissionMapped ? material.emissionStrength : vanillaEmissionLevel;
    luminaNormal = vec4(normal, material.linearRoughness);
    luminaPosition = vec4(viewPosition, 1.0 + clamp(vanillaSkylightLevel, 0.0, 15.0));
    luminaPrimaryMaterial = vec4(baseColor, material.diffuseWeight);
#ifdef LUMINA_TRANSLUCENT_LAYER
    float dielectricF0 = (material.ior - 1.0) / (material.ior + 1.0);
    dielectricF0 *= dielectricF0;
    luminaDiffuseAlbedo = vec4(0.0, 0.0, 0.0, 1.0);
    luminaSpecularAlbedo = vec4(vec3(dielectricF0), emissionStrength);
    // x marks dielectric behavior; y/z carry transmission/IOR; w preserves raster alpha.
    luminaPrimaryOptical = vec4(
        1.0, material.transmissionWeight, material.ior, clamp(texel.a * tint.a, 0.0, 1.0)
    );
#else
    luminaDiffuseAlbedo = vec4(baseColor * material.diffuseWeight, 1.0);
    // Specular alpha is unused by RR and carries primary emission strength for takers.
    luminaSpecularAlbedo = vec4(material.specularF0, emissionStrength);
    luminaPrimaryOptical = vec4(0.0, 0.0, 1.0, emissionStrength);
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
