#ifndef LUMINA_TERRAIN_SURFACE_GLSL
#define LUMINA_TERRAIN_SURFACE_GLSL

#include <lumina:surface_guides.glsl>
#include <lumina:shading_normal.glsl>

void luminaClearTerrainSurface() {
    luminaNormal = vec4(0.0);
    luminaPosition = vec4(0.0);
    luminaSpecularAlbedo = vec4(0.0);
    luminaPrimaryMaterial = vec4(0.0);
    luminaPrimaryOptical = vec4(0.0);
    luminaGeometricNormal = vec4(0.0);
}

void luminaWriteTerrainSurface(
    vec4 texel,
    vec4 tint,
    LuminaMaterial material,
    vec3 viewPosition,
    vec3 viewNormal,
    vec2 uv,
    float vanillaEmissionLevel,
    float skyExposure
) {
    vec3 dpdx = vec3(0.0);
    vec3 dpdy = vec3(0.0);
    bool hasDp = false;

    vec3 geometricNormal;
    if (dot(viewNormal, viewNormal) > 0.5) {
        geometricNormal = normalize(viewNormal);
    } else {
        dpdx = dFdx(viewPosition);
        dpdy = dFdy(viewPosition);
        hasDp = true;
        geometricNormal = normalize(cross(dpdx, dpdy));
    }
    vec3 V = normalize(-viewPosition);
    if (dot(geometricNormal, V) < 0.0) {
        geometricNormal = -geometricNormal;
    }

    vec3 normal = geometricNormal;
    if (dot(material.tangentNormal.xy, material.tangentNormal.xy) > 1.0e-6) {
        if (!hasDp) {
            dpdx = dFdx(viewPosition);
            dpdy = dFdy(viewPosition);
        }
        vec2 duvdx = dFdx(uv);
        vec2 duvdy = dFdy(uv);
        float determinant = duvdx.x * duvdy.y - duvdx.y * duvdy.x;
        float orientation = determinant < 0.0 ? -1.0 : 1.0;
        vec3 tangentRaw = dpdx * duvdy.y - dpdy * duvdx.y;
        vec3 bitangentRaw = -dpdx * duvdy.x + dpdy * duvdx.x;
        vec3 tangent = tangentRaw * inversesqrt(max(dot(tangentRaw, tangentRaw), 1.0e-30)) * orientation;
        vec3 bitangent = -bitangentRaw * inversesqrt(max(dot(bitangentRaw, bitangentRaw), 1.0e-30)) * orientation;
        vec3 projTangent = tangent - dot(tangent, geometricNormal) * geometricNormal;
        if (dot(projTangent, projTangent) > 1.0e-6) {
            tangent = normalize(projTangent);
            bitangent = cross(geometricNormal, tangent) * (dot(cross(geometricNormal, tangent), bitangent) < 0.0 ? -1.0 : 1.0);
        }
        normal = normalize(
            tangent * material.tangentNormal.x
                + bitangent * material.tangentNormal.y
                + geometricNormal * material.tangentNormal.z
        );
        normal = luminaAdaptShadingNormal(normal, geometricNormal, V);
    }
    float nDotV = max(dot(normal, V), 0.0);
    vec3 baseColor = luminaSrgbToLinear((texel * tint).rgb);
    if (material.ambientOcclusion < 0.999) {
        baseColor *= clamp(material.ambientOcclusion, 0.15, 1.0);
    }
    // Per-texel weight: LabPBR emission as is, or the vanilla bright-texel rule scaled by the block light level.
    float emissionStrength = material.emissionMapped ? material.emissionStrength
        : material.emissionStrength * vanillaEmissionLevel;
    // Keep the raster depth at FP32 precision so later foreground draws can invalidate this surface.
    luminaPosition = vec4(viewPosition, gl_FragCoord.z);
    luminaPrimaryMaterial = vec4(baseColor, material.diffuseWeight);
    float layerMarker = 1.0;
#ifdef ALPHA_CUTOUT
    layerMarker = 2.0;
#endif
    luminaGeometricNormal = vec4(geometricNormal, layerMarker + 0.25 * clamp(skyExposure, 0.0, 1.0));
#ifdef LUMINA_TRANSLUCENT_LAYER
    // Glass stays flat; water uses its animated material normal for transport and guides.
    bool isWater = material.ior < 1.38;
    float surfaceIor = isWater ? material.ior : (LuminaRelief.y > 0.0 ? LuminaRelief.y : material.ior);
    if (isWater) {
        // Water has neutral transmission and zero diffuse albedo (pure physical dielectric)
        baseColor = vec3(1.0);
        luminaPrimaryMaterial = vec4(vec3(1.0), 0.0);
    }
    vec3 interfaceNormal = isWater ? normal : geometricNormal;
    float nDotVGeom = clamp(abs(dot(interfaceNormal, V)), 0.0, 1.0);
    float specReflectance = luminaDielectricFresnel(nDotVGeom, 1.0, surfaceIor);
    luminaSpecularAlbedo = vec4(vec3(specReflectance), emissionStrength);
    // x: glass 1, water 2; y/z carry transmission/IOR; w preserves raster alpha.
    luminaPrimaryOptical = vec4(
        isWater ? 2.0 : 1.0, material.transmissionWeight, surfaceIor,
        clamp(texel.a * (isWater ? 1.0 : tint.a), 0.0, 1.0)
    );
    luminaNormal = vec4(interfaceNormal, 0.0);
#else
    // Mirror predicate matching bsdf.glsl exactly using local BT.709 luminance
    float diffuseLuminance = dot(baseColor, vec3(0.2126, 0.7152, 0.0722));
    bool isMirror = material.linearRoughness <= (1.0 / 255.0) &&
        (diffuseLuminance * material.diffuseWeight <= 1.0e-8);
    float transportAlpha = isMirror ? 0.0 : luminaClampRoughness(material.linearRoughness);
    vec3 specAlbedo = isMirror
        ? luminaSchlickFresnel(material.specularF0, nDotV)
        : luminaEnvBRDFApprox(material.specularF0, transportAlpha, nDotV);
    // Match outgoing-horizon rejection in the BSDF. Clamping a back-facing
    // normal to zero cosine would advertise a false bright reflection guide.
    if (nDotV <= 0.0) specAlbedo = vec3(0.0);
    luminaSpecularAlbedo = vec4(specAlbedo, emissionStrength);
    // Specular alpha carries primary emission strength for takers.
    // x = -subsurface marks non-dielectric thin-sheet SSS (0.0 for pure opaque); yzw carries true specularF0 for takers.
#ifdef ALPHA_CUTOUT
    float subsurface = clamp(material.transmissionWeight, 0.0, 1.0);
    luminaPrimaryOptical = vec4(-subsurface, material.specularF0);
#else
    luminaPrimaryOptical = vec4(0.0, material.specularF0);
#endif
    // Raster stores GGX alpha (linear roughness) for transport and DLSS-RR normal/roughness guide.
    luminaNormal = vec4(normal, isMirror ? 0.0 : transportAlpha);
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
    luminaWriteTerrainSurface(texel, tint, material, viewPosition, vec3(0.0), uv, vanillaEmissionLevel, 0.5);
}

void luminaWriteTerrainSurface(
    vec4 texel,
    vec4 tint,
    LuminaMaterial material,
    vec3 viewPosition,
    vec3 viewNormal,
    vec2 uv,
    float vanillaEmissionLevel
) {
    luminaWriteTerrainSurface(texel, tint, material, viewPosition, viewNormal, uv, vanillaEmissionLevel, 0.5);
}

#endif
