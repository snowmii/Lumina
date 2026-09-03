#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:fog.glsl>
#include <minecraft:dynamictransforms.glsl>
#include <minecraft:projection.glsl>
#include <minecraft:sample_lightmap.glsl>

layout(location = 0) in vec3 Position;
layout(location = 1) in vec4 Color;
layout(location = 2) in vec2 UV0;
layout(location = 3) in ivec2 UV2;

#ifndef OIT_ALPHA_ONLY
uniform sampler2D Sampler2;
#endif

layout(location = 0) out float sphericalVertexDistance;
layout(location = 1) out float cylindricalVertexDistance;
layout(location = 2) out vec4 vertexColor;
layout(location = 3) out vec2 texCoord0;
#ifdef LUMINA_NORMALS
layout(location = 8) out vec3 luminaViewPosition;
layout(location = 9) out vec4 luminaTint;
layout(location = 10) out float luminaVanillaEmission;
layout(location = 11) out float luminaVanillaSkylight;
#endif

void main() {
    vec3 pos = Position + ModelOffset;
    gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);

#ifdef LUMINA_NORMALS
    luminaViewPosition = (ModelViewMat * vec4(pos, 1.0)).xyz;
    luminaTint = Color;
    luminaVanillaEmission = float(UV2.x & 15) / 15.0;
    luminaVanillaSkylight = clamp(float(UV2.y) / 16.0, 0.0, 15.0);
#endif
    sphericalVertexDistance = fog_spherical_distance(pos);
    cylindricalVertexDistance = fog_cylindrical_distance(pos);
    #ifndef OIT_ALPHA_ONLY
    vertexColor = Color * sample_lightmap(Sampler2, ivec2(UV2.x & ~15, UV2.y));
    #else
    vertexColor = Color;
    #endif
    texCoord0 = UV0;
}
