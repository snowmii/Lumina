#ifndef LUMINA_TERRAIN_FRAGMENT_GLSL
#define LUMINA_TERRAIN_FRAGMENT_GLSL

#include <lumina:terrain_surface.glsl>

// Renderer adapters supply only atlas, UV footprint, tint and view geometry.
// Sampling, alpha rejection and surface payloads must stay identical.
void luminaShadeTerrain(
    sampler2D atlas, vec2 uv, vec2 texelSize, bool useRgss,
    vec4 tint, vec3 viewPosition, vec3 viewNormal, float emission, float skyExposure
) {
    vec2 materialUv = uv;
#ifndef LUMINA_TRANSLUCENT_LAYER
    materialUv = luminaRasterParallaxUv(atlas, uv, viewPosition);
#endif
    vec4 texel = useRgss
        ? sampleRGSS(atlas, materialUv, texelSize)
        : sampleNearest(atlas, materialUv, texelSize);
    vec4 color = texel * tint;
#ifdef ALPHA_CUTOUT
    if (color.a < ALPHA_CUTOUT) discard;
#endif
    // GI supplies lighting. Do not bake lightmap/fog into the preserved color.
    fragColor = color;
    LuminaMaterial material = luminaMaterialAtFiltered(materialUv, texelSize);
    luminaWriteTerrainSurface(texel, tint, material, viewPosition, viewNormal, uv, emission, skyExposure);
}

#endif
