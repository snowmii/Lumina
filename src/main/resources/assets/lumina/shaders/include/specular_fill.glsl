#ifndef LUMINA_SPECULAR_FILL_GLSL
#define LUMINA_SPECULAR_FILL_GLSL

const int SPECULAR_FILL_RADIUS = 2;
const int SPECULAR_FILL_WIDTH = 2 * SPECULAR_FILL_RADIUS + 1;
const int SPECULAR_FILL_TAPS = SPECULAR_FILL_WIDTH * SPECULAR_FILL_WIDTH;
const int SPECULAR_FILL_CENTER = SPECULAR_FILL_TAPS / 2;
const float SPECULAR_FILL_DEPTH_TOLERANCE = 0.025;

const ivec2 SPECULAR_FILL_OFFSETS[SPECULAR_FILL_TAPS - 1] = ivec2[](
    ivec2(-1, 0), ivec2(1, 0), ivec2(0, -1), ivec2(0, 1),
    ivec2(-1, -1), ivec2(1, -1), ivec2(-1, 1), ivec2(1, 1),
    ivec2(-2, 0), ivec2(2, 0), ivec2(0, -2), ivec2(0, 2),
    ivec2(-2, -1), ivec2(2, -1), ivec2(-2, 1), ivec2(2, 1),
    ivec2(-1, -2), ivec2(1, -2), ivec2(-1, 2), ivec2(1, 2),
    ivec2(-2, -2), ivec2(2, -2), ivec2(-2, 2), ivec2(2, 2)
);

bool luminaSpecularFillTap(float length, float depth, float centerDepth) {
    return length > 0.0
        && abs(depth - centerDepth) <= (abs(depth + centerDepth) + 1.0e-5) * SPECULAR_FILL_DEPTH_TOLERANCE;
}

#endif
