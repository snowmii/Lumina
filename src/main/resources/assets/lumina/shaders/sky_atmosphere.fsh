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
    // the backend's Y convention. Two points also handle jitter and view bobbing.
    vec2 ndc = texCoord * 2.0 - 1.0;
    mat4 inverseProjection = inverse(ProjMat);
    vec4 nearPoint = inverseProjection * vec4(ndc, 1.0, 1.0);
    vec4 farPoint = inverseProjection * vec4(ndc, 0.5, 1.0);
    vec3 viewRay = farPoint.xyz / farPoint.w - nearPoint.xyz / nearPoint.w;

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

    fragColor = vec4(skyRadiance, 1.0);
}
