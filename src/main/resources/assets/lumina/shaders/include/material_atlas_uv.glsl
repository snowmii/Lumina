#ifndef LUMINA_MATERIAL_ATLAS_UV_GLSL
#define LUMINA_MATERIAL_ATLAS_UV_GLSL

struct LuminaMaterialUv {
    vec2 uv;
    vec2 scale;
    bool mapped;
};

layout(binding = 11) uniform sampler2D luminaMaterialLookup;

uvec4 luminaMaterialLookupBytes(ivec2 xy) {
    return uvec4(round(texelFetch(luminaMaterialLookup, xy, 0) * 255.0));
}

LuminaMaterialUv luminaRemapMaterialUv(sampler2DArray atlas, vec2 uv) {
    uvec4 header = luminaMaterialLookupBytes(ivec2(0));
    if (header.w != 167u || any(greaterThan(header.xy, uvec2(14u))) || header.z > min(header.x, header.y))
        return LuminaMaterialUv(uv, vec2(1.0), true);
    uvec2 originalSize = uvec2(1u) << header.xy;
    vec2 pixel = uv * vec2(originalSize);
    uvec2 cell = uvec2(clamp(floor(pixel), vec2(0), vec2(originalSize - 1u))) >> header.z;
    uint index = 1u + cell.y * (originalSize.x >> header.z) + cell.x;
    uint lookupWidth = uint(textureSize(luminaMaterialLookup, 0).x);
    uvec4 offset = luminaMaterialLookupBytes(ivec2(index % lookupWidth, index / lookupWidth));
    if (all(equal(offset, uvec4(0u)))) return LuminaMaterialUv(uv, vec2(1.0), false);
    ivec2 delta = ivec2((offset.xz << 8u) | offset.yw) - ivec2(32768);
    vec2 atlasSize = vec2(textureSize(atlas, 0).xy);
    return LuminaMaterialUv((pixel + vec2(delta)) / atlasSize, vec2(originalSize) / atlasSize, true);
}

vec4 luminaDefaultMaterialLayer(int layer) {
    return layer == 0 ? vec4(128.0 / 255.0, 128.0 / 255.0, 1.0, 1.0)
        : vec4(1.0, 1.0, 10.0 / 255.0, (128.0 + 19.0) / 255.0);
}

vec4 luminaDecodeMaterialProperties(vec4 properties) {
    properties.r *= properties.r;
    return properties;
}

vec4 luminaSampleMaterialLayerLod(sampler2DArray atlas, vec2 uv, int layer, float lod) {
    float maxLod = max(float(textureQueryLevels(atlas) - 1), 0.0);
    float clamped = clamp(lod, 0.0, maxLod);
#ifdef LUMINA_SINGLE_MIP_FILTER
    float singleLod = min(floor(clamped + 0.5), maxLod);
    vec4 texel = textureLod(atlas, vec3(uv, float(layer)), singleLod);
    return layer == 1 ? luminaDecodeMaterialProperties(texel) : texel;
#else
    float lodLo = floor(clamped);
    float lodHi = min(lodLo + 1.0, maxLod);
    float frac = fract(clamped);
    vec4 lo = textureLod(atlas, vec3(uv, float(layer)), lodLo);
    if (layer == 1) lo = luminaDecodeMaterialProperties(lo);
    if (frac <= 1.0e-3 || lodHi <= lodLo) return lo;
    vec4 hi = textureLod(atlas, vec3(uv, float(layer)), lodHi);
    if (layer == 1) {
        vec4 hiProps = luminaDecodeMaterialProperties(hi);
        float emission = (lo.g > 254.5 / 255.0 || hiProps.g > 254.5 / 255.0)
            ? 1.0 : mix(lo.g, hiProps.g, frac);
        return vec4(mix(lo.r, hiProps.r, frac), emission, lo.ba);
    }
    return mix(lo, hi, frac);
#endif
}

vec4 luminaSampleMaterialLod(sampler2DArray atlas, vec2 uv, int layer, float lod) {
    LuminaMaterialUv mapped = luminaRemapMaterialUv(atlas, uv);
    if (!mapped.mapped) return luminaDefaultMaterialLayer(layer);
    return luminaSampleMaterialLayerLod(atlas, mapped.uv, layer, lod);
}

void luminaSampleMaterialLayersLod(
    sampler2DArray atlas,
    vec2 uv,
    float lod,
    out vec4 normalAo,
    out vec4 materialProps
) {
    LuminaMaterialUv mapped = luminaRemapMaterialUv(atlas, uv);
    if (!mapped.mapped) {
        normalAo = luminaDefaultMaterialLayer(0);
        materialProps = luminaDefaultMaterialLayer(1);
        return;
    }
    float maxLod = max(float(textureQueryLevels(atlas) - 1), 0.0);
    float clamped = clamp(lod, 0.0, maxLod);
#ifdef LUMINA_SINGLE_MIP_FILTER
    float singleLod = min(floor(clamped + 0.5), maxLod);
    normalAo = textureLod(atlas, vec3(mapped.uv, 0.0), singleLod);
    materialProps = luminaDecodeMaterialProperties(textureLod(atlas, vec3(mapped.uv, 1.0), singleLod));
#else
    float lodLo = floor(clamped);
    float lodHi = min(lodLo + 1.0, maxLod);
    float frac = fract(clamped);
    normalAo = textureLod(atlas, vec3(mapped.uv, 0.0), lodLo);
    materialProps = luminaDecodeMaterialProperties(textureLod(atlas, vec3(mapped.uv, 1.0), lodLo));
    if (frac > 1.0e-3 && lodHi > lodLo) {
        vec4 normalAoHi = textureLod(atlas, vec3(mapped.uv, 0.0), lodHi);
        vec4 materialPropsHi = textureLod(atlas, vec3(mapped.uv, 1.0), lodHi);
        normalAo = mix(normalAo, normalAoHi, frac);
        vec4 decodedHi = luminaDecodeMaterialProperties(materialPropsHi);
        materialProps.r = mix(materialProps.r, decodedHi.r, frac);
        materialProps.g = (materialProps.g > 254.5 / 255.0 || decodedHi.g > 254.5 / 255.0)
            ? 1.0 : mix(materialProps.g, decodedHi.g, frac);
    }
#endif
}

#endif
