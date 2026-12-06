#ifndef LUMINA_MATERIAL_ATLAS_UV_GLSL
#define LUMINA_MATERIAL_ATLAS_UV_GLSL

#include "emission.glsl"

const uint LUMINA_LOOKUP_HEADER_TAG = 167u;
const uint LUMINA_LOOKUP_MAX_LOG2_DIM = 14u;
const int LUMINA_LOOKUP_OFFSET_BIAS = 32768;
const uint LUMINA_MATERIAL_WATER_FLAG = 64u;
const uint LUMINA_MATERIAL_POROSITY_FLAG = 128u;
const uint LUMINA_MATERIAL_METAL_CODE_MIN = 230u;
const float LUMINA_MATERIAL_FLAT_NORMAL = 128.0 / 255.0;
const float LUMINA_MATERIAL_DEFAULT_DIELECTRIC = 10.0 / 255.0;
const float LUMINA_MATERIAL_DEFAULT_POROSITY = (128.0 + 19.0) / 255.0;
const float LUMINA_MATERIAL_TRILINEAR_EPS = 1.0e-3;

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
    if (header.w != LUMINA_LOOKUP_HEADER_TAG
        || any(greaterThan(header.xy, uvec2(LUMINA_LOOKUP_MAX_LOG2_DIM)))
        || header.z > min(header.x, header.y)) {
        return LuminaMaterialUv(uv, vec2(1.0), true);
    }
    uvec2 originalSize = uvec2(1u) << header.xy;
    vec2 pixel = uv * vec2(originalSize);
    uvec2 cell = uvec2(clamp(floor(pixel), vec2(0), vec2(originalSize - 1u))) >> header.z;
    uint index = 1u + cell.y * (originalSize.x >> header.z) + cell.x;
    uint lookupWidth = uint(textureSize(luminaMaterialLookup, 0).x);
    uvec4 offset = luminaMaterialLookupBytes(ivec2(index % lookupWidth, index / lookupWidth));
    if (all(equal(offset, uvec4(0u)))) return LuminaMaterialUv(uv, vec2(1.0), false);
    ivec2 delta = ivec2((offset.xz << 8u) | offset.yw) - ivec2(LUMINA_LOOKUP_OFFSET_BIAS);
    vec2 atlasSize = vec2(textureSize(atlas, 0).xy);
    return LuminaMaterialUv((pixel + vec2(delta)) / atlasSize, vec2(originalSize) / atlasSize, true);
}

vec4 luminaDefaultMaterialLayer(int layer) {
    return layer == 0
        ? vec4(LUMINA_MATERIAL_FLAT_NORMAL, LUMINA_MATERIAL_FLAT_NORMAL, 1.0, 1.0)
        : vec4(1.0, 1.0, LUMINA_MATERIAL_DEFAULT_DIELECTRIC, LUMINA_MATERIAL_DEFAULT_POROSITY);
}

vec4 luminaDecodeMaterialProperties(vec4 properties) {
    properties.r *= properties.r;
    return properties;
}

void luminaResolveMaterialLod(sampler2DArray atlas, float lod, out float lodLo, out float lodHi, out float frac) {
    float maxLod = max(float(textureQueryLevels(atlas) - 1), 0.0);
    float clamped = clamp(lod, 0.0, maxLod);
#ifdef LUMINA_SINGLE_MIP_FILTER
    lodLo = min(floor(clamped + 0.5), maxLod);
    lodHi = lodLo;
    frac = 0.0;
#else
    lodLo = floor(clamped);
    lodHi = min(lodLo + 1.0, maxLod);
    frac = fract(clamped);
#endif
}

vec4 luminaBlendMaterialLayer(vec4 lo, vec4 hi, int layer, float frac) {
    if (layer == 1) {
        vec4 hiProps = luminaDecodeMaterialProperties(hi);
        return vec4(mix(lo.r, hiProps.r, frac), luminaBlendAtlasEmission(lo.g, hiProps.g, frac), lo.ba);
    }
    return mix(lo, hi, frac);
}

vec4 luminaSampleMaterialLayerLod(sampler2DArray atlas, vec2 uv, int layer, float lod) {
    float lodLo, lodHi, frac;
    luminaResolveMaterialLod(atlas, lod, lodLo, lodHi, frac);
    vec4 lo = textureLod(atlas, vec3(uv, float(layer)), lodLo);
    if (layer == 1) lo = luminaDecodeMaterialProperties(lo);
    if (frac <= LUMINA_MATERIAL_TRILINEAR_EPS || lodHi <= lodLo) return lo;
    return luminaBlendMaterialLayer(lo, textureLod(atlas, vec3(uv, float(layer)), lodHi), layer, frac);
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
    float lodLo, lodHi, frac;
    luminaResolveMaterialLod(atlas, lod, lodLo, lodHi, frac);
    normalAo = textureLod(atlas, vec3(mapped.uv, 0.0), lodLo);
    materialProps = luminaDecodeMaterialProperties(textureLod(atlas, vec3(mapped.uv, 1.0), lodLo));
    if (frac > LUMINA_MATERIAL_TRILINEAR_EPS && lodHi > lodLo) {
        normalAo = luminaBlendMaterialLayer(normalAo, textureLod(atlas, vec3(mapped.uv, 0.0), lodHi), 0, frac);
        materialProps = luminaBlendMaterialLayer(materialProps, textureLod(atlas, vec3(mapped.uv, 1.0), lodHi), 1, frac);
    }
}

#endif
