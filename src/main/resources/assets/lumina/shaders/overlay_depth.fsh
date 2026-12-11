#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D DepthTexture;
layout(std140) uniform LuminaOverlayDepthSettings { vec4 jitterOffset; };
layout(location = 0) in vec2 texCoord;

float sampleDepth(ivec2 p, ivec2 maxCoord) {
    return texelFetch(DepthTexture, clamp(p, ivec2(0), maxCoord), 0).r;
}

void main() {
    ivec2 srcSize = textureSize(DepthTexture, 0);
    vec2 pos = clamp(texCoord + jitterOffset.xy, vec2(0.0), vec2(1.0)) * vec2(srcSize) - 0.5;
    ivec2 b = ivec2(floor(pos)), maxC = srcSize - 1;
    vec2 f = clamp(pos - vec2(b), vec2(0.0), vec2(1.0));
    float d00 = sampleDepth(b, maxC), d10 = sampleDepth(b + ivec2(1, 0), maxC);
    float d01 = sampleDepth(b + ivec2(0, 1), maxC), d11 = sampleDepth(b + ivec2(1, 1), maxC);
    float dx = d10 - d00, dy = d01 - d00;
    float errX = max(abs((d00 - sampleDepth(b - ivec2(1, 0), maxC)) - dx), abs((sampleDepth(b + ivec2(2, 0), maxC) - d10) - dx));
    float errY = max(abs((d00 - sampleDepth(b - ivec2(0, 1), maxC)) - dy), abs((sampleDepth(b + ivec2(0, 2), maxC) - d01) - dy));
    float eps = max(max(max(d00, d10), max(d01, d11)) * 1.0e-3, 1.0e-6);
    bool planar = min(min(d00, d10), min(d01, d11)) > 0.0 && max(max(errX, errY), abs((d00 + d11) - (d10 + d01))) <= eps;
    gl_FragDepth = planar ? mix(mix(d00, d10, f.x), mix(d01, d11, f.x), f.y) : sampleDepth(ivec2(round(pos)), maxC);
}
