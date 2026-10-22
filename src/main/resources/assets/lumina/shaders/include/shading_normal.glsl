#ifndef LUMINA_SHADING_NORMAL_GLSL
#define LUMINA_SHADING_NORMAL_GLSL

// Normal maps describe a fixed surface: keep authored tilt, reject only normals behind the face.
vec3 luminaAdaptShadingNormal(vec3 normal, vec3 geometricNormal, vec3 outgoing) {
    return dot(normal, geometricNormal) < -1.0e-5 ? geometricNormal : normal;
}

#endif
