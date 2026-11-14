#ifndef LUMINA_TERRAIN_FRAGMENT_GLSL
#define LUMINA_TERRAIN_FRAGMENT_GLSL

#include <lumina:terrain_surface.glsl>
#include <lumina:raster_sampling.glsl>

void luminaShadeTerrain(
    sampler2D atlas, vec2 uv, vec2 texelSize, bool useRgss,
    vec4 tint, vec3 viewPosition, vec3 viewNormal, float emission, float thinSheet, float skyExposure
) {
    vec4 texel = luminaSampleTerrain(atlas, uv, texelSize, useRgss);
    vec4 color = texel * tint;
#ifdef ALPHA_CUTOUT
    if (color.a < ALPHA_CUTOUT) discard;
#endif
    fragColor = color;
    LuminaMaterial material = luminaMaterialAtFiltered(uv, texelSize, color.rgb);
    luminaWriteTerrainSurface(texel, tint, material, viewPosition, viewNormal, uv, emission, skyExposure, thinSheet);
}

#endif
