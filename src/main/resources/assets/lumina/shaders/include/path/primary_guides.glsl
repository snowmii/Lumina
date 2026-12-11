#ifndef LUMINA_PATH_PRIMARY_GUIDES_GLSL
#define LUMINA_PATH_PRIMARY_GUIDES_GLSL

#include "path/shading.glsl"

vec3 envBrdfApprox(vec3 f0, float alpha, float nDotV) {
    nDotV = clamp(abs(nDotV), 0.0, 1.0);
    alpha = clamp(alpha, 0.0, 1.0);
    vec4 X = vec4(1.0, nDotV, nDotV * nDotV, nDotV * nDotV * nDotV);
    vec4 Y = vec4(1.0, alpha, alpha * alpha, alpha * alpha * alpha);
    float m1x = 0.99044 * X.x - 1.28514 * X.y;
    float m1y = 1.29678 * X.x - 0.755907 * X.y;
    float biasNum = m1x * Y.x + m1y * Y.y;
    float m2x = X.x + 2.92338 * X.y + 59.4188 * X.w;
    float m2y = 20.3225 * X.x - 27.0302 * X.y + 222.592 * X.w;
    float m2w = 121.563 * X.x + 626.13 * X.y + 316.627 * X.w;
    float biasDen = m2x * Y.x + m2y * Y.y + m2w * Y.w;
    float m3x = 0.0365463 * X.x + 3.32707 * X.y;
    float m3y = 9.0632 * X.x - 9.04756 * X.y;
    float scaleNum = m3x * Y.x + m3y * Y.y;
    float m4x = X.x + 3.59685 * X.z - 1.36772 * X.w;
    float m4y = 9.04401 * X.x - 16.3174 * X.z + 9.22949 * X.w;
    float m4w = 5.56589 * X.x + 19.7886 * X.z - 20.2123 * X.w;
    float scaleDen = m4x * Y.x + m4y * Y.y + m4w * Y.w;
    float bias = biasNum / max(biasDen, 1.0e-7);
    float scale = scaleNum / max(scaleDen, 1.0e-7);
    bias *= clamp(f0.g * 50.0, 0.0, 1.0);
    return clamp(f0 * max(0.0, scale) + max(0.0, bias), 0.0, 1.0);
}

float rrMaterialRoughness(Material mat) {
    return isExactDelta(mat) ? 0.0 : clampRoughness(mat.roughness);
}

vec3 directionalSpecularGuide(Material mat, vec3 normal, vec3 outgoing) {
    float nDotV = clamp(abs(dot(normal, outgoing)), 0.0, 1.0);
    return isExactDelta(mat)
        ? schlickFresnel(mat.specularF0, nDotV)
        : envBrdfApprox(mat.specularF0, clampRoughness(mat.roughness), nDotV);
}

void writeRrMissGuides(ivec2 pixel, vec3 throughput, bool crossed, float aux) {
    vec3 skyNormal = normalize(viewToWorld[2].xyz);
    imageStore(outputNormal, pixel, vec4(skyNormal, crossed ? 0.0 : 1.0));
    imageStore(outputDiffuse, pixel, vec4(crossed ? clamp(throughput, 0.0, 1.0) : vec3(1.0), 0.0));
    imageStore(outputSpecular, pixel, vec4(crossed ? clamp(vec3(aux), 0.0, 1.0) : vec3(0.0), 0.0));
    imageStore(outputBiasCurrentColor, pixel, vec4(0.0));
}

void writeRrSurfaceGuides(ivec2 pixel, Surface s, vec3 throughput, bool crossed, float aux) {
    vec3 scale = crossed ? throughput : vec3(1.0);
    vec3 diffuse = s.material.diffuseAlbedo * s.material.diffuseWeight * scale;
    vec3 spec = dot(s.shadingNormal, s.outgoing) > 0.0
        ? directionalSpecularGuide(s.material, s.shadingNormal, s.outgoing) * scale
        : vec3(0.0);
    if (crossed) spec += vec3(aux);
    float guideRough = crossed && aux > 0.0 ? 0.0 : rrMaterialRoughness(s.material);
    float perceptualRoughness = sqrt(clamp(guideRough, 0.0, 1.0));
    imageStore(outputNormal, pixel, vec4(s.shadingNormal, perceptualRoughness));
    imageStore(outputDiffuse, pixel, vec4(clamp(diffuse, 0.0, 1.0), 1.0));
    imageStore(outputSpecular, pixel, vec4(clamp(spec, 0.0, 1.0), 0.0));
    imageStore(outputBiasCurrentColor, pixel, vec4(dot(s.emission, s.emission) > 0.0 ? 1.0 : 0.0));
}

void writeOutputColor(ivec2 pixel, vec3 radiance) {
    int spp = samplesPerPixel();
    vec3 mean = finiteVec3(radiance) ? radiance / float(spp) : vec3(0.0);
    if (stepSample() > 0u) mean += imageLoad(outputColor, pixel).rgb;
    if (stepSample() + 1u >= uint(spp) && samplingInfo.w >= 0) {
        uint linearPixel = linearPixelIndex(pixel, imageSize(outputColor));
        if (samplingInfo.w > 0) {
            mean = mix(referenceMean[linearPixel].rgb, mean, 1.0 / float(samplingInfo.w + 1));
        }
        referenceMean[linearPixel] = vec4(mean, 1.0);
    }
    storeOutputColor(pixel, mean);
}

#endif
