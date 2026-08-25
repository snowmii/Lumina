#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D ColorTexture;
uniform sampler2D SceneTexture;
uniform sampler2D DiffuseTexture;
uniform sampler2D SpecularTexture;

layout(location = 0) in vec2 texCoord;

layout(location = 0) out vec4 fragColor;

void main() {
    // noisyColor is display-referred albedo with HDR light on top. Full Reinhard
    // maps 1→0.5 and washes sky/midtones gray when RR is off. Keep [0,1], soft-compress peaks.
    vec3 noisy = max(texture(ColorTexture, texCoord).rgb, vec3(0.0));
    vec3 scene = max(texture(SceneTexture, texCoord).rgb, vec3(0.0));
    vec3 material = max(texture(DiffuseTexture, texCoord).rgb, texture(SpecularTexture, texCoord).rgb);
    // Keep Minecraft's translucent composition and filtered base color while replacing its lighting.
    vec3 hdr = max(material.r, max(material.g, material.b)) > 0.001
        ? scene * noisy / max(material, vec3(0.02))
        : scene;
    float peak = max(hdr.r, max(hdr.g, hdr.b));
    float scale = 1.0 / (1.0 + max(peak - 1.0, 0.0));
    fragColor = vec4(hdr * scale, 1.0);
}
