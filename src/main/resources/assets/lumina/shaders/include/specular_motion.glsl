#ifndef LUMINA_SPECULAR_MOTION_GLSL
#define LUMINA_SPECULAR_MOTION_GLSL

const float LUMINA_SPECULAR_SKY = 65504.0;
const float SPECULAR_GUIDE_NONE = 0.0;
const float SPECULAR_GUIDE_HOLE = 1.0;
const float SPECULAR_GUIDE_SAMPLED = 2.0;
const float SPECULAR_GUIDE_MIRROR = 3.0;
const int SPECULAR_GUIDE_HOPS = 4;

vec4 luminaSpecularClip(vec3 eye, vec3 direction, float unfoldedDistance,
    vec3 camera, mat3 viewToWorld, mat4 projection) {
    vec4 point = unfoldedDistance >= LUMINA_SPECULAR_SKY ? vec4(direction, 0.0)
        : vec4(eye + direction * max(unfoldedDistance, 0.0), 1.0);
    return projection * vec4(transpose(viewToWorld) * (point.xyz - camera * point.w), point.w);
}

vec2 luminaSpecularMotion(vec4 clip, mat4 reprojection) {
    vec4 previous = reprojection * clip;
    if (clip.w <= 1.0e-6 || previous.w <= 1.0e-6) return vec2(0.0);
    vec2 motion = previous.xy / previous.w - clip.xy / clip.w;
    return any(isnan(motion)) || any(isinf(motion)) ? vec2(0.0)
        : clamp(motion, vec2(-65504.0), vec2(65504.0));
}

float luminaMeridionalScale(vec3 cameraRay, vec3 refracted, vec3 normal) {
    float ratio = dot(cameraRay, normal) / max(abs(dot(refracted, normal)), 1.0e-4);
    return ratio * ratio;
}

float luminaRefractedMotionDistance(float sagittal, float meridional, vec3 cameraRay, vec3 normal, vec3 delta) {
    vec3 meridian = normal - cameraRay * dot(normal, cameraRay);
    vec3 lateral = delta - cameraRay * dot(delta, cameraRay);
    float parallel = dot(delta, meridian);
    float weight = clamp(parallel * parallel / max(dot(meridian, meridian) * dot(lateral, lateral), 1.0e-16), 0.0, 1.0);
    return sagittal / mix(1.0, sagittal / max(meridional, 1.0e-4), weight);
}

#endif
