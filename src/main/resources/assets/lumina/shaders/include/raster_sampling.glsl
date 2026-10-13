#ifndef LUMINA_RASTER_SAMPLING_GLSL
#define LUMINA_RASTER_SAMPLING_GLSL

// Match Minecraft's atlas-safe nearest/RGSS reconstruction. Bias both its explicit
// gradient path and its explicit LOD path; sampler bias alone cannot affect textureLod.
vec4 luminaSampleTerrain(sampler2D source, vec2 uv, vec2 pixelSize, bool useRgss) {
    vec2 du = dFdx(uv);
    vec2 dv = dFdy(uv);
    vec2 texelScreenSize = sqrt(du * du + dv * dv);
    float mipScale = exp2(LuminaRelief.w);
    vec4 nearestColor = sampleNearest(source, uv, pixelSize, du * mipScale, dv * mipScale, texelScreenSize);
    if (!useRgss) return nearestColor;

    float minPixelSize = min(pixelSize.x, pixelSize.y);
    float blendFactor = smoothstep(minPixelSize, minPixelSize * 2.0, max(texelScreenSize.x, texelScreenSize.y));
    float effectiveDerivative = sqrt(min(length(du), length(dv)) * max(length(du), length(dv)));
    float mipLevelExact = max(0.0, log2(effectiveDerivative / minPixelSize) + LuminaRelief.w);
    float mipLevelLow = floor(mipLevelExact);
    const vec2 offsets[4] = vec2[](
        vec2(0.125, 0.375), vec2(-0.125, -0.375),
        vec2(0.375, -0.125), vec2(-0.375, 0.125)
    );
    vec4 low = vec4(0.0), high = vec4(0.0);
    for (int i = 0; i < 4; ++i) {
        vec2 sampleUv = uv + offsets[i] * pixelSize;
        low += textureLod(source, sampleUv, mipLevelLow);
        high += textureLod(source, sampleUv, mipLevelLow + 1.0);
    }
    return mix(nearestColor, mix(low * 0.25, high * 0.25, fract(mipLevelExact)), blendFactor);
}

#endif
