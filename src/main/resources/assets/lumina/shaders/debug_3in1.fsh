#version 330
#extension GL_ARB_separate_shader_objects : require

layout(std140) uniform Projection {
    mat4 ProjMat;
};

uniform sampler2D AlbedoTexture;
uniform sampler2D DepthTexture;
uniform sampler2D NormalTexture;

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

vec3 positionAt(vec2 uv) {
    float depth = texture(DepthTexture, uv).r;
    vec4 view = inverse(ProjMat) * vec4(uv * 2.0 - 1.0, depth, 1.0);
    return view.xyz / view.w;
}

void main() {
    float rawDepth = texture(DepthTexture, texCoord).r;

    if (rawDepth == 0.0) {
        fragColor = vec4(0.5, 0.5, 0.5, 1.0);
        return;
    }

    vec3 normal = texture(NormalTexture, texCoord).xyz;
    vec3 normalVis = normal * 0.5 + 0.5;

    vec3 albedo = texture(AlbedoTexture, texCoord).rgb;

    vec3 pos = positionAt(texCoord);
    float viewDepth = -pos.z;

    // Near = bright, far = dark
    float depthVis = 1.0 - clamp(viewDepth / 512.0, 0.0, 1.0);
    float brightness = mix(0.25, 1.0, depthVis);

    // Since your current albedo is basically copied screen color,
    // these two may look almost the same for now.

    // Normal gives hue, depth gives brightness, surface gives slight tint
    vec3 combined = albedo * normalVis * brightness;

    fragColor = vec4(combined, 1.0);
}