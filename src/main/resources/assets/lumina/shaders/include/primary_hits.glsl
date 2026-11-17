layout(std430, set = 0, binding = 28) restrict buffer PrimaryHits { uint primaryHits[]; };
const uint PRIMARY_HIT_WORDS = 5u;
const uint PRIMARY_HIT_MISS = 0xFFFFFFFFu;
const uint PRIMARY_HIT_RETRACE = 0xFFFFFFFEu;

uint primaryHitBase(ivec2 pixel, ivec2 size) {
    return (uint(pixel.y) * uint(size.x) + uint(pixel.x)) * PRIMARY_HIT_WORDS;
}

vec3 luminaCameraRayDirection(vec2 uv) {
    vec2 ndc = uv * 2.0 - 1.0;
    vec4 viewPoint = inverseProjection * vec4(ndc, 1.0, 1.0);
    return normalize(mat3(viewToWorld) * (viewPoint.xyz - viewEyeOffset.xyz * viewPoint.w));
}
