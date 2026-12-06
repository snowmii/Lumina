#ifndef LUMINA_EMISSION_GLSL
#define LUMINA_EMISSION_GLSL

const float LUMINA_EMISSION_BRIGHTNESS_MIN = 0.001;
const float LUMINA_EMISSION_AUTHORED_MAX = 254.0;
const float LUMINA_EMISSION_UNMAPPED = 255.0;
const float LUMINA_UNMAPPED_EMISSION_THRESHOLD = (LUMINA_EMISSION_AUTHORED_MAX + 0.5) / LUMINA_EMISSION_UNMAPPED;
const float LUMINA_AUTHORED_EMISSION_SCALE = LUMINA_EMISSION_UNMAPPED / LUMINA_EMISSION_AUTHORED_MAX;

bool luminaHasBrightness(float emissionLevel) {
    return emissionLevel > LUMINA_EMISSION_BRIGHTNESS_MIN;
}

bool luminaIsUnmappedEmission(float atlasEmission) {
    return atlasEmission > LUMINA_UNMAPPED_EMISSION_THRESHOLD;
}

bool luminaIsAuthoredEmission(float atlasEmission) {
    return atlasEmission > 0.0 && atlasEmission <= LUMINA_UNMAPPED_EMISSION_THRESHOLD;
}

float luminaBlendAtlasEmission(float loEmission, float hiEmission, float frac) {
    return (luminaIsUnmappedEmission(loEmission) || luminaIsUnmappedEmission(hiEmission))
        ? 1.0
        : mix(loEmission, hiEmission, frac);
}

float luminaCombineEmission(float emitterLevel, float atlasEmission) {
    if (luminaIsUnmappedEmission(atlasEmission)) return max(emitterLevel, 0.0);
    float scale = emitterLevel > 0.0 ? emitterLevel : 1.0;
    return scale * atlasEmission * LUMINA_AUTHORED_EMISSION_SCALE;
}

#ifndef LUMINA_SRGB_TO_LINEAR_DEFINED
#define LUMINA_SRGB_TO_LINEAR_DEFINED
vec3 luminaSrgbToLinear(vec3 color) {
    bvec3 cutoff = lessThanEqual(color, vec3(0.04045));
    vec3 low = color / 12.92;
    vec3 high = pow((color + 0.055) / 1.055, vec3(2.4));
    return mix(high, low, cutoff);
}
#endif

vec3 luminaEvalEmission(vec4 texel, vec3 tint, float level) {
    return luminaHasBrightness(level)
        ? luminaSrgbToLinear(clamp(texel.rgb * tint, vec3(0.0), vec3(1.0))) * texel.a * level
        : vec3(0.0);
}

#endif
