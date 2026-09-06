#ifndef LUMINA_PRIMARY_DEPTH_GLSL
#define LUMINA_PRIMARY_DEPTH_GLSL

bool luminaPrimaryDepthMatches(float primaryDepth, float sceneDepth) {
    // Reversed-Z: zero is cleared sky. Allow only FP32 rounding, not a different depth layer.
    return primaryDepth > 0.0 && primaryDepth <= 1.0
        && sceneDepth > 0.0 && sceneDepth <= 1.0
        && abs(primaryDepth - sceneDepth) <= max(primaryDepth, sceneDepth) * 1.0e-6;
}

#endif
