#ifndef LUMINA_SCENE_MATERIAL_ATLAS_GLSL
#define LUMINA_SCENE_MATERIAL_ATLAS_GLSL

#include "core/math.glsl"
#include "core/settings.glsl"
#include "scene/geometry.glsl"

layout(set = 0, binding = 10) uniform sampler2DArray materialAtlas;
layout(set = 0, binding = 11) uniform sampler2D materialLookup;

const uint NO_MATERIAL_TEXTURE = 0xFFFFFFFFu;
const float DEFAULT_DIELECTRIC = 10.0 / 255.0;
const float DEFAULT_POROSITY = 147.0 / 255.0, EMISSION_MIN = 0.001;
const float EMISSION_AUTHORED_MAX = 254.0, EMISSION_UNMAPPED = 255.0;

struct MaterialAtlasInfo { uvec4 grid; vec2 invAtlasSize; float maxLod; };

struct SampledMaterial {
    vec4 normalAo;
    vec4 props;
    bool mapped;
    ivec2 delta;
};

SampledMaterial defaultMaterial() {
    return SampledMaterial(
        vec4(0.5, 0.5, 1.0, 1.0),
        vec4(1.0, 1.0, DEFAULT_DIELECTRIC, DEFAULT_POROSITY),
        false,
        ivec2(0)
    );
}

uvec4 lookupBytes(ivec2 xy) { return uvec4(round(texelFetch(materialLookup, xy, 0) * 255.0)); }

MaterialAtlasInfo loadMaterialAtlasInfo() {
    return MaterialAtlasInfo(atlasGrid, cacheParams.yz, cacheParams.w);
}

bool lookupMaterialDelta(MaterialAtlasInfo info, vec2 uv, out ivec2 delta) {
    uint shift = info.grid.z;
    if (shift > 14u) { delta = ivec2(0); return true; }
    uvec2 sz = info.grid.xy, cell = uvec2(clamp(floor(uv * vec2(sz)), vec2(0.0), vec2(sz - 1u))) >> shift;
    uvec4 off = lookupBytes(ivec2(cell));
    if (all(equal(off, uvec4(0u)))) { delta = ivec2(0); return false; }
    delta = ivec2((off.xz << 8u) | off.yw) - ivec2(32768);
    return true;
}

vec2 mapMaterialUv(MaterialAtlasInfo info, vec2 uv, ivec2 delta) {
    return (uv * vec2(info.grid.xy) + vec2(delta)) * info.invAtlasSize;
}

SampledMaterial sampleMaterial(
    MaterialAtlasInfo info, uint matTex, vec2 lookupUv, vec2 sampleUv, float lod, bool wantNormal
) {
    SampledMaterial sm = defaultMaterial();
    if (matTex == 0u) {
        ivec2 delta;
        if (!lookupMaterialDelta(info, lookupUv, delta)) return sm;
        vec2 mUv = mapMaterialUv(info, sampleUv, delta);
        float mip = clamp(lod, 0.0, info.maxLod);
        if (wantNormal) sm.normalAo = textureLod(materialAtlas, vec3(mUv, 0.0), mip);
        sm.props = textureLod(materialAtlas, vec3(mUv, 1.0), mip);
        sm.props.r *= sm.props.r;
        sm.mapped = true;
        sm.delta = delta;
        return sm;
    }
    if (matTex == NO_MATERIAL_TEXTURE) return sm;
    if (wantNormal) {
        sm.normalAo = textureLod(nonuniformEXT(sampler2D(textures[nonuniformEXT(matTex)], tracerTextureSampler)), sampleUv, 0.0);
    }
    sm.props = textureLod(nonuniformEXT(sampler2D(textures[nonuniformEXT(matTex + 1u)], tracerTextureSampler)), sampleUv, 0.0);
    sm.props.r *= sm.props.r;
    sm.mapped = true;
    return sm;
}

float sampleBlockEmission(MaterialAtlasInfo info, vec2 uv, float lod, ivec2 delta) {
    return textureLod(materialAtlas, vec3(mapMaterialUv(info, uv, delta), 1.0), clamp(lod, 0.0, info.maxLod)).g;
}

float emissionStrengthOf(float atlasEm, float level, float scale) {
    return (atlasEm * 255.0 > 0.5 * (EMISSION_AUTHORED_MAX + EMISSION_UNMAPPED) ? max(level, 0.0) : (level > 0.0 ? level : INV_PI) * atlasEm * (255.0 / EMISSION_AUTHORED_MAX)) * scale;
}

vec3 texelEmission(vec4 texel, vec3 tint, float strength) {
    return strength > EMISSION_MIN ? srgbToLinear(clamp(texel.rgb * tint, 0.0, 1.0)) * texel.a * strength : vec3(0.0);
}

/** A blended surface is only hit as often as it covers what is behind it, so a hit counts in full. */
vec3 hitEmission(uint flags, vec4 texel, vec3 tint, float strength) {
    return texelEmission(blends(flags) ? vec4(texel.rgb, 1.0) : texel, tint, strength);
}

#endif
