#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D ColorTexture;

layout(location = 0) in vec2 texCoord;

layout(location = 0) out vec4 outAlbedo;

void main() {
    // Stored as RGBA16F for DLSS-RR (linear-ish). Keep alpha so lighting can treat translucents as two-sided.
    outAlbedo = texture(ColorTexture, texCoord);
}
