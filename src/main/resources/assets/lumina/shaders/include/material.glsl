#ifndef LUMINA_MATERIAL_GLSL
#define LUMINA_MATERIAL_GLSL

#include <lumina:normal_unpack.glsl>

// 0: normal/height/AO, 1: roughness/emission/metalCode/packedProperties (2-layer material atlas).
uniform sampler2DArray LuminaMaterials;
layout(std140) uniform LuminaMaterialSettings {
    vec4 LuminaRelief; // x: unused, y: transparentIor, z: dynamicTracing, w: raster mip bias
};

struct LuminaMaterial {
    vec3 tangentNormal;
    float ambientOcclusion;
    vec3 specularF0;
    float linearRoughness;
    float diffuseWeight;
    float emissionStrength;
    bool emissionMapped;
    float transmissionWeight;
    float ior;
};

const float LUMINA_CANONICAL_IOR_MIN = 1.0;
const float LUMINA_CANONICAL_IOR_MAX = 3.0;

#ifndef LUMINA_SRGB_TO_LINEAR_DEFINED
#define LUMINA_SRGB_TO_LINEAR_DEFINED
vec3 luminaSrgbToLinear(vec3 color) {
    bvec3 cutoff = lessThanEqual(color, vec3(0.04045));
    vec3 low = color / 12.92;
    vec3 high = pow((color + 0.055) / 1.055, vec3(2.4));
    return mix(high, low, cutoff);
}
#endif

#ifndef LUMINA_DECODE_METAL_F0_DEFINED
#define LUMINA_DECODE_METAL_F0_DEFINED
vec3 luminaDecodeMetalF0(uint code, vec3 baseColor) {
    if (code >= 238u) {
        return baseColor;
    } else if (code >= 230u) {
        const vec3 METALS[8] = vec3[8](
            vec3(0.556, 0.547, 0.518), // 230: Iron
            vec3(0.970, 0.816, 0.443), // 231: Gold
            vec3(0.916, 0.920, 0.925), // 232: Aluminium
            vec3(0.557, 0.554, 0.559), // 233: Chrome
            vec3(0.949, 0.778, 0.596), // 234: Copper
            vec3(0.640, 0.638, 0.665), // 235: Lead
            vec3(0.702, 0.676, 0.655), // 236: Platinum
            vec3(0.977, 0.959, 0.906)  // 237: Silver
        );
        return METALS[code - 230u];
    } else {
        return vec3(float(code) / 255.0);
    }
}
#endif

LuminaMaterial luminaDecodeMaterial(vec4 normalAo, vec4 materialProps, vec3 baseColor) {
    LuminaMaterial material;
    material.tangentNormal = luminaDecodeNormalXY(normalAo.rg);
    material.ambientOcclusion = normalAo.a;
    material.linearRoughness = materialProps.r;
    material.emissionStrength = materialProps.g;
    uint metalCode = uint(round(materialProps.b * 255.0));
    material.specularF0 = luminaDecodeMetalF0(metalCode, baseColor);
    uint packedProps = uint(round(materialProps.a * 255.0));
    material.emissionMapped = (packedProps & 128u) != 0u;
    bool isWater = (packedProps & 64u) != 0u;
    material.ior = isWater ? (1.0 + 2.0 * 21.0 / 127.0) : 1.5;
    float extra = float(packedProps & 63u) / 63.0;
    material.transmissionWeight = isWater ? 1.0 : extra;
    // Opaque/cutout sprites pack subsurface into the same bits, so transmission alone must not kill diffuse.
    material.diffuseWeight = (isWater || metalCode >= 230u) ? 0.0 : 1.0;
    return material;
}

LuminaMaterial luminaDecodeMaterial(vec4 normalAo, vec4 materialProps) {
    return luminaDecodeMaterial(normalAo, materialProps, vec3(1.0));
}

LuminaMaterial luminaMaterialAt(vec2 uv) {
    return luminaDecodeMaterial(
        texture(LuminaMaterials, vec3(uv, 0.0), LuminaRelief.w),
        texture(LuminaMaterials, vec3(uv, 1.0), LuminaRelief.w)
    );
}

LuminaMaterial luminaMaterialAt(vec2 uv, vec2 du, vec2 dv) {
    float mipScale = exp2(LuminaRelief.w);
    return luminaDecodeMaterial(
        textureGrad(LuminaMaterials, vec3(uv, 0.0), du * mipScale, dv * mipScale),
        textureGrad(LuminaMaterials, vec3(uv, 1.0), du * mipScale, dv * mipScale)
    );
}

#ifdef LUMINA_FILTERED_MATERIAL
#include <lumina:material_sampling.glsl>
LuminaMaterial luminaMaterialAtFiltered(vec2 uv, vec2 texelSize) {
    vec4 l0, l1;
    luminaSampleMaterialLayers(LuminaMaterials, uv, texelSize, UseRgss == 1, l0, l1);
    return luminaDecodeMaterial(l0, l1);
}
#endif

LuminaMaterial luminaDefaultMaterial() {
    LuminaMaterial material;
    material.tangentNormal = vec3(0.0, 0.0, 1.0);
    material.ambientOcclusion = 1.0;
    material.specularF0 = vec3(0.04);
    material.linearRoughness = 1.0;
    material.diffuseWeight = 1.0;
    material.emissionStrength = 1.0; // Untextured entities and particles emit their vanilla level uniformly.
    material.emissionMapped = false;
    material.transmissionWeight = 0.0;
    material.ior = 1.5;
    return material;
}

#endif
