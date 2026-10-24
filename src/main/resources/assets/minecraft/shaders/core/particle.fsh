#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:fog.glsl>
#include <minecraft:dynamictransforms.glsl>
#include <minecraft:oit.glsl>

uniform sampler2D Sampler0;

layout(location = 0) in float sphericalVertexDistance;
layout(location = 1) in float cylindricalVertexDistance;
layout(location = 2) in vec2 texCoord0;
layout(location = 3) in vec4 vertexColor;

#ifdef LUMINA_NORMALS
#include <lumina:material.glsl>
layout(location = 8) in vec3 luminaViewPosition;
layout(location = 9) in vec4 luminaTint;
layout(location = 10) in float luminaVanillaEmission;
layout(location = 11) in float luminaSkyExposure;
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
    vec4 texel = texture(Sampler0, texCoord0);
    vec4 color = texel * vertexColor * ColorModulator;

#ifdef LUMINA_TRANSLUCENT_PARTICLE
    if (color.a < 0.01) {
        discard;
    }
#else
    if (color.a < 0.1) {
        discard;
    }
#endif

#ifdef OIT_ALPHA_ONLY
    executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
#else
    fragColor = calculateFinalColor(color);
#ifdef LUMINA_NORMALS
    // Billboards turn with the camera; world up keeps shading view-independent and
    // full two-sided diffuse makes the up/down choice irrelevant. Primary decode keeps it up.
    vec3 normal = normalize(mat3(ModelViewMat) * vec3(0.0, 1.0, 0.0));
    LuminaMaterial material = luminaDefaultMaterial();
    material.transmissionWeight = (luminaVanillaEmission > 0.001) ? 0.0 : 1.0;
    luminaWriteTerrainSurface(
        texel,
        luminaTint * ColorModulator,
        material,
        luminaViewPosition,
        normal,
        texCoord0,
        luminaVanillaEmission,
        luminaSkyExposure
    );
    // Particle marker (>= 3, still a cutout): primary decode honours the particle's transmission
    // and keeps its normal world up instead of facing it to the eye per pixel.
    luminaGeometricNormal.w += 2.0;
    luminaPrimaryOptical.x = -material.transmissionWeight;
    if (color.a < 0.99) {
        luminaPrimaryOptical = vec4(-1.0 - clamp(color.a, 0.01, 0.99), material.specularF0);
    }
#endif
#endif
}
