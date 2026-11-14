#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:dynamictransforms.glsl>
#include <minecraft:projection.glsl>
#include <minecraft:fog.glsl>
#include <lumina:atmosphere.glsl>

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

void main() {
    vec2 ndc = texCoord * 2.0 - 1.0;
    vec3 viewRay = vec3((ndc.x + ProjMat[2][0]) / ProjMat[0][0], (ndc.y + ProjMat[2][1]) / ProjMat[1][1], -1.0);
    vec3 worldDir = normalize(transpose(mat3(ModelViewMat)) * viewRay);

    vec3 sunDir = TextureMat[0].xyz;
    float sunIntensity = TextureMat[0].w;
    vec3 moonDir = TextureMat[1].xyz;
    float moonIntensity = TextureMat[1].w;
    float diskRadius = TextureMat[2].x;

    if (length(sunDir) < 1.0e-3) {
        sunDir = vec3(0.0, 1.0, 0.0);
        sunIntensity = 1.0;
        moonDir = vec3(0.0, -1.0, 0.0);
        diskRadius = 0.00465;
    }

    vec3 skyRadiance = luminaEvaluateAtmosphere(
        worldDir,
        sunDir,
        sunIntensity,
        moonDir,
        moonIntensity,
        diskRadius
    );

    fragColor = vec4(clamp(skyRadiance, vec3(0.0), vec3(65504.0)), 1.0);
}
