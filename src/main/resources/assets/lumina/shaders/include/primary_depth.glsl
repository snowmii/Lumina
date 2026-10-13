#ifndef LUMINA_PRIMARY_DEPTH_GLSL
#define LUMINA_PRIMARY_DEPTH_GLSL

bool luminaPrimaryDepthMatches(float primaryDepth, float sceneDepth) {
    // Reversed-Z: zero is cleared sky. Allow only FP32 rounding, not a different depth layer.
    return primaryDepth > 0.0 && primaryDepth <= 1.0
        && sceneDepth > 0.0 && sceneDepth <= 1.0
        && abs(primaryDepth - sceneDepth) <= max(primaryDepth, sceneDepth) * 1.0e-6;
}

bool luminaPrimaryDepthMatches(float primaryDepth, float sceneDepth, bool isDielectric) {
    if (isDielectric) {
        // Translucent dielectrics (water, stained glass) do not write depth to sceneDepthTex.
        // In reversed-Z, the dielectric surface is valid if it is at or in front of the background scene.
        return primaryDepth > 0.0 && primaryDepth <= 1.0
            && sceneDepth <= primaryDepth + 1.0e-5;
    }
    return luminaPrimaryDepthMatches(primaryDepth, sceneDepth);
}


#endif
