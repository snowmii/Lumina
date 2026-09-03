#ifndef LUMINA_MATERIAL_GLSL
#define LUMINA_MATERIAL_GLSL

uniform sampler2D LuminaNormalAo;
uniform sampler2D LuminaSpecularRoughness;
uniform sampler2D LuminaMaterialProperties;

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

vec3 luminaSrgbToLinear(vec3 color) {
    bvec3 cutoff = lessThanEqual(color, vec3(0.04045));
    vec3 low = color / 12.92;
    vec3 high = pow((color + 0.055) / 1.055, vec3(2.4));
    return mix(high, low, cutoff);
}

LuminaMaterial luminaDecodeMaterial(vec4 normalAo, vec4 specularRoughness, vec4 properties) {
    LuminaMaterial material;
    material.tangentNormal = normalize(normalAo.rgb * 2.0 - 1.0);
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
        texture(LuminaNormalAo, uv),
        texture(LuminaSpecularRoughness, uv),
        texture(LuminaMaterialProperties, uv)
    );
}

#ifdef LUMINA_FILTERED_MATERIAL
LuminaMaterial luminaMaterialAtFiltered(vec2 uv, vec2 texelSize) {
    return luminaDecodeMaterial(
        UseRgss == 1 ? sampleRGSS(LuminaNormalAo, uv, texelSize) : sampleNearest(LuminaNormalAo, uv, texelSize),
        UseRgss == 1 ? sampleRGSS(LuminaSpecularRoughness, uv, texelSize) : sampleNearest(LuminaSpecularRoughness, uv, texelSize),
        UseRgss == 1 ? sampleRGSS(LuminaMaterialProperties, uv, texelSize) : sampleNearest(LuminaMaterialProperties, uv, texelSize)
    );
}
#endif

LuminaMaterial luminaUnmaterialled() {
    LuminaMaterial material;
    material.tangentNormal = vec3(0.0, 0.0, 1.0);
    material.ambientOcclusion = 1.0;
    material.specularF0 = vec3(0.0);
    material.linearRoughness = 1.0;
    material.diffuseWeight = 1.0;
    material.emissionStrength = 0.0;
    material.emissionMapped = false;
    material.transmissionWeight = 1.0;
    material.ior = 1.5;
    return material;
}

#endif
