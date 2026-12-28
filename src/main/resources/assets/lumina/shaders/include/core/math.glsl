#ifndef LUMINA_CORE_MATH_GLSL
#define LUMINA_CORE_MATH_GLSL

const float PI = 3.14159265359, INV_PI = 1.0 / PI;
const float HALF_MAX = 65504.0, SPECULAR_SKY_DISTANCE = HALF_MAX, RAY_ORIGIN_EPSILON = 0.0001;

uint pcg32(inout uint state) {
    state = state * 747796405u + 2891336453u;
    uint word = ((state >> ((state >> 28u) + 4u)) ^ state) * 277803737u;
    return (word >> 22u) ^ word;
}

uint pcgHash(uint seed) { return pcg32(seed); }
uint pixelSeed(uvec2 p, uint w, uint frame, uint pass) { return pcgHash((p.y * w + p.x) ^ pcgHash(frame ^ pass)); }
float nextFloat(inout uint seed) { return float(pcg32(seed) >> 8u) * (1.0 / 16777216.0); }
float luminance(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
bool finiteVec3(vec3 v) { return !any(isnan(v)) && !any(isinf(v)); }

bool survivesRussianRoulette(bool enabled, inout vec3 tp, inout uint seed) {
    float s = max(max(tp.r, tp.g), tp.b);
    float surv = max(s, 0.05);
    if (!enabled || s >= 1.0) return true;
    if (nextFloat(seed) >= surv) return false;
    tp /= surv;
    return true;
}

vec3 srgbToLinear(vec3 c) {
    return mix(pow((c + 0.055) / 1.055, vec3(2.4)), c / 12.92, lessThanEqual(c, vec3(0.04045)));
}

void orthonormalBasis(vec3 n, out vec3 t, out vec3 b) {
    float s = n.z >= 0.0 ? 1.0 : -1.0, a = -1.0 / (s + n.z), c = n.x * n.y * a;
    t = vec3(1.0 + s * n.x * n.x * a, s * c, -s * n.x);
    b = vec3(c, s + n.y * n.y * a, -n.y);
}

vec3 decodeOctDirection(uint encoded) {
    vec2 xy = unpackSnorm2x16(encoded);
    vec3 d = vec3(xy, 1.0 - abs(xy.x) - abs(xy.y));
    float fold = max(-d.z, 0.0);
    d.xy += mix(vec2(fold), vec2(-fold), greaterThanEqual(xy, vec2(0.0)));
    return normalize(d);
}

uint encodeOctDirection(vec3 d) {
    d /= dot(abs(d), vec3(1.0));
    vec2 folded = (1.0 - abs(d.yx)) * mix(vec2(-1.0), vec2(1.0), greaterThanEqual(d.xy, vec2(0.0)));
    return packSnorm2x16(d.z >= 0.0 ? d.xy : folded);
}

vec3 hitPoint(vec3 origin, vec3 dir, float t) {
    return origin + dir * max(t - RAY_ORIGIN_EPSILON, 0.0);
}

vec3 rayOffset(vec3 normal, vec3 dir) {
    return normal * (dot(dir, normal) >= 0.0 ? RAY_ORIGIN_EPSILON : -RAY_ORIGIN_EPSILON);
}

vec3 offsetRayOrigin(vec3 pos, vec3 normal, vec3 dir) {
    return pos + rayOffset(normal, dir);
}

#endif
