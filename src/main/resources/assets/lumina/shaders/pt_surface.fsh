#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D ColorTexture;
uniform sampler2D SkyTexture;
uniform sampler2D DepthTexture;
layout(std140) uniform LuminaExposureSettings {
    vec4 luminaExposure; // x: currentExposure, y: targetExposure, z: sceneLuminance, w: prevLuminance
};

#include <lumina:scene_radiance.glsl>

layout(location = 0) in vec2 texCoord;

layout(location = 0) out vec4 outAlbedo;

void main() {
    vec4 scene = texture(ColorTexture, texCoord);
    vec4 sky = texture(SkyTexture, texCoord);
    float invExposure = 1.0 / (luminaExposure.x > 1.0e-4 ? luminaExposure.x : 1.0);
    vec3 radiance;
    if (sky.a > 0.0) {
        // Raster alpha alone is not visibility: background/post passes may write
        // opaque alpha without geometry. Reverse-Z clear depth still means sky.
        float coverage = texture(DepthTexture, texCoord).r > 0.0 ? clamp(scene.a, 0.0, 1.0) : 0.0;
        vec3 rasterRadiance = (coverage > 1.0e-6
            ? luminaSceneRadiance(scene.rgb / coverage) * coverage
            : luminaSceneRadiance(scene.rgb)) * invExposure; // Additive-only OIT draws have zero coverage.
        radiance = sky.rgb * (1.0 - coverage) + rasterRadiance;
    } else {
        // Dimensions/camera states without the atmospheric sky retain their raster background.
        radiance = luminaSceneRadiance(scene.rgb) * invExposure;
    }
    outAlbedo = vec4(radiance, 1.0);
}
