#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D ColorTexture;

layout(location = 0) in vec2 texCoord;

layout(location = 0) out vec4 fragColor;

void main() {
    // noisyColor is display-referred albedo with HDR light on top. Full Reinhard
    // maps 1→0.5 and washes sky/midtones gray when RR is off. Keep [0,1], soft-compress peaks.
    vec3 hdr = max(texture(ColorTexture, texCoord).rgb, vec3(0.0));
    float peak = max(hdr.r, max(hdr.g, hdr.b));
    float scale = 1.0 / (1.0 + max(peak - 1.0, 0.0));
    fragColor = vec4(hdr * scale, 1.0);
}
