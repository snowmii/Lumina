layout(set = 0, binding = 0) uniform TakerGiSettings {
    vec4 traceParams;
    mat4 viewToWorld;
    mat4 projection;
    ivec4 sceneData;
    vec4 cameraOffset;
    ivec4 samplingInfo;
    vec4 waterMedium;
    vec4 viewEyeOffset;
    vec4 sunDirection;
    vec4 celestialParams;
    mat4 specularReprojection;
    ivec4 lightParams;
    mat4 feedbackReprojection;
    mat4 inverseProjection;
#ifdef LUMINA_REFRACTION_MOTION
    vec4 cameraDelta;
#endif
};

layout(set = 0, binding = 4, rgba16f) uniform image2D outputColor;
layout(set = 0, binding = 6) uniform sampler2D blockAtlas;
layout(set = 0, binding = 17, rgba16f) uniform writeonly image2D outputNormal;
layout(set = 0, binding = 18, rgba16f) uniform image2D outputDiffuse;
layout(set = 0, binding = 19, rgba16f) uniform writeonly image2D outputSpecular;
layout(set = 0, binding = 20, r32f) uniform image2D outputDepth;
layout(set = 0, binding = 21, rg16f) uniform writeonly image2D outputSpecularMotion;
layout(set = 0, binding = 29, rgba16f) uniform image2D specularHitDistance;
layout(set = 0, binding = 30, r8) uniform writeonly image2D outputBiasCurrentColor;

#define LUMINA_TYNDALL_MEDIUM
#define LUMINA_GEOMETRY_TABLE_BINDING 7
#define LUMINA_PROXY_REQUEST_BINDING 27
#include "bsdf.glsl"
#include "atmosphere.glsl"
#include "sky_cache.glsl"
#include "rt_query.glsl"

bool luminaFinite(vec3 value) { return !any(isnan(value)) && !any(isinf(value)); }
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

#include "specular_motion.glsl"
