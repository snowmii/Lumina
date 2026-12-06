layout (std430, set = 0, binding = 28) buffer PrimaryHits { uint primaryHits[]; };
layout (std430, set = 0, binding = 28) buffer PrimaryHitsFloat { float primaryHitsFloat[]; };

vec3 luminaCameraRayDirection(vec2 uv) {
    vec2 ndc = uv * 2.0 - 1.0;
    vec4 viewPoint = inverseProjection * vec4(ndc, 1.0, 1.0);
    return normalize(mat3(viewToWorld) * (viewPoint.xyz - viewEyeOffset.xyz * viewPoint.w));
}
