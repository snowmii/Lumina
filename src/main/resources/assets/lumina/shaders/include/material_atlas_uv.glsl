#ifndef LUMINA_MATERIAL_ATLAS_UV_GLSL
#define LUMINA_MATERIAL_ATLAS_UV_GLSL

struct LuminaMaterialUv {
    vec2 uv;
    vec2 scale;
    bool mapped;
};

uvec4 luminaMaterialLookupBytes(sampler2DArray atlas, ivec2 xy) {
    return uvec4(round(texelFetch(atlas, ivec3(xy, 2), 0) * 255.0));
}

uvec4 luminaMaterialLookupHeader(sampler2DArray atlas, ivec3 size) {
    return size.z == 3 ? luminaMaterialLookupBytes(atlas, ivec2(0)) : uvec4(0u);
}

LuminaMaterialUv luminaRemapMaterialUv(sampler2DArray atlas, vec2 uv) {
    ivec3 size = textureSize(atlas, 0);
    uvec4 header = luminaMaterialLookupHeader(atlas, size);
    if (header.w != 167u || any(greaterThan(header.xy, uvec2(14u))) || header.z > min(header.x, header.y))
        return LuminaMaterialUv(uv, vec2(1.0), true);
    uvec2 originalSize = uvec2(1u) << header.xy;
    vec2 pixel = uv * vec2(originalSize);
    uvec2 cell = uvec2(clamp(floor(pixel), vec2(0), vec2(originalSize - 1u))) >> header.z;
    uint index = 1u + cell.y * (originalSize.x >> header.z) + cell.x;
    uvec4 offset = luminaMaterialLookupBytes(atlas, ivec2(index % uint(size.x), index / uint(size.x)));
    if (all(equal(offset, uvec4(0u)))) return LuminaMaterialUv(uv, vec2(1.0), false);
    ivec2 delta = ivec2((offset.xz << 8u) | offset.yw) - ivec2(32768);
    return LuminaMaterialUv((pixel + vec2(delta)) / vec2(size.xy), vec2(originalSize) / vec2(size.xy), true);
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
    float lodLo = floor(clamped);
    float lodHi = min(lodLo + 1.0, maxLod);
    float frac = fract(clamped);
    vec4 lo = textureLod(atlas, vec3(uv, float(layer)), lodLo);
    if (layer == 1) lo = luminaDecodeMaterialProperties(lo);
    if (frac <= 1.0e-3 || lodHi <= lodLo) return lo;
    vec4 hi = textureLod(atlas, vec3(uv, float(layer)), lodHi);
    if (layer == 1) {
        return vec4(mix(lo.rg, luminaDecodeMaterialProperties(hi).rg, frac), lo.ba);
    }
    return mix(lo, hi, frac);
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
    float lodLo = floor(clamped);
    float lodHi = min(lodLo + 1.0, maxLod);
    float frac = fract(clamped);
    normalAo = textureLod(atlas, vec3(mapped.uv, 0.0), lodLo);
    materialProps = luminaDecodeMaterialProperties(textureLod(atlas, vec3(mapped.uv, 1.0), lodLo));
    if (frac > 1.0e-3 && lodHi > lodLo) {
        vec4 normalAoHi = textureLod(atlas, vec3(mapped.uv, 0.0), lodHi);
        vec4 materialPropsHi = textureLod(atlas, vec3(mapped.uv, 1.0), lodHi);
        normalAo = mix(normalAo, normalAoHi, frac);
        materialProps.rg = mix(materialProps.rg, luminaDecodeMaterialProperties(materialPropsHi).rg, frac);
    }
}

#endif
