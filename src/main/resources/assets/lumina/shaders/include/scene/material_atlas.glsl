#ifndef LUMINA_SCENE_MATERIAL_ATLAS_GLSL
#define LUMINA_SCENE_MATERIAL_ATLAS_GLSL

#include "core/math.glsl"

layout(set = 0, binding = 10) uniform sampler2DArray materialAtlas;
layout(set = 0, binding = 11) uniform sampler2D materialLookup;

const float FLAT_NORMAL_BYTE = 128.0 / 255.0, DEFAULT_DIELECTRIC = 10.0 / 255.0;
const float DEFAULT_POROSITY = 147.0 / 255.0, EMISSION_MIN = 0.001;

struct MaterialAtlasInfo { uvec4 grid; vec2 invAtlasSize; float maxLod; };

uvec4 lookupBytes(ivec2 xy) { return uvec4(round(texelFetch(materialLookup, xy, 0) * 255.0)); }

MaterialAtlasInfo loadMaterialAtlasInfo() {
    vec2 atlasSz = vec2(textureSize(materialAtlas, 0).xy);
    uvec4 h = lookupBytes(ivec2(0));
    bool valid = h.w == 167u && all(lessThanEqual(h.xy, uvec2(14u))) && h.z <= min(h.x, h.y);
    uvec4 grid = valid ? uvec4(uvec2(1u) << h.xy, h.z, uint(textureSize(materialLookup, 0).x)) : uvec4(uvec2(atlasSz), 32u, 1u);
    return MaterialAtlasInfo(grid, 1.0 / atlasSz, max(float(textureQueryLevels(materialAtlas) - 1), 0.0));
}

bool lookupMaterialDelta(MaterialAtlasInfo info, vec2 uv, out ivec2 delta) {
    uint shift = info.grid.z;
    if (shift > 14u) { delta = ivec2(0); return true; }
    uvec2 sz = info.grid.xy, cell = uvec2(clamp(floor(uv * vec2(sz)), vec2(0.0), vec2(sz - 1u))) >> shift;
    uint idx = 1u + cell.y * (sz.x >> shift) + cell.x, w = info.grid.w;
    uvec4 off = lookupBytes((w & (w - 1u)) == 0u ? ivec2(idx & (w - 1u), idx >> uint(findLSB(w))) : ivec2(idx % w, idx / w));
    if (all(equal(off, uvec4(0u)))) { delta = ivec2(0); return false; }
    delta = ivec2((off.xz << 8u) | off.yw) - ivec2(32768);
    return true;
}

vec2 mapMaterialUv(MaterialAtlasInfo info, vec2 uv, ivec2 delta) {
    return (uv * vec2(info.grid.xy) + vec2(delta)) * info.invAtlasSize;
}

void sampleBlockAtlas(MaterialAtlasInfo info, vec2 uv, float lod, bool wantNormal, inout vec4 normalAo, inout vec4 props) {
    ivec2 delta;
    if (!lookupMaterialDelta(info, uv, delta)) return;
    vec2 mUv = mapMaterialUv(info, uv, delta);
    float mip = clamp(lod, 0.0, info.maxLod);
    if (wantNormal) normalAo = textureLod(materialAtlas, vec3(mUv, 0.0), mip);
    props = textureLod(materialAtlas, vec3(mUv, 1.0), mip);
    props.r *= props.r;
}

float sampleBlockEmission(MaterialAtlasInfo info, vec2 uv, float lod, ivec2 delta) {
    return textureLod(materialAtlas, vec3(mapMaterialUv(info, uv, delta), 1.0), clamp(lod, 0.0, info.maxLod)).g;
}

float emissionStrengthOf(float atlasEm, float level, float scale) {
    return (atlasEm > 254.5 / 255.0 ? max(level, 0.0) : (level > 0.0 ? level : 1.0) * atlasEm * (255.0 / 254.0)) * scale;
}

vec3 texelEmission(vec4 texel, vec3 tint, float strength) {
    return strength > EMISSION_MIN ? srgbToLinear(clamp(texel.rgb * tint, 0.0, 1.0)) * texel.a * strength : vec3(0.0);
}

#endif
