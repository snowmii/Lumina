// RTXPT reference accumulation: one device-local FP32 mean per pixel, 1/(n+1).
layout(std430, set = 0, binding = 13) buffer ReferenceStorage { vec4 referenceMean[]; };
#ifndef LUMINA_REFERENCE_MODE
#define LUMINA_REFERENCE_MODE true
#endif
bool referenceComplete() { return LUMINA_REFERENCE_MODE && samplingInfo.w >= 0 && sunDirection.w < 0.5; }
vec3 referenceRadiance(uint pixel, vec3 radiance) {
    if (!LUMINA_REFERENCE_MODE || samplingInfo.w < 0) return radiance;
    if (samplingInfo.w > 0) radiance = mix(referenceMean[pixel].rgb, radiance, 1.0 / float(samplingInfo.w + 1));
    referenceMean[pixel] = vec4(radiance, 1.0);
    return radiance;
}
