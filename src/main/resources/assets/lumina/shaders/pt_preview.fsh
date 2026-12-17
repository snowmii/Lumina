#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D ColorTexture;
layout(std140) uniform LuminaExposureSettings { vec4 luminaExposure; ivec4 luminaTonemapParams; };
#include <lumina:post/tonemap.glsl>

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

void main() {
    fragColor = vec4(
        displayColor(texture(ColorTexture, texCoord).rgb, luminaExposure.x, luminaTonemapParams.x, ivec2(gl_FragCoord.xy), luminaExposure.y),
        1.0
    );
}
