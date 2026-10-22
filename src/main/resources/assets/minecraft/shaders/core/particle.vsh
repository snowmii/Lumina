#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:fog.glsl>
#include <minecraft:dynamictransforms.glsl>
#include <minecraft:projection.glsl>
#include <minecraft:sample_lightmap.glsl>

layout(location = 0) in vec3 Position;
layout(location = 1) in vec2 UV0;
layout(location = 2) in vec4 Color;
layout(location = 3) in ivec2 UV2;

uniform sampler2D Sampler2;

layout(location = 0) out float sphericalVertexDistance;
layout(location = 1) out float cylindricalVertexDistance;
layout(location = 2) out vec2 texCoord0;
layout(location = 3) out vec4 vertexColor;

#ifdef LUMINA_NORMALS
layout(location = 8) out vec3 luminaViewPosition;
layout(location = 9) out vec4 luminaTint;
layout(location = 10) out float luminaVanillaEmission;
layout(location = 11) out float luminaSkyExposure;
#endif

void main() {
    vec4 viewPos = ModelViewMat * vec4(Position, 1.0);
    gl_Position = ProjMat * viewPos;

    sphericalVertexDistance = fog_spherical_distance(Position);
    cylindricalVertexDistance = fog_cylindrical_distance(Position);
    texCoord0 = UV0;

#ifdef LUMINA_NORMALS
    luminaViewPosition = viewPos.xyz;
    luminaTint = Color;
    luminaVanillaEmission = float(UV2.x & 15) / 15.0;
    luminaSkyExposure = float((UV2.y >> 4) & 15) / 15.0;
    vertexColor = Color;
#else
    vertexColor = Color * sample_lightmap(Sampler2, UV2);
#endif
}
