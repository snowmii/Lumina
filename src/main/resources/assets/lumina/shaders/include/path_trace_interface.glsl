layout(set = 0, binding = 0) uniform TakerGiSettings {
    vec4 traceParams; // x: max distance, y: total continuation limit, z: diffuse continuation limit, w: transparent IOR
    mat4 viewToWorld;
    mat4 projection;
    ivec4 sceneData; // xyz: current section coordinates
    vec4 cameraOffset; // xyz: current section-local camera position
    ivec4 samplingInfo; // z high 24 bits: aerosol extinction float (low byte masked); x: specular guides, y: frame index, z: RR bit 3, camera in water bit 4, w: prior reference samples (-1: realtime/prewarm)
    vec4 skyColor; // rgb: environment on miss, w: water Tyndall extinction
    vec4 viewEyeOffset; // xyz: effective eye in unbobbed view space, w: unused
    vec4 sunDirection;
    vec4 celestialParams; // x: sun intensity, y: moon intensity, z: disk radius, w: reserved
    mat4 specularReprojection;
    ivec4 lightParams; // x: NEE enabled, y: candidates, z: local/global percentages + RR start + max NEE vertex (bytes), w: history dropoff bits
    vec4 playerBoxMin; // xyz: camera player's box in ray space; min above max when there is none
    vec4 playerBoxMax;
};

layout(set = 0, binding = 2) uniform sampler2D normalTex;
layout(set = 0, binding = 4, rgba16f) uniform image2D outputColor;
layout(set = 0, binding = 6) uniform sampler2D blockAtlas;
layout(set = 0, binding = 8) uniform sampler2D positionTex;
// Alpha carries primary emission strength; RGB remains legacy specular F0.
layout(set = 0, binding = 9) uniform sampler2D specularTex;
// Binding 10 is the canonical material array declared by bsdf.glsl.
layout(set = 0, binding = 11) uniform sampler2D primaryMaterialTex;
layout(set = 0, binding = 12) uniform sampler2D primaryOpticalTex;
layout(set = 0, binding = 14) uniform sampler2D geometricNormalTex;
layout(set = 0, binding = 15) uniform sampler2D sceneColorTex;
layout(set = 0, binding = 16) uniform sampler2D sceneDepthTex;
layout(set = 0, binding = 17, rgba16f) uniform writeonly image2D outputNormal;
layout(set = 0, binding = 18, rgba16f) uniform writeonly image2D outputDiffuse;
layout(set = 0, binding = 19, rgba16f) uniform writeonly image2D outputSpecular;
layout(set = 0, binding = 20, r32f) uniform writeonly image2D outputDepth;
layout(set = 0, binding = 21, rg16f) uniform writeonly image2D outputSpecularMotion;

#define LUMINA_TYNDALL_MEDIUM
#define LUMINA_GEOMETRY_TABLE_BINDING 7
#include "bsdf.glsl"
#include "skylight.glsl"
#include "sky_cache.glsl"
#include "primary_depth.glsl"
#include "rt_query.glsl"

bool luminaFinite(vec3 value) { return !any(isnan(value)) && !any(isinf(value)); }
// Block emitter radiance at one atlas point, before block-light intensity. BSDF hits, NEE samples and the
// NEE power bake all evaluate this, so MIS partners and light selection see the same per-texel emitter.
vec3 luminaBlockEmission(vec4 texel, vec3 tint, float level) {
    return luminaSrgbToLinear(clamp(texel.rgb * tint, vec3(0.0), vec3(1.0))) * texel.a * level;
}
vec3 evaluateHitEmission(LuminaBounceHit hit, vec3 rayDirection, float blockLightIntensity) {
    if (!luminaHasBrightness(hit.emissionLevel)) return vec3(0.0);
    if (hit.blockMaterial) return luminaBlockEmission(hit.texel, hit.tint, hit.emissionLevel) * blockLightIntensity;
    return luminaDirectBrightness(hit.texel, hit.emissionLevel, blockLightIntensity);
}

float luminaPixelConeSpread(mat4 proj, vec2 size) {
    return max(2.0 / (abs(proj[0][0]) * size.x), 2.0 / (abs(proj[1][1]) * size.y));
}

vec3 sampleAdjacentViewPosition(sampler2D posTex, vec2 uv, vec3 fallbackCenter) {
    vec4 pos = texture(posTex, uv);
    return luminaFinite(pos.xyz) && pos.w > 0.0 ? pos.xyz : fallbackCenter;
}

vec3 reconstructViewNormalFromNeighborPositions(sampler2D posTex, vec2 uv, vec3 center) {
    vec2 texel = 1.0 / vec2(textureSize(posTex, 0));
    vec3 right = sampleAdjacentViewPosition(posTex, uv + vec2(texel.x, 0.0), center);
    vec3 left  = sampleAdjacentViewPosition(posTex, uv - vec2(texel.x, 0.0), center);
    vec3 up    = sampleAdjacentViewPosition(posTex, uv + vec2(0.0, texel.y), center);
    vec3 down  = sampleAdjacentViewPosition(posTex, uv - vec2(0.0, texel.y), center);
    return normalize(cross(right - left, up - down));
}


#include "specular_motion.glsl"
