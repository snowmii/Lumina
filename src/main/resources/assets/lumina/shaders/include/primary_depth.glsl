#ifndef LUMINA_PRIMARY_DEPTH_GLSL
#define LUMINA_PRIMARY_DEPTH_GLSL

bool luminaPrimaryDepthMatches(float primaryDepth, float sceneDepth) {
    return primaryDepth > 0.0 && primaryDepth <= 1.0
        && sceneDepth > 0.0 && sceneDepth <= 1.0
        && abs(primaryDepth - sceneDepth) <= max(primaryDepth, sceneDepth) * 1.0e-6;
}

bool luminaPrimaryDepthMatches(float primaryDepth, float sceneDepth, bool isDielectric) {
    if (isDielectric) {
        return primaryDepth > 0.0 && primaryDepth <= 1.0
            && sceneDepth <= primaryDepth + 1.0e-5;
    }
    return luminaPrimaryDepthMatches(primaryDepth, sceneDepth);
}


#endif
