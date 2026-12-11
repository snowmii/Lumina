#ifndef LUMINA_SCENE_MATERIAL_ATLAS_GLSL
#define LUMINA_SCENE_MATERIAL_ATLAS_GLSL

#include "core/math.glsl"

layout(set = 0, binding = 10) uniform sampler2DArray materialAtlas;
layout(set = 0, binding = 11) uniform sampler2D materialLookup;

// Material lookup texture header validation and offset encoding.
const uint LOOKUP_HEADER_TAG = 167u;
const uint LOOKUP_MAX_LOG2_DIM = 14u;
const int LOOKUP_OFFSET_BIAS = 32768;

const float FLAT_NORMAL_BYTE = 128.0 / 255.0;
const float DEFAULT_DIELECTRIC = 10.0 / 255.0;
const float DEFAULT_POROSITY = (128.0 + 19.0) / 255.0;

// Material atlas layout: lookup grid (original size, cell shift, lookup width), inverse atlas size and top mip.
struct MaterialAtlasInfo {
    uvec4 grid;
    vec2 invAtlasSize;
    float maxLod;
};

// Read a lookup texel as four raw bytes.
uvec4 lookupBytes(ivec2 xy) {
    return uvec4(round(texelFetch(materialLookup, xy, 0) * 255.0));
}

// Parse the lookup header (tag, log2 dims, cell shift); without a valid header assume a 1:1 identity mapping.
MaterialAtlasInfo loadMaterialAtlasInfo() {
    MaterialAtlasInfo info;
    vec2 atlasSize = vec2(textureSize(materialAtlas, 0).xy);
    info.invAtlasSize = 1.0 / atlasSize;
    info.maxLod = max(float(textureQueryLevels(materialAtlas) - 1), 0.0);
    uvec4 header = lookupBytes(ivec2(0));
    bool valid = header.w == LOOKUP_HEADER_TAG
        && all(lessThanEqual(header.xy, uvec2(LOOKUP_MAX_LOG2_DIM)))
        && header.z <= min(header.x, header.y);
    if (valid) {
        uvec2 origSize = uvec2(1u) << header.xy;
        info.grid = uvec4(origSize, header.z, uint(textureSize(materialLookup, 0).x));
    } else {
        info.grid = uvec4(uvec2(atlasSize), 32u, 1u);
    }
    return info;
}

// Find the atlas offset for the cell containing uv; all-zero means no material, 16-bit bias-encoded delta otherwise.
bool lookupMaterialDelta(MaterialAtlasInfo info, vec2 uv, out ivec2 delta) {
    uint shift = info.grid.z;
    if (shift > LOOKUP_MAX_LOG2_DIM) {
        delta = ivec2(0);
        return true;
    }
    uvec2 origSize = info.grid.xy;
    uvec2 cell = uvec2(clamp(floor(uv * vec2(origSize)), vec2(0.0), vec2(origSize - 1u))) >> shift;
    uint index = 1u + cell.y * (origSize.x >> shift) + cell.x;
    uint lookupW = info.grid.w;
    ivec2 coord = (lookupW & (lookupW - 1u)) == 0u
        ? ivec2(index & (lookupW - 1u), index >> uint(findLSB(lookupW)))
        : ivec2(index % lookupW, index / lookupW);
    uvec4 offset = lookupBytes(coord);
    if (all(equal(offset, uvec4(0u)))) {
        delta = ivec2(0);
        return false;
    }
    delta = ivec2((offset.xz << 8u) | offset.yw) - ivec2(LOOKUP_OFFSET_BIAS);
    return true;
}

// Sample normal/AO and properties from the atlas; defaults to flat normal and default dielectric when absent. Roughness is squared (stored perceptually).
bool sampleBlockMaterial(MaterialAtlasInfo info, vec2 uv, float lod, out vec4 normalAo, out vec4 props) {
    ivec2 delta;
    if (!lookupMaterialDelta(info, uv, delta)) {
        normalAo = vec4(FLAT_NORMAL_BYTE, FLAT_NORMAL_BYTE, 1.0, 1.0);
        props = vec4(1.0, 1.0, DEFAULT_DIELECTRIC, DEFAULT_POROSITY);
        return false;
    }
    vec2 mappedUv = (uv * vec2(info.grid.xy) + vec2(delta)) * info.invAtlasSize;
    float mip = clamp(lod, 0.0, info.maxLod);
    normalAo = textureLod(materialAtlas, vec3(mappedUv, 0.0), mip);
    props = textureLod(materialAtlas, vec3(mappedUv, 1.0), mip);
    props.r *= props.r;
    return true;
}

bool sampleBlockProps(MaterialAtlasInfo info, vec2 uv, float lod, out vec4 props) {
    ivec2 delta;
    if (!lookupMaterialDelta(info, uv, delta)) {
        props = vec4(1.0, 1.0, DEFAULT_DIELECTRIC, DEFAULT_POROSITY);
        return false;
    }
    vec2 mappedUv = (uv * vec2(info.grid.xy) + vec2(delta)) * info.invAtlasSize;
    props = textureLod(materialAtlas, vec3(mappedUv, 1.0), clamp(lod, 0.0, info.maxLod));
    props.r *= props.r;
    return true;
}

// Emission is stored in the green channel of the properties layer.
float sampleBlockEmission(MaterialAtlasInfo info, vec2 uv, float lod, ivec2 delta) {
    vec2 mappedUv = (uv * vec2(info.grid.xy) + vec2(delta)) * info.invAtlasSize;
    return textureLod(materialAtlas, vec3(mappedUv, 1.0), clamp(lod, 0.0, info.maxLod)).g;
}

// Atlas emission bytes: 0..EMISSION_AUTHORED_MAX scale the emitter level, EMISSION_UNMAPPED means "use the level as is".
const float EMISSION_AUTHORED_MAX = 254.0;
const float EMISSION_UNMAPPED = 255.0;
const float EMISSION_MIN = 0.001;

float emissionStrengthOf(float atlasEmission, float emitterLevel, float blockLightScale) {
    float combined = atlasEmission > (EMISSION_AUTHORED_MAX + 0.5) / EMISSION_UNMAPPED
        ? max(emitterLevel, 0.0)
        : (emitterLevel > 0.0 ? emitterLevel : 1.0) * atlasEmission * (EMISSION_UNMAPPED / EMISSION_AUTHORED_MAX);
    return combined * blockLightScale;
}

// Radiance a texel emits at a given strength; texel colour is sRGB, tinted per vertex.
vec3 texelEmission(vec4 texel, vec3 tint, float strength) {
    return strength > EMISSION_MIN ? srgbToLinear(clamp(texel.rgb * tint, vec3(0.0), vec3(1.0))) * texel.a * strength : vec3(0.0);
}

#endif
