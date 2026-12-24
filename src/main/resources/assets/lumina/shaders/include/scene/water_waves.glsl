#ifndef LUMINA_SCENE_WATER_WAVES_GLSL
#define LUMINA_SCENE_WATER_WAVES_GLSL

#include "core/settings.glsl"

layout(set = 0, binding = 1) uniform sampler2DArray waveSlopes;

const float WAVE_CASCADE_RATIO = 4.0;
const int SECTION_BLOCKS = 16;
const float WATER_FALL_SPEED = 3.2;
const float DAY_SECONDS = 1200.0;

int waveTileLog2() { return (samplingInfo.z >> 16) & 0xFF; }
bool waterWaveNormals() { return waveTileLog2() != 0; }

vec3 waterWaveNormal(vec3 pos, vec3 faceNormal, vec3 viewDir, float footprint) {
    float sinTheta = sqrt(max(1.0 - faceNormal.y * faceNormal.y, 0.0));
    bool sloped = sinTheta > 0.01;
    vec3 vAxis = sloped ? normalize(faceNormal * faceNormal.y - vec3(0.0, 1.0, 0.0)) : vec3(0.0, 0.0, sign(faceNormal.y));
    vec3 uAxis = sloped ? cross(vAxis, faceNormal) : vec3(1.0, 0.0, 0.0);

    int tileBlocks = 1 << waveTileLog2();
    int wrapBlocks = tileBlocks * 2;
    vec3 p = vec3((sceneData.xyz * SECTION_BLOCKS) & (wrapBlocks - 1)) + pos;
    float flowSpeed = WATER_FALL_SPEED * sqrt(sinTheta);
    float vScale = mix(1.0, 0.5, sinTheta);
    float loopsPerDay = round(flowSpeed * vScale * (DAY_SECONDS / float(tileBlocks)));
    float planeV = dot(p, vAxis) * vScale - loopsPerDay * (float(tileBlocks) / DAY_SECONDS) * celestialParams.w;
    vec2 plane = vec2(dot(p, uAxis), planeV);

    ivec3 size = textureSize(waveSlopes, 0);
    float footprintTexels = float(size.x) * footprint / sqrt(max(abs(dot(viewDir, faceNormal)), 1.0e-3));
    float tile = float(tileBlocks);
    vec2 slope = vec2(0.0);
    for (int cascade = 0; cascade < size.z; cascade++) {
        slope += textureLod(waveSlopes, vec3(plane / tile, cascade), log2(max(footprintTexels / tile, 1.0))).xy;
        tile /= WAVE_CASCADE_RATIO;
    }
    return normalize(faceNormal - slope.x * uAxis - (slope.y * vScale) * vAxis);
}

#endif
