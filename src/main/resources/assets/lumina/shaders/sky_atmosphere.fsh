#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:dynamictransforms.glsl>
#include <minecraft:projection.glsl>
#include <minecraft:fog.glsl>
#include <lumina:atmosphere.glsl>

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

void main() {
    // screenquad emits clip XY = texCoord * 2 - 1; ProjMat already contains
    // the backend's Y convention. The view ray at z = -1 keeps the jitter terms [2][0] / [2][1].
    vec2 ndc = texCoord * 2.0 - 1.0;
    vec3 viewRay = vec3((ndc.x + ProjMat[2][0]) / ProjMat[0][0], (ndc.y + ProjMat[2][1]) / ProjMat[1][1], -1.0);

    // Transform view ray to world space using camera view rotation.
    // ModelViewMat is the camera view rotation; its transpose is its inverse.
    vec3 worldDir = normalize(transpose(mat3(ModelViewMat)) * viewRay);

    // Extract celestial parameters passed via TextureMat in DynamicTransforms:
    // TextureMat[0] = vec4(sunDir.x, sunDir.y, sunDir.z, sunIntensity)
    // TextureMat[1] = vec4(moonDir.x, moonDir.y, moonDir.z, moonIntensity)
    // TextureMat[2] = vec4(diskRadius, 0.0, 0.0, 0.0)
    vec3 sunDir = TextureMat[0].xyz;
    float sunIntensity = TextureMat[0].w;
    vec3 moonDir = TextureMat[1].xyz;
    float moonIntensity = TextureMat[1].w;
    float diskRadius = TextureMat[2].x;

    // Fallback if uninitialized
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

    // The sun disk exceeds half-float range; +Inf would poison the sky texture, DLSS and exposure.
    fragColor = vec4(clamp(skyRadiance, vec3(0.0), vec3(65504.0)), 1.0);
}
