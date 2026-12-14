#ifndef LUMINA_POST_BLOOM_GLSL
#define LUMINA_POST_BLOOM_GLSL

/** 3x3 tent over the coarser level, one of its texels apart (Jimenez 2014). */
vec3 bloomUpsample(sampler2D coarser, vec2 uv) {
    vec2 texel = 1.0 / vec2(textureSize(coarser, 0));
    vec3 sum = vec3(0.0);
    for (int y = -1; y <= 1; ++y) {
        for (int x = -1; x <= 1; ++x) {
            sum += textureLod(coarser, uv + vec2(x, y) * texel, 0.0).rgb * float((2 - abs(x)) * (2 - abs(y)));
        }
    }
    return sum / 16.0;
}

#endif
