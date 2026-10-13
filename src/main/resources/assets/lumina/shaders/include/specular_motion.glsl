#ifndef LUMINA_SPECULAR_MOTION_GLSL
#define LUMINA_SPECULAR_MOTION_GLSL

// Unfold a specular segment onto the viewing ray. This is the virtual position
// behind the reflecting plane, including the sampled microfacet plane for GGX.
// Environment hits are directions (w=0), so camera translation cannot move infinity.
vec4 luminaSpecularVirtualPoint(vec3 surface, vec3 eye, float hitDistance) {
    vec3 direction = normalize(surface - eye);
    return hitDistance >= 65504.0 ? vec4(direction, 0.0)
        : vec4(surface + direction * max(hitDistance, 0.0), 1.0);
}

vec4 luminaSpecularClip(vec3 surface, vec3 eye, float hitDistance,
    vec3 camera, mat3 viewToWorld, mat4 projection) {
    vec4 point = luminaSpecularVirtualPoint(surface, eye, hitDistance);
    return projection * vec4(transpose(viewToWorld) * (point.xyz - camera * point.w), point.w);
}

// Match mc-dlss's main motion field: previous minus current, in NDC units.
// The shared reprojection already removes jitter and becomes identity on reset.
vec2 luminaSpecularMotion(vec4 clip, mat4 reprojection) {
    vec4 previous = reprojection * clip;
    if (clip.w <= 1.0e-6 || previous.w <= 1.0e-6) return vec2(0.0);
    vec2 motion = previous.xy / previous.w - clip.xy / clip.w;
    return any(isnan(motion)) || any(isinf(motion)) ? vec2(0.0)
        : clamp(motion, vec2(-65504.0), vec2(65504.0));
}

#endif
