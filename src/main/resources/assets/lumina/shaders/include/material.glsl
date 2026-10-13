#ifndef LUMINA_MATERIAL_GLSL
#define LUMINA_MATERIAL_GLSL

#include <lumina:parallax.glsl>

// 0: normal/height/AO, 1: specular/roughness, 2: diffuse/emission/transmission/IOR.
uniform sampler2DArray LuminaMaterials;
layout(std140) uniform LuminaMaterialSettings {
    vec4 LuminaRelief; // x: depth multiplier, y: transparentIor, z: dynamicTracing, w: raster mip bias
};

vec2 luminaRasterParallaxUv(sampler2D colorAtlas, vec2 uv, vec3 viewPosition) {
    if (LuminaRelief.x <= 0.0) return uv;
    vec2 dx = dFdx(uv);
    vec2 dy = dFdy(uv);
    vec2 size = vec2(textureSize(LuminaMaterials, 0).xy);
    float footprint = max(length(dx * size), length(dy * size));
    float fade = 1.0 - smoothstep(1.0, 4.0, footprint);
    vec2 offset = luminaReliefOffset(
        dFdx(viewPosition), dFdy(viewPosition), dx, dy, normalize(-viewPosition), LuminaRelief.x
    );
    vec2 displaced = luminaParallaxUv(LuminaMaterials, uv, offset * fade);
    if (all(equal(displaced, uv))) return uv;
    // Match ray-hit alpha acceptance; relief must not carve new cutout holes.
    return textureLod(colorAtlas, displaced, 0.0).a < 1.0 ? uv : displaced;
}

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

LuminaMaterial luminaDecodeMaterial(vec4 normalAo, vec4 specularRoughness, vec4 properties) {
    LuminaMaterial material;
    material.tangentNormal = luminaDecodeNormalXY(normalAo.rg);
    material.ambientOcclusion = normalAo.a;
    material.specularF0 = specularRoughness.rgb;
    material.linearRoughness = specularRoughness.a;
    uint packedProperties = uint(round(properties.a * 255.0));
    material.diffuseWeight = properties.r;
    material.emissionStrength = properties.g;
    material.emissionMapped = packedProperties >= 128u;
    material.transmissionWeight = properties.b;
    float encodedIor = float(packedProperties & 127u) / 127.0;
    material.ior = mix(LUMINA_CANONICAL_IOR_MIN, LUMINA_CANONICAL_IOR_MAX, encodedIor);
    return material;
}

LuminaMaterial luminaMaterialAt(vec2 uv) {
    return luminaDecodeMaterial(
        texture(LuminaMaterials, vec3(uv, 0.0), LuminaRelief.w),
        texture(LuminaMaterials, vec3(uv, 1.0), LuminaRelief.w),
        texture(LuminaMaterials, vec3(uv, 2.0), LuminaRelief.w)
    );
}

#ifdef LUMINA_FILTERED_MATERIAL
#include <lumina:material_sampling.glsl>
LuminaMaterial luminaMaterialAtFiltered(vec2 uv, vec2 texelSize) {
    vec4 l0, l1, l2;
    luminaSampleMaterialLayers(LuminaMaterials, uv, texelSize, UseRgss == 1, l0, l1, l2);
    return luminaDecodeMaterial(l0, l1, l2);
}
#endif

LuminaMaterial luminaDefaultMaterial() {
    LuminaMaterial material;
    material.tangentNormal = vec3(0.0, 0.0, 1.0);
    material.ambientOcclusion = 1.0;
    material.specularF0 = vec3(0.04);
    material.linearRoughness = 1.0;
    material.diffuseWeight = 1.0;
    material.emissionStrength = 0.0;
    material.emissionMapped = false;
    material.transmissionWeight = 0.0;
    material.ior = 1.5;
    return material;
}

#endif
