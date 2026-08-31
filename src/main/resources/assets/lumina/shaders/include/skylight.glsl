#ifndef LUMINA_SKYLIGHT_GLSL
#define LUMINA_SKYLIGHT_GLSL

const vec3 LUMINA_SUN_COLOR = vec3(1.0, 0.95, 0.84);

vec3 luminaBrightestSkylight(float sunIntensity) {
    return LUMINA_SUN_COLOR * max(sunIntensity, 0.0) * 0.1;
}

/** Sun-derived skylight: ten times weaker than direct sunlight. */
vec3 luminaSkylight(
    vec3 queryDirection,
    vec3 sunDirection,
    float sunIntensity
) {
    vec3 direction = normalize(queryDirection);
    if (direction.y <= 0.0) return vec3(0.0);

    vec3 sun = normalize(sunDirection);
    float cosineFromSun = dot(direction, sun);
    if (cosineFromSun <= 0.0) return vec3(0.0);

    float angleError = acos(clamp(cosineFromSun, 0.0, 1.0));
    float sunAlignment = 1.0 / (1.0 + angleError * angleError);
    return luminaBrightestSkylight(sunIntensity) * sunAlignment;
}

#endif
