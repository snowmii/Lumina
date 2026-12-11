#ifndef LUMINA_CORE_SETTINGS_GLSL
#define LUMINA_CORE_SETTINGS_GLSL

// Per-frame camera, sun, sampling and reprojection parameters.
layout(set = 0, binding = 0) uniform PathSettings {
    vec4 traceParams;
    mat4 viewToWorld;
    mat4 projection;
    ivec4 sceneData;
    vec4 cameraOffset;
    ivec4 samplingInfo;
    vec4 viewEyeOffset;
    vec4 sunDirection;
    vec4 celestialParams;
    mat4 specularReprojection;
    ivec4 lightParams;
    mat4 inverseProjection;
};

bool russianRouletteEnabled() {
    return (samplingInfo.z & 8) != 0;
}

bool overlayDepthEnabled() {
    return (samplingInfo.z & 32) != 0;
}

// Camera eye in world space (offset plus per-eye shift).
vec3 cameraEye() {
    return cameraOffset.xyz + mat3(viewToWorld) * viewEyeOffset.xyz;
}

// World-space view ray through uv: unproject the far-plane point and subtract the eye offset.
vec3 cameraViewDir(vec2 uv) {
    vec2 ndc = uv * 2.0 - 1.0;
    vec4 vp = inverseProjection * vec4(ndc, 1.0, 1.0);
    return normalize(vp.xyz - viewEyeOffset.xyz * vp.w);
}

// Clip-space depth of a view-space z; 0 behind the camera.
float viewZToClipDepth(float viewZ) {
    float clipZ = projection[2][2] * viewZ + projection[3][2];
    float clipW = projection[2][3] * viewZ + projection[3][3];
    return clipW > 0.0 ? clipZ / clipW : 0.0;
}

bool cameraInWater() {
    return (samplingInfo.z & 16) != 0;
}

// Ray cone spread per unit distance: angular size of one pixel using the tighter axis.
float cameraConeSpread(ivec2 size) {
    return max(
        2.0 / (abs(projection[0][0]) * float(size.x)),
        2.0 / (abs(projection[1][1]) * float(size.y))
    );
}

#endif
