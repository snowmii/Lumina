#ifndef LUMINA_MATERIAL_SAMPLING_GLSL
#define LUMINA_MATERIAL_SAMPLING_GLSL

// Unified multi-layer texture sampling for Lumina material atlas.
// Computes screen footprint, derivatives, and filtered coordinates once for all 3 layers.
void luminaSampleMaterialLayers(
    sampler2DArray source,
    vec2 uv,
    vec2 pixelSize,
    bool useRgss,
    out vec4 layer0,
    out vec4 layer1,
    out vec4 layer2,
    vec2 du,
    vec2 dv
) {
    vec2 texelScreenSize = max(sqrt(du * du + dv * dv), vec2(1.0e-20));

    vec2 uvTexelCoords = uv / pixelSize;
    vec2 texelCenter = round(uvTexelCoords) - 0.5;
    vec2 texelOffset = clamp((uvTexelCoords - texelCenter - 0.5) * pixelSize / texelScreenSize + 0.5, 0.0, 1.0);
    vec2 nearestUv = (texelCenter + texelOffset) * pixelSize;
    // Bias the mip footprint only; preserve atlas-safe texel reconstruction and RGSS offsets.
    float mipScale = exp2(LuminaRelief.w);
    vec2 mipDu = du * mipScale;
    vec2 mipDv = dv * mipScale;

    if (!useRgss) {
        layer0 = textureGrad(source, vec3(nearestUv, 0.0), mipDu, mipDv);
        layer1 = textureGrad(source, vec3(nearestUv, 1.0), mipDu, mipDv);
        layer2 = textureGrad(source, vec3(nearestUv, 2.0), mipDu, mipDv);
        return;
    }

    float minPixelSize = min(pixelSize.x, pixelSize.y);
    float blendFactor = smoothstep(minPixelSize, minPixelSize * 2.0, max(texelScreenSize.x, texelScreenSize.y));
    float effectiveDerivative = sqrt(min(length(du), length(dv)) * max(length(du), length(dv)));
    float mipLevelExact = max(0.0, log2(effectiveDerivative / minPixelSize) + LuminaRelief.w);
    float mipLevelLow = floor(mipLevelExact);
    float mipLevelHigh = mipLevelLow + 1.0;

    const vec2 offsets[4] = vec2[](
        vec2(0.125, 0.375), vec2(-0.125, -0.375),
        vec2(0.375, -0.125), vec2(-0.375, 0.125)
    );

    vec4 rgss0Low = vec4(0.0), rgss0High = vec4(0.0);
    vec4 rgss1Low = vec4(0.0), rgss1High = vec4(0.0);
    vec4 rgss2Low = vec4(0.0), rgss2High = vec4(0.0);

    for (int i = 0; i < 4; ++i) {
        vec2 sampleUv = uv + offsets[i] * pixelSize;
        rgss0Low += textureLod(source, vec3(sampleUv, 0.0), mipLevelLow);
        rgss0High += textureLod(source, vec3(sampleUv, 0.0), mipLevelHigh);
        rgss1Low += textureLod(source, vec3(sampleUv, 1.0), mipLevelLow);
        rgss1High += textureLod(source, vec3(sampleUv, 1.0), mipLevelHigh);
        rgss2Low += textureLod(source, vec3(sampleUv, 2.0), mipLevelLow);
        rgss2High += textureLod(source, vec3(sampleUv, 2.0), mipLevelHigh);
    }

    float fracMip = fract(mipLevelExact);
    vec4 rgss0 = mix(rgss0Low * 0.25, rgss0High * 0.25, fracMip);
    vec4 rgss1 = mix(rgss1Low * 0.25, rgss1High * 0.25, fracMip);
    vec4 rgss2 = mix(rgss2Low * 0.25, rgss2High * 0.25, fracMip);

    layer0 = mix(textureGrad(source, vec3(nearestUv, 0.0), mipDu, mipDv), rgss0, blendFactor);
    layer1 = mix(textureGrad(source, vec3(nearestUv, 1.0), mipDu, mipDv), rgss1, blendFactor);
    layer2 = mix(textureGrad(source, vec3(nearestUv, 2.0), mipDu, mipDv), rgss2, blendFactor);
}

void luminaSampleMaterialLayers(sampler2DArray source, vec2 uv, vec2 pixelSize, bool useRgss,
    out vec4 layer0, out vec4 layer1, out vec4 layer2) {
    luminaSampleMaterialLayers(source, uv, pixelSize, useRgss, layer0, layer1, layer2, dFdx(uv), dFdy(uv));
}

#endif
