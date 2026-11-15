#version 330
#extension GL_ARB_separate_shader_objects : require

#include <sodium:globals.glsl>
#include <minecraft:texture_sampling.glsl>

uniform sampler2D u_BlockTex;
layout(location = 0) in vec2 texCoord0;
layout(location = 8) in vec3 luminaViewPosition;
layout(location = 9) in vec4 luminaTint;
layout(location = 10) in float luminaVanillaEmission;
layout(location = 11) in float luminaSkyExposure;
layout(location = 13) flat in float luminaThinSheet;

#define LUMINA_NO_RGSS
#define UseRgss 0
#define LUMINA_FILTERED_MATERIAL
#include <lumina:material.glsl>

layout(location = 0) out vec4 fragColor;
layout(location = 1) out vec4 luminaNormal;
layout(location = 2) out vec4 luminaPosition;
layout(location = 3) out vec4 luminaSpecularAlbedo;
layout(location = 4) out vec4 luminaPrimaryMaterial;
layout(location = 5) out vec4 luminaPrimaryOptical;
layout(location = 6) out vec4 luminaGeometricNormal;
#include <lumina:terrain_fragment.glsl>

void main() {
    luminaShadeTerrain(u_BlockTex, texCoord0, u_TexelSize, false,
        luminaTint, luminaViewPosition, vec3(0.0), luminaVanillaEmission, luminaThinSheet, luminaSkyExposure
    );
}
