#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D ColorTexture;
uniform sampler2D SceneTexture;
uniform sampler2D DiffuseTexture;
uniform sampler2D SpecularTexture;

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

void main() {
    vec3 radiance = max(texture(ColorTexture, texCoord).rgb, vec3(0.0));
    vec3 scene = max(texture(SceneTexture, texCoord).rgb, vec3(0.0));
    float coverage = max(
        texture(DiffuseTexture, texCoord).a,
        texture(SpecularTexture, texCoord).a
    );
    fragColor = vec4(mix(scene, linearToSrgb(aces(radiance)), coverage), 1.0);
}
