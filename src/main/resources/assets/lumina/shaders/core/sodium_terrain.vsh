#version 330
#extension GL_ARB_separate_shader_objects : require

#include <sodium:globals.glsl>
#include <sodium:chunk_vertex.glsl>

// Keep Sodium's region push constants and compact attributes for batched draws.
#ifdef VULKAN
layout(push_constant) uniform PC {
    vec3 u_RegionOffset;
    int u_CurrentTime;
    uint u_RegionID;
};
#else
uniform vec3 u_RegionOffset;
uniform int u_CurrentTime;
uniform uint u_RegionID;
#endif

layout(location = 0) out vec2 texCoord0;
layout(location = 8) out vec3 luminaViewPosition;
layout(location = 9) out vec4 luminaTint;
layout(location = 10) out float luminaVanillaEmission;
layout(location = 11) out float luminaSkyExposure;
layout(location = 13) flat out float luminaThinSheet;

void main() {
    _vert_init();
    uvec3 relativeSection = (uvec3(_draw_id) >> uvec3(5u, 0u, 2u)) & uvec3(7u, 3u, 7u);
    vec3 position = _vert_position + u_RegionOffset + vec3(relativeSection) * 16.0;
    vec4 viewPosition = u_ModelViewMatrix * vec4(position, 1.0);
    gl_Position = u_ProjectionMatrix * viewPosition;
    luminaViewPosition = viewPosition.xyz;
    luminaTint = _vert_color;
    uint emission = (a_Position.x >> 30u) | ((a_Position.y >> 30u) << 2u);
    luminaVanillaEmission = float(emission) / 15.0;
    luminaThinSheet = float((_material_params >> 7u) & 1u);
    luminaSkyExposure = float((a_LightAndData.y >> 4u) & 15u) / 15.0;
    texCoord0 = _vert_tex_diffuse_coord_bias * u_TexCoordShrink + _vert_tex_diffuse_coord;
}
