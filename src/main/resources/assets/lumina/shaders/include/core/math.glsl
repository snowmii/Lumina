#ifndef LUMINA_CORE_MATH_GLSL
#define LUMINA_CORE_MATH_GLSL

const float PI = 3.14159265359;
const float INV_PI = 1.0 / PI;
// Largest finite half float; guides store it as the distance of a specular path that reached the sky.
const float HALF_MAX = 65504.0;
const float SPECULAR_SKY_DISTANCE = HALF_MAX;
// Offset used to push ray origins off surfaces.
const float RAY_ORIGIN_EPSILON = 0.0001;

// PCG random number generator and per-pixel seeding; nextFloat yields 24-bit uniform floats in [0,1).
uint pcg32(inout uint state) {
    state = state * 747796405u + 2891336453u;
    uint word = ((state >> ((state >> 28u) + 4u)) ^ state) * 277803737u;
    return (word >> 22u) ^ word;
}

uint pcgHash(uint seed) {
    return pcg32(seed);
}

uint pixelSeed(uvec2 pixel, uint rowWidth, uint frame, uint pass) {
    return pcgHash((pixel.y * rowWidth + pixel.x) ^ pcgHash(frame ^ pass));
}

float nextFloat(inout uint seed) {
    return float(pcg32(seed) >> 8u) * (1.0 / 16777216.0);
}

// Rec.709 luminance.
float luminance(vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

// Standard sRGB electro-optical transfer function.
vec3 srgbToLinear(vec3 c) {
    bvec3 cutoff = lessThanEqual(c, vec3(0.04045));
    return mix(pow((c + 0.055) / 1.055, vec3(2.4)), c / 12.92, cutoff);
}

bool finiteVec3(vec3 v) {
    return !any(isnan(v)) && !any(isinf(v));
}

// Branchless orthonormal basis from a unit normal (Duff et al.).
void orthonormalBasis(vec3 n, out vec3 t, out vec3 b) {
    float s = n.z >= 0.0 ? 1.0 : -1.0;
    float a = -1.0 / (s + n.z);
    float c = n.x * n.y * a;
    t = vec3(1.0 + s * n.x * n.x * a, s * c, -s * n.x);
    b = vec3(c, s + n.y * n.y * a, -n.y);
}

// Octahedral unit-vector encoding in snorm16x2 (decode and encode).
vec3 decodeOctDirection(uint encoded) {
    vec2 xy = unpackSnorm2x16(encoded);
    vec3 d = vec3(xy, 1.0 - abs(xy.x) - abs(xy.y));
    float fold = max(-d.z, 0.0);
    d.xy += mix(vec2(fold), vec2(-fold), greaterThanEqual(xy, vec2(0.0)));
    return normalize(d);
}

uint encodeOctDirection(vec3 d) {
    d /= abs(d.x) + abs(d.y) + abs(d.z);
    vec2 folded = (1.0 - abs(d.yx)) * mix(vec2(-1.0), vec2(1.0), greaterThanEqual(d.xy, vec2(0.0)));
    return packSnorm2x16(d.z >= 0.0 ? d.xy : folded);
}

// Offset along the normal toward the ray side; grazing rays get a larger offset (clamped by 1/0.1).
vec3 offsetRayOrigin(vec3 surfacePos, vec3 worldNormal, vec3 direction) {
    float nd = dot(direction, worldNormal);
    float side = nd >= 0.0 ? 1.0 : -1.0;
    float scale = RAY_ORIGIN_EPSILON / max(abs(nd), 0.1);
    return surfacePos + worldNormal * side * scale;
}

#endif
