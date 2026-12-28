#ifndef LUMINA_CORE_SETTINGS_GLSL
#define LUMINA_CORE_SETTINGS_GLSL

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
    vec4 cacheParams;
    uvec4 atlasGrid;
    vec4 blockAtlasInfo;
};

const float HORIZON_OFFSET = -0.07;
bool russianRouletteEnabled() { return (samplingInfo.z & 8) != 0; }
bool cameraInWater() { return (samplingInfo.z & 16) != 0; }
bool overlayDepthEnabled() { return (samplingInfo.z & 32) != 0; }
bool irradianceCacheEnabled() { return (samplingInfo.z & 64) != 0; }
const uint DEBUG_VIEW_SHADING_NORMAL = 1u, DEBUG_VIEW_GEOMETRIC_NORMAL = 2u, DEBUG_VIEW_ALBEDO = 3u, DEBUG_VIEW_ROUGHNESS = 4u;
const uint DEBUG_VIEW_WORLD_GRID = 5u;
const uint DEBUG_VIEW_IRRADIANCE_CACHE = 6u;
float cacheTolerance() { return cacheParams.x; }
float cacheZeroRun() { return log(cacheTolerance()) / log(1.0 - cacheTolerance()); }
float globalDiscoveryFloor() { return max(blockAtlasInfo.w, 0.01); }
uint debugView() { return (uint(samplingInfo.z) >> 8u) & 0xFFu; }
vec3 cameraEye() { return cameraOffset.xyz + mat3(viewToWorld) * viewEyeOffset.xyz; }

vec3 cameraViewDir(vec2 uv) {
    vec4 vp = inverseProjection * vec4(uv * 2.0 - 1.0, 1.0, 1.0);
    return normalize(vp.xyz - viewEyeOffset.xyz * vp.w);
}

float viewZToClipDepth(float viewZ) {
    float clipW = projection[2][3] * viewZ + projection[3][3];
    return clipW > 0.0 ? (projection[2][2] * viewZ + projection[3][2]) / clipW : 0.0;
}

float cameraConeSpread(ivec2 size) {
    return max(2.0 / (abs(projection[0][0]) * float(size.x)), 2.0 / (abs(projection[1][1]) * float(size.y)));
}

#endif
