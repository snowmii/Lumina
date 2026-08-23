#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D NormalTexture;

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

void main() {
    vec3 normal = texture(NormalTexture, texCoord).xyz;
    fragColor = vec4(normal * 0.5 + 0.5, 1.0);
}
