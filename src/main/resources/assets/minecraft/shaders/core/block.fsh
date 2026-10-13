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
layout(location = 10) in float luminaVanillaEmission;
layout(location = 11) in float luminaSkyExposure;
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
#ifdef LUMINA_NORMALS
    vec4 texel = texture(Sampler0, materialUv, LuminaRelief.w);
#else
    vec4 texel = texture(Sampler0, materialUv);
#endif
    vec4 color = texel * vertexColor * ColorModulator;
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
    if (LuminaRelief.z > 0.5) {
        LuminaMaterial material = luminaMaterialAt(materialUv);
        luminaWriteTerrainSurface(
            texel, luminaTint * ColorModulator, material, luminaViewPosition, luminaViewNormal, texCoord0, luminaVanillaEmission, luminaSkyExposure
        );
    } else {
        luminaClearTerrainSurface();
    }
    #endif
    #endif
}
