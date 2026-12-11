#ifndef LUMINA_SCENE_RELIEF_MARCH_GLSL
#define LUMINA_SCENE_RELIEF_MARCH_GLSL

const uint RELIEF_MODE_NONE = 0u;
const uint RELIEF_MODE_SMOOTH = 2u;
const uint RELIEF_OPEN_NEG_U = 1u;
const uint RELIEF_OPEN_POS_U = 2u;
const uint RELIEF_OPEN_NEG_V = 4u;
const uint RELIEF_OPEN_POS_V = 8u;
const uint RELIEF_WALL_TOP = 0u;
const uint RELIEF_WALL_NEG_U = 1u;
const uint RELIEF_WALL_POS_U = 2u;
const uint RELIEF_WALL_NEG_V = 3u;
const uint RELIEF_WALL_POS_V = 4u;
const uint RELIEF_WALL_SMOOTH = 5u;

struct ReliefHit {
    bool hit;
    bool budget;
    uint wallCode;
    float dt;
    vec2 texel;
};

float reliefEffectiveDepth(float maxDepth, float footprint) {
    return maxDepth * smoothstep(1.0, 2.0, maxDepth / max(footprint, 1.0e-6));
}

int reliefMipLevel(ivec2 matOrigin, ivec2 spriteSize, float footprint, float nDotIn, int maxAtlasMip) {
    int maxMip = clamp(min(maxAtlasMip, findLSB(matOrigin.x | matOrigin.y | spriteSize.x | spriteSize.y)), 0, 14);
    float raw = log2(max(footprint * float(max(spriteSize.x, spriteSize.y)) / max(nDotIn, 1.0e-3), 1.0));
    return clamp(int(floor(raw)), 0, maxMip);
}

int reliefWrapAxis(int idx, int sz, uint open, uint negBit, uint posBit) {
    if (idx < 0) return (open & negBit) != 0u ? 0 : ((idx % sz) + sz) % sz;
    if (idx >= sz) return (open & posBit) != 0u ? sz - 1 : idx % sz;
    return idx;
}

ivec2 reliefWrapCell(ivec2 c, ivec2 sz, uint open) {
    return ivec2(
        reliefWrapAxis(c.x, sz.x, open, RELIEF_OPEN_NEG_U, RELIEF_OPEN_POS_U),
        reliefWrapAxis(c.y, sz.y, open, RELIEF_OPEN_NEG_V, RELIEF_OPEN_POS_V)
    );
}

float reliefDepth(sampler2DArray atlas, ivec2 origin, int mip, ivec2 cell) {
    return clamp(1.0 - texelFetch(atlas, ivec3(origin + cell, 0), mip).b, 0.0, 1.0);
}

vec4 reliefDepth4(sampler2DArray atlas, ivec2 origin, ivec2 sz, int mip, ivec2 cell, uint open) {
    ivec2 c0 = reliefWrapCell(cell, sz, open);
    ivec2 c1 = reliefWrapCell(cell + 1, sz, open);
    return vec4(
        reliefDepth(atlas, origin, mip, c0),
        reliefDepth(atlas, origin, mip, ivec2(c1.x, c0.y)),
        reliefDepth(atlas, origin, mip, ivec2(c0.x, c1.y)),
        reliefDepth(atlas, origin, mip, c1)
    );
}

float reliefEdgeExit(vec2 o, vec2 d, vec2 sz, uint mask) {
    bvec2 activeEdge = bvec2(
        (d.x < -1.0e-7 && (mask & RELIEF_OPEN_NEG_U) != 0u) || (d.x > 1.0e-7 && (mask & RELIEF_OPEN_POS_U) != 0u),
        (d.y < -1.0e-7 && (mask & RELIEF_OPEN_NEG_V) != 0u) || (d.y > 1.0e-7 && (mask & RELIEF_OPEN_POS_V) != 0u)
    );
    vec2 dist = mix(-o, sz - o, greaterThan(d, vec2(0.0)));
    vec2 t = mix(vec2(1.0e30), dist / mix(vec2(1.0), d, activeEdge), activeEdge);
    return max(min(t.x, t.y), 0.0);
}

bool reliefSolveQuadratic(float A, float B, float C, float tauMax, out float tau) {
    float best = 1.0e30;
    if (abs(A) <= 1.0e-8) {
        if (B > 1.0e-8) best = -C / B;
    } else {
        float disc = B * B - 4.0 * A * C;
        if (disc >= 0.0) {
            float q = -0.5 * (B + (B >= 0.0 ? sqrt(disc) : -sqrt(disc)));
            float r1 = abs(q) > 1.0e-12 ? C / q : 1.0e30;
            float r2 = q / A;
            if (r1 >= -1.0e-5 && r1 <= tauMax + 1.0e-5) best = min(best, r1);
            if (r2 >= -1.0e-5 && r2 <= tauMax + 1.0e-5) best = min(best, r2);
        }
    }
    if (best >= -1.0e-5 && best <= tauMax + 1.0e-5) {
        tau = clamp(best, 0.0, tauMax);
        return true;
    }
    if ((A * tauMax + B) * tauMax + C >= 0.0) {
        tau = tauMax;
        return true;
    }
    return false;
}

ReliefHit reliefMarch(
    sampler2DArray atlas, ivec2 mipOrigin, ivec2 mipSize, int mipLevel,
    vec3 origin, vec3 stepDir, uint openEdges, bool smoothMode, float maxDt
) {
    vec2 sizeF = vec2(mipSize);
    ReliefHit res = ReliefHit(false, false, smoothMode ? RELIEF_WALL_SMOOTH : RELIEF_WALL_TOP, 0.0, clamp(origin.xy, vec2(0.0), sizeF));
    float tOpen = reliefEdgeExit(origin.xy, stepDir.xy, sizeF, openEdges);
    float tClosed = reliefEdgeExit(origin.xy, stepDir.xy, sizeF, (~openEdges) & 15u);
    float tStop = tClosed < tOpen ? maxDt : min(maxDt, tOpen);

    vec2 gridOrigin = smoothMode ? origin.xy - 0.5 : origin.xy;
    ivec2 cell = smoothMode ? ivec2(floor(gridOrigin)) : clamp(ivec2(floor(gridOrigin)), ivec2(0), mipSize - 1);
    ivec2 sDir = ivec2(mix(vec2(-1.0), vec2(1.0), greaterThanEqual(stepDir.xy, vec2(0.0))));
    bvec2 moving = greaterThan(abs(stepDir.xy), vec2(1.0e-7));
    vec2 safeStep = mix(vec2(1.0), stepDir.xy, moving);
    vec2 tDelta = mix(vec2(1.0e30), abs(1.0 / safeStep), moving);
    vec2 tNext = mix(vec2(1.0e30), (vec2(cell) + step(0.0, stepDir.xy) - gridOrigin) / safeStep, moving);

    float tCur = 0.0;
    uint lastWall = RELIEF_WALL_TOP;
    for (int i = 0; i < 64; ++i) {
        float tExit = min(tNext.x, tNext.y);
        float tSegEnd = min(tExit, tStop);
        if (!smoothMode) {
            ivec2 fc = reliefWrapCell(cell, mipSize, openEdges);
            float dCol = reliefDepth(atlas, mipOrigin, mipLevel, fc);
            bool below = origin.z + stepDir.z * tCur >= dCol;
            float tTop = stepDir.z > 1.0e-7 ? (dCol - origin.z) / stepDir.z : 1.0e30;
            if (below || tTop <= tSegEnd + 1.0e-6) {
                float tHit = below ? tCur : clamp(tTop, tCur, tSegEnd);
                vec2 cellLocal = clamp(origin.xy + stepDir.xy * tHit - vec2(cell), vec2(0.0), vec2(1.0));
                vec2 texel = clamp(vec2(fc) + cellLocal, vec2(0.0), sizeF);
                uint wall = (below && i > 0 && tCur > 1.0e-6) ? lastWall : RELIEF_WALL_TOP;
                return ReliefHit(true, false, wall, tHit, texel);
            }
        } else {
            vec4 d = reliefDepth4(atlas, mipOrigin, mipSize, mipLevel, cell, openEdges);
            vec2 f = gridOrigin + stepDir.xy * tCur - vec2(cell);
            float ax = d.y - d.x;
            float ay = d.z - d.x;
            float axy = d.x - d.y - d.z + d.w;
            float A = -axy * stepDir.x * stepDir.y;
            float B = stepDir.z - (ax * stepDir.x + ay * stepDir.y + axy * (f.x * stepDir.y + f.y * stepDir.x));
            float C = origin.z + stepDir.z * tCur - (d.x + ax * f.x + ay * f.y + axy * f.x * f.y);
            float tau = 0.0;
            if (C >= 0.0 || reliefSolveQuadratic(A, B, C, max(tSegEnd - tCur, 0.0), tau)) {
                vec2 raw = origin.xy + stepDir.xy * (tCur + tau);
                vec2 w = raw - floor(raw / sizeF) * sizeF;
                if (raw.x < 0.0 && (openEdges & RELIEF_OPEN_NEG_U) != 0u) w.x = 0.0;
                else if (raw.x >= sizeF.x && (openEdges & RELIEF_OPEN_POS_U) != 0u) w.x = sizeF.x;
                if (raw.y < 0.0 && (openEdges & RELIEF_OPEN_NEG_V) != 0u) w.y = 0.0;
                else if (raw.y >= sizeF.y && (openEdges & RELIEF_OPEN_POS_V) != 0u) w.y = sizeF.y;
                return ReliefHit(true, false, RELIEF_WALL_SMOOTH, tCur + tau, clamp(w, vec2(0.0), sizeF));
            }
        }
        if (tStop <= tExit) return res;
        if (tNext.x < tNext.y) {
            tCur = tNext.x;
            tNext.x += tDelta.x;
            cell.x += sDir.x;
            lastWall = sDir.x > 0 ? RELIEF_WALL_NEG_U : RELIEF_WALL_POS_U;
        } else {
            tCur = tNext.y;
            tNext.y += tDelta.y;
            cell.y += sDir.y;
            lastWall = sDir.y > 0 ? RELIEF_WALL_NEG_V : RELIEF_WALL_POS_V;
        }
    }
    res.budget = true;
    return res;
}

vec3 reliefSmoothNormal(
    sampler2DArray atlas, ivec2 mipOrigin, ivec2 mipSize, int mipLevel,
    vec2 hitTexel, uint openEdges, float depth, vec3 tangent, vec3 vAxis, vec3 lidNormal
) {
    vec2 s = hitTexel - 0.5;
    ivec2 cell = ivec2(floor(s));
    vec2 f = clamp(s - vec2(cell), vec2(0.0), vec2(1.0));
    vec4 d = reliefDepth4(atlas, mipOrigin, mipSize, mipLevel, cell, openEdges);
    return normalize(lidNormal
        + tangent * (depth * float(mipSize.x) * mix(d.y - d.x, d.w - d.z, f.y))
        + vAxis * (depth * float(mipSize.y) * mix(d.z - d.x, d.w - d.y, f.x)));
}

vec3 reliefWallNormal(uint w, vec3 tangent, vec3 vAxis, vec3 lidNormal) {
    return w == RELIEF_WALL_NEG_U ? -tangent
        : w == RELIEF_WALL_POS_U ? tangent
        : w == RELIEF_WALL_NEG_V ? -vAxis
        : w == RELIEF_WALL_POS_V ? vAxis
        : lidNormal;
}

#endif
