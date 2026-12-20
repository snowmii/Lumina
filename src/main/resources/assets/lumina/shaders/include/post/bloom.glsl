#ifndef LUMINA_POST_BLOOM_GLSL
#define LUMINA_POST_BLOOM_GLSL

vec3 bloomUpsample(sampler2D coarser, vec2 uv) {
    vec2 halfTexel = 0.5 / vec2(textureSize(coarser, 0));
    return 0.25 * (
        textureLod(coarser, uv + vec2(-halfTexel.x, -halfTexel.y), 0.0).rgb +
        textureLod(coarser, uv + vec2( halfTexel.x, -halfTexel.y), 0.0).rgb +
        textureLod(coarser, uv + vec2(-halfTexel.x,  halfTexel.y), 0.0).rgb +
        textureLod(coarser, uv + vec2( halfTexel.x,  halfTexel.y), 0.0).rgb
    );
}

#endif
