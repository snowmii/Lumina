#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:fog.glsl>
#include <minecraft:globals.glsl>
#include <minecraft:texture_sampling.glsl>
#include <minecraft:oit.glsl>
#include <minecraft:terrainglobals.glsl>
#ifndef MULTIDRAW_TERRAIN
    #include <minecraft:chunksection.glsl>
#endif

uniform sampler2D Sampler0;

layout(location = 0) in float sphericalVertexDistance;
layout(location = 1) in float cylindricalVertexDistance;
layout(location = 2) in vec4 vertexColor;
layout(location = 3) in vec2 texCoord0;
layout(location = 4) in float chunkVisibility;
#ifdef LUMINA_NORMALS
#define LUMINA_FILTERED_MATERIAL
#include <lumina:material.glsl>
layout(location = 8) in vec3 luminaViewPosition;
layout(location = 9) in vec4 luminaTint;
layout(location = 10) in float luminaVanillaEmission;
layout(location = 12) flat in vec3 luminaViewNormal;
#endif

#ifndef OIT_ALPHA_ONLY
layout(location = 0) out vec4 fragColor;
#ifdef LUMINA_NORMALS
layout(location = 1) out vec4 luminaNormal;
layout(location = 2) out vec4 luminaPosition;
layout(location = 3) out vec4 luminaSpecularAlbedo;
layout(location = 4) out vec4 luminaPrimaryMaterial;
layout(location = 5) out vec4 luminaPrimaryOptical;
layout(location = 6) out vec4 luminaGeometricNormal;
#include <lumina:terrain_surface.glsl>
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
    vec2 materialUv = texCoord0;
#if defined(LUMINA_NORMALS) && !defined(LUMINA_TRANSLUCENT_LAYER) && !defined(OIT_ALPHA_ONLY)
    materialUv = luminaRasterParallaxUv(Sampler0, texCoord0, luminaViewPosition);
#endif
    vec2 texelSize = 1.0 / TextureSize;
    vec4 texel = UseRgss == 1
        ? sampleRGSS(Sampler0, materialUv, texelSize)
        : sampleNearest(Sampler0, materialUv, texelSize);
    vec4 color = texel * vertexColor;
    #ifndef OIT_ALPHA_ONLY
    color = mix(FogColor * vec4(1, 1, 1, color.a), color, chunkVisibility);
    #endif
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
    LuminaMaterial material = luminaMaterialAtFiltered(materialUv, texelSize);
    luminaWriteTerrainSurface(texel, luminaTint, material, luminaViewPosition, luminaViewNormal, texCoord0, luminaVanillaEmission);
    #endif
    #endif
}
