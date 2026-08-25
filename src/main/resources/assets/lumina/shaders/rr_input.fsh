#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D ColorTexture;
uniform sampler2D SceneTexture;
uniform sampler2D DiffuseTexture;
uniform sampler2D SpecularTexture;

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

void main() {
    vec3 noisy = max(texture(ColorTexture, texCoord).rgb, vec3(0.0));
    vec3 scene = max(texture(SceneTexture, texCoord).rgb, vec3(0.0));
    vec3 material = max(texture(DiffuseTexture, texCoord).rgb, texture(SpecularTexture, texCoord).rgb);
    vec3 color = max(material.r, max(material.g, material.b)) > 0.001
        ? scene * noisy / max(material, vec3(0.02))
        : scene;
    fragColor = vec4(color, 1.0);
}
