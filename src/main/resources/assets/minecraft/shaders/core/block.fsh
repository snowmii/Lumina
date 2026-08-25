#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:fog.glsl>
#include <minecraft:dynamictransforms.glsl>
#include <minecraft:oit.glsl>

uniform sampler2D Sampler0;

layout(location = 0) in float sphericalVertexDistance;
layout(location = 1) in float cylindricalVertexDistance;
layout(location = 2) in vec4 vertexColor;
layout(location = 3) in vec2 texCoord0;
#ifdef LUMINA_NORMALS
#include <lumina:material.glsl>
layout(location = 8) in vec3 luminaViewPosition;
layout(location = 9) in vec4 luminaTint;
#endif

#ifndef OIT_ALPHA_ONLY
layout(location = 0) out vec4 fragColor;
#ifdef LUMINA_NORMALS
layout(location = 1) out vec4 luminaNormal;
layout(location = 2) out vec4 luminaPosition;
layout(location = 3) out vec4 luminaDiffuseAlbedo;
layout(location = 4) out vec4 luminaSpecularAlbedo;
#endif
#endif

vec4 calculateFinalColor(vec4 color) {
    #ifdef OIT_ACCUMULATE
    color = sampleColorForAccumulation(color);
    vec4 fogColor = vec4(FogColor.rgb * color.a, FogColor.a);
    #else
    vec4 fogColor = FogColor;
    #endif

    return apply_fog(color, sphericalVertexDistance, cylindricalVertexDistance, FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, fogColor);
}

void main() {
    vec4 color = texture(Sampler0, texCoord0) * vertexColor * ColorModulator;
    #ifdef ALPHA_CUTOUT
    if (color.a < ALPHA_CUTOUT) {
        discard;
    }
    #endif

    #ifdef OIT_ALPHA_ONLY
    executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
    #else
    fragColor = calculateFinalColor(color);
    #ifdef LUMINA_NORMALS
    LuminaMaterial material = luminaMaterialAt(texCoord0);
    vec3 dpdx = dFdx(luminaViewPosition);
    vec3 dpdy = dFdy(luminaViewPosition);
    vec2 duvdx = dFdx(texCoord0);
    vec2 duvdy = dFdy(texCoord0);
    vec3 geometricNormal = normalize(cross(dpdx, dpdy));
    geometricNormal = gl_FrontFacing ? geometricNormal : -geometricNormal;
    float determinant = duvdx.x * duvdy.y - duvdx.y * duvdy.x;
    float orientation = determinant < 0.0 ? -1.0 : 1.0;
    vec3 tangentRaw = dpdx * duvdy.y - dpdy * duvdx.y;
    vec3 bitangentRaw = -dpdx * duvdy.x + dpdy * duvdx.x;
    vec3 tangent = tangentRaw * inversesqrt(max(dot(tangentRaw, tangentRaw), 1.0e-30)) * orientation;
    vec3 bitangent = -bitangentRaw * inversesqrt(max(dot(bitangentRaw, bitangentRaw), 1.0e-30)) * orientation;
    vec3 normal = normalize(tangent * material.tangentNormal.x + bitangent * material.tangentNormal.y + geometricNormal * material.tangentNormal.z);
    vec3 baseColor = luminaSrgbToLinear((texture(Sampler0, texCoord0) * luminaTint * ColorModulator).rgb);
    luminaNormal = vec4(normal, material.linearRoughness);
    luminaPosition = vec4(luminaViewPosition, 1.0);
    luminaDiffuseAlbedo = vec4(baseColor * material.diffuseWeight, 1.0);
    luminaSpecularAlbedo = vec4(material.specularF0, 1.0);
    #endif
    #endif
}
