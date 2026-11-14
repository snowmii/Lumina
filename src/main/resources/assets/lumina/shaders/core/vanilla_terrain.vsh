#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:fog.glsl>
#include <minecraft:globals.glsl>
#include <minecraft:projection.glsl>
#include <minecraft:sample_lightmap.glsl>
#include <minecraft:terrainglobals.glsl>
#ifndef MULTIDRAW_TERRAIN
    #include <minecraft:chunksection.glsl>
#endif

layout(location = 0) in vec3 Position;
layout(location = 1) in vec4 Color;
layout(location = 2) in vec2 UV0;
layout(location = 3) in ivec2 UV2;
#ifdef MULTIDRAW_TERRAIN
layout(location = 4) in ivec3 ChunkPosition;
layout(location = 5) in float ChunkVisibility;
#endif

#ifndef OIT_ALPHA_ONLY
uniform sampler2D Sampler2;
#endif

layout(location = 0) out float sphericalVertexDistance;
layout(location = 1) out float cylindricalVertexDistance;
layout(location = 2) out vec4 vertexColor;
layout(location = 3) out vec2 texCoord0;
layout(location = 4) out float chunkVisibility;
#ifdef LUMINA_NORMALS
#include <lumina:normal_unpack.glsl>
layout(location = 8) out vec3 luminaViewPosition;
layout(location = 9) out vec4 luminaTint;
layout(location = 10) out float luminaVanillaEmission;
layout(location = 11) out float luminaSkyExposure;
layout(location = 12) flat out vec3 luminaViewNormal;
layout(location = 13) flat out float luminaThinSheet;
#endif

void main() {
    vec3 pos = Position + (ChunkPosition - CameraBlockPos) + CameraOffset;
#ifdef LUMINA_NORMALS
#endif
    vec4 viewPos = ModelViewMat * vec4(pos, 1.0);
    gl_Position = ProjMat * viewPos;

#ifdef LUMINA_NORMALS
    luminaViewPosition = viewPos.xyz;
    luminaTint = Color;
    luminaVanillaEmission = float(UV2.x & 15) / 15.0;
    luminaThinSheet = float(UV2.y & 1);
    luminaSkyExposure = float((UV2.y >> 4) & 15) / 15.0;
    vec3 worldNormal = luminaUnpackNormal(UV2);
    if (dot(worldNormal, worldNormal) > 0.5) {
        luminaViewNormal = normalize(mat3(ModelViewMat) * worldNormal);
    } else {
        luminaViewNormal = vec3(0.0);
    }
#endif
    sphericalVertexDistance = fog_spherical_distance(pos);
    cylindricalVertexDistance = fog_cylindrical_distance(pos);
    #ifndef OIT_ALPHA_ONLY
    vertexColor = Color * sample_lightmap(Sampler2, ivec2(UV2.x & 0xF0, UV2.y & 0xF0));
    #else
    vertexColor = Color;
    #endif
    texCoord0 = UV0;

    const float chunkFullyVisibleRange = 16.0;
    float dist = length(pos);
    chunkVisibility = mix(1.0, ChunkVisibility, clamp((dist - chunkFullyVisibleRange) / chunkFullyVisibleRange, 0.0, 1.0));
}
