#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D DepthTexture;
layout(std140) uniform LuminaOverlayDepthSettings {
    vec4 jitterOffset;
};

layout(location = 0) in vec2 texCoord;

void main() {
    ivec2 srcSize = textureSize(DepthTexture, 0);
    vec2 samplePos = clamp(texCoord + jitterOffset.xy, vec2(0.0), vec2(1.0)) * vec2(srcSize) - 0.5;
    ivec2 base = ivec2(floor(samplePos));
    vec2 frac = clamp(samplePos - vec2(base), vec2(0.0), vec2(1.0));
    ivec2 maxCoord = srcSize - 1;
    ivec2 p00 = clamp(base, ivec2(0), maxCoord);
    ivec2 p10 = clamp(base + ivec2(1, 0), ivec2(0), maxCoord);
    ivec2 p01 = clamp(base + ivec2(0, 1), ivec2(0), maxCoord);
    ivec2 p11 = clamp(base + ivec2(1, 1), ivec2(0), maxCoord);

    float d00 = texelFetch(DepthTexture, p00, 0).r;
    float d10 = texelFetch(DepthTexture, p10, 0).r;
    float d01 = texelFetch(DepthTexture, p01, 0).r;
    float d11 = texelFetch(DepthTexture, p11, 0).r;

    float dL = texelFetch(DepthTexture, clamp(p00 - ivec2(1, 0), ivec2(0), maxCoord), 0).r;
    float dR = texelFetch(DepthTexture, clamp(p10 + ivec2(1, 0), ivec2(0), maxCoord), 0).r;
    float dU = texelFetch(DepthTexture, clamp(p00 - ivec2(0, 1), ivec2(0), maxCoord), 0).r;
    float dD = texelFetch(DepthTexture, clamp(p01 + ivec2(0, 1), ivec2(0), maxCoord), 0).r;

    float dx = d10 - d00;
    float dy = d01 - d00;
    float maxD = max(max(d00, d10), max(d01, d11));
    float eps = max(maxD * 1.0e-3, 1.0e-6);
    float errX = max(abs((d00 - dL) - dx), abs((dR - d10) - dx));
    float errY = max(abs((d00 - dU) - dy), abs((dD - d01) - dy));
    float twist = abs((d00 + d11) - (d10 + d01));
    bool planar = d00 > 0.0 && d10 > 0.0 && d01 > 0.0 && d11 > 0.0
        && max(max(errX, errY), twist) <= eps;

    float bilinear = mix(mix(d00, d10, frac.x), mix(d01, d11, frac.x), frac.y);
    float nearest = texelFetch(DepthTexture, clamp(ivec2(round(samplePos)), ivec2(0), maxCoord), 0).r;
    gl_FragDepth = planar ? bilinear : nearest;
}
