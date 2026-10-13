#ifndef LUMINA_CHECKERBOARD_GLSL
#define LUMINA_CHECKERBOARD_GLSL

// Same-frame checkerboard: half of the eligible diffuse pixels trace, the resolve pass
// reconstructs the other half from its four traced neighbours. No temporal history.
bool luminaCheckerboardEnabled(int flags) { return (flags & 1) != 0; }
bool luminaCheckerboardActive(ivec2 pixel, int frameIndex) {
    return ((pixel.x + pixel.y + (frameIndex & 1)) & 1) == 0;
}

// Taker output alpha markers consumed by resolve before it publishes opaque output.
const float LUMINA_OUTPUT_NO_SOURCE = 0.0;      // sky / emitter pixel: never a reconstruction source
const float LUMINA_OUTPUT_TRACED = 1.0;         // fully traced indirect radiance
const float LUMINA_OUTPUT_HALF_RES_TAIL = 2.0;  // first hit traced; later bounces reconstructed
const float LUMINA_OUTPUT_CHECKERBOARD = 3.0;   // skipped this frame; reconstruct from neighbours

#endif
