#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D ColorTexture;
layout(std140) uniform LuminaExposureSettings {
    vec4 luminaExposure; // x: currentExposure, y: targetExposure, z: sceneLuminance, w: prevLuminance
};

#include <lumina:highlight_compression.glsl>

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

vec3 aces(vec3 color) {
    const float a = 2.51;
    const float b = 0.03;
    const float c = 2.43;
    const float d = 0.59;
    const float e = 0.14;
    return clamp((color * (a * color + b)) / (color * (c * color + d) + e), 0.0, 1.0);
}

vec3 linearToSrgb(vec3 color) {
    bvec3 cutoff = lessThanEqual(color, vec3(0.0031308));
    vec3 low = color * 12.92;
    vec3 high = 1.055 * pow(color, vec3(1.0 / 2.4)) - 0.055;
    return mix(high, low, cutoff);
}

float dither(ivec2 pixel) {
    return fract(52.9829189 * fract(dot(vec2(pixel), vec2(0.06711056, 0.00583715)))) - 0.5;
}

void main() {
    vec3 radiance = texture(ColorTexture, texCoord).rgb;
    radiance = compressHighlights(radiance, luminaExposure.x);
    // Taker already supplies scene radiance for raster-only pixels. RR guide alpha is not coverage.
    vec3 color = linearToSrgb(aces(radiance));
    color = clamp(color + dither(ivec2(gl_FragCoord.xy)) / 255.0, 0.0, 1.0);
    fragColor = vec4(color, 1.0);
}
