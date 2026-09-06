#version 450
#extension GL_ARB_separate_shader_objects : require

layout(location = 0) out vec4 fragColor;
layout(location = 1) out vec4 luminaNormal;
layout(location = 2) out vec4 luminaPosition;
layout(location = 3) out vec4 luminaDiffuseAlbedo;
layout(location = 4) out vec4 luminaSpecularAlbedo;
layout(location = 5) out vec4 luminaPrimaryMaterial;
layout(location = 6) out vec4 luminaPrimaryOptical;
layout(location = 7) out vec4 luminaGeometricNormal;

#include "include/material.glsl"
#include "include/terrain_surface.glsl"

void main() {
    vec4 texel = vec4(0.8, 0.8, 0.8, 1.0);
    vec4 tint = vec4(1.0);
    LuminaMaterial material;
    material.tangentNormal = vec3(0.0, 0.0, 1.0);
    material.ambientOcclusion = 1.0;
    material.specularF0 = vec3(0.04);
    material.linearRoughness = 0.25;
    material.diffuseWeight = 1.0;
    material.emissionStrength = 0.0;
    material.emissionMapped = false;
    material.transmissionWeight = 0.0;
    material.ior = 1.5;

    vec3 viewPosition = vec3(0.0, 0.0, -5.0);
    vec2 uv = vec2(0.5, 0.5);
    luminaWriteTerrainSurface(texel, tint, material, viewPosition, uv, 0.0, 15.0);
    fragColor = texel;
}
