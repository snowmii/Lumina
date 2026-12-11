#ifndef LUMINA_REWRITE_RELIEF_MARCH_GLSL
#define LUMINA_REWRITE_RELIEF_MARCH_GLSL

// Relief (parallax/heightfield) marching over material-atlas depth maps. Depth is stored in the blue channel
// as 1 - depth; ray z runs 0 (lid) to 1 (full depth), xy in texel units.
const uint RELIEF_MODE_NONE = 0u;
const uint RELIEF_MODE_SMOOTH = 2u;

// Edges flagged open let the ray leave the sprite instead of wrapping.
const uint RELIEF_OPEN_NEG_U = 1u;
const uint RELIEF_OPEN_POS_U = 2u;
const uint RELIEF_OPEN_NEG_V = 4u;
const uint RELIEF_OPEN_POS_V = 8u;

// Which surface was hit; selects the shading normal.
const uint RELIEF_WALL_TOP = 0u;
const uint RELIEF_WALL_NEG_U = 1u;
const uint RELIEF_WALL_POS_U = 2u;
const uint RELIEF_WALL_NEG_V = 3u;
const uint RELIEF_WALL_POS_V = 4u;
const uint RELIEF_WALL_SMOOTH = 5u;

const int RELIEF_MAX_STEPS = 64;

// Hit flag, budget exhaustion, wall type, distance along the march and hit texel position.
struct ReliefHit {
    bool hit;
    bool budget;
    uint wallCode;
    float dt;
    vec2 texel;
};

// Fades relief out as its on-screen displacement (depth / footprint, in pixels) drops from 2 to 1.
float reliefEffectiveDepth(float maxDepth, float footprint) {
    float dispPx = maxDepth / max(footprint, 1.0e-6);
    return maxDepth * smoothstep(1.0, 2.0, dispPx);
}

// Mip whose texels roughly match the ray footprint projected on the surface, limited by sprite alignment
// so mips never straddle neighbouring sprites.
int reliefMipLevel(ivec2 matOrigin, ivec2 spriteSize, float footprint, float nDotIn, int maxAtlasMip) {
    int align = findLSB(matOrigin.x | matOrigin.y | spriteSize.x | spriteSize.y);
    int maxMip = clamp(min(maxAtlasMip, align), 0, 14);
    float projTexels = footprint * float(max(spriteSize.x, spriteSize.y)) / max(nDotIn, 1.0e-3);
    return clamp(int(floor(log2(max(projTexels, 1.0)))), 0, maxMip);
}

// Maps a texel index into the sprite: open edges clamp, closed edges wrap (tiling).
int reliefWrapOrClamp(int idx, int size, uint openEdges, uint negBit, uint posBit) {
    if (idx < 0) {
        if ((openEdges & negBit) != 0u) return 0;
        int m = idx % size;
        return m < 0 ? m + size : m;
    }
    if (idx >= size) {
        if ((openEdges & posBit) != 0u) return size - 1;
        return idx % size;
    }
    return idx;
}

// Continuous-coordinate version of the wrap/clamp rule.
float reliefWrapCoord(float coord, float size, uint openEdges, uint negBit, uint posBit) {
    if (coord < 0.0) return (openEdges & negBit) != 0u ? 0.0 : coord - floor(coord / size) * size;
    if (coord >= size) return (openEdges & posBit) != 0u ? size : coord - floor(coord / size) * size;
    return coord;
}

// Surface depth of a texel in [0,1].
float reliefSurfaceDepth(sampler2DArray atlas, ivec2 mipOrigin, int mipLevel, ivec2 cell) {
    return clamp(1.0 - texelFetch(atlas, ivec3(mipOrigin + cell, 0), mipLevel).b, 0.0, 1.0);
}

// Distance along the ray at which it leaves the sprite through an open edge in the mask (huge if none).
float reliefEdgeExit(vec2 origin, vec2 stepXY, vec2 sizeF, uint edgeMask) {
    float tX = 1.0e30;
    if (stepXY.x < -1.0e-7 && (edgeMask & RELIEF_OPEN_NEG_U) != 0u) {
        tX = -origin.x / stepXY.x;
    } else if (stepXY.x > 1.0e-7 && (edgeMask & RELIEF_OPEN_POS_U) != 0u) {
        tX = (sizeF.x - origin.x) / stepXY.x;
    }
    float tY = 1.0e30;
    if (stepXY.y < -1.0e-7 && (edgeMask & RELIEF_OPEN_NEG_V) != 0u) {
        tY = -origin.y / stepXY.y;
    } else if (stepXY.y > 1.0e-7 && (edgeMask & RELIEF_OPEN_POS_V) != 0u) {
        tY = (sizeF.y - origin.y) / stepXY.y;
    }
    return max(min(tX, tY), 0.0);
}

// Smallest root of A*tau^2 + B*tau + C = 0 in [0, tauMax] (the ray's height above the bilinear patch).
// Uses the numerically stable q-form; falls back to the linear case when A ~ 0, and to tauMax if the
// ray is already below the surface at the segment end.
bool reliefSolveQuadratic(float A, float B, float C, float tauMax, out float tau) {
    if (abs(A) <= 1.0e-8) {
        if (B > 1.0e-8) {
            float r = -C / B;
            if (r >= -1.0e-5 && r <= tauMax + 1.0e-5) {
                tau = clamp(r, 0.0, tauMax);
                return true;
            }
        }
    } else {
        float disc = B * B - 4.0 * A * C;
        if (disc >= 0.0) {
            float sq = sqrt(disc);
            float q = -0.5 * (B + (B >= 0.0 ? sq : -sq));
            float r1 = abs(q) > 1.0e-12 ? (C / q) : 1.0e30;
            float r2 = q / A;
            float best = 1.0e30;
            if (r1 >= -1.0e-5 && r1 <= tauMax + 1.0e-5) best = min(best, r1);
            if (r2 >= -1.0e-5 && r2 <= tauMax + 1.0e-5) best = min(best, r2);
            if (best < 1.0e29) {
                tau = clamp(best, 0.0, tauMax);
                return true;
            }
        }
    }
    if ((A * tauMax + B) * tauMax + C >= 0.0) {
        tau = tauMax;
        return true;
    }
    return false;
}

// Marches a ray through the depth grid cell by cell (2D DDA). Blocky mode tests each texel's column height;
// smooth mode intersects a bilinear surface per cell via a quadratic. Stops at maxDt, a closed-edge exit,
// or after RELIEF_MAX_STEPS (budget).
ReliefHit reliefMarch(
    sampler2DArray atlas,
    ivec2 mipOrigin,
    ivec2 mipSize,
    int mipLevel,
    vec3 origin,
    vec3 stepDir,
    uint openEdges,
    bool smoothMode,
    float maxDt
) {
    vec2 sizeF = vec2(mipSize);
    ReliefHit res;
    res.hit = false;
    res.budget = false;
    res.wallCode = smoothMode ? RELIEF_WALL_SMOOTH : RELIEF_WALL_TOP;
    res.dt = 0.0;
    res.texel = clamp(origin.xy, vec2(0.0), sizeF);

    // Where the ray exits via open edges versus closed edges decides the stopping distance.
    float tOpenMax = reliefEdgeExit(origin.xy, stepDir.xy, sizeF, openEdges);
    float tClosedMin = reliefEdgeExit(origin.xy, stepDir.xy, sizeF, (~openEdges) & 15u);
    float tStop = tClosedMin < tOpenMax ? maxDt : min(maxDt, tOpenMax);

    // DDA setup: starting cell, step direction, per-cell t increment and t to the first cell boundary.
    // Smooth mode samples at texel centres, so its grid is offset by half a texel.
    vec2 gridOrigin = smoothMode ? (origin.xy - 0.5) : origin.xy;
    ivec2 cell = smoothMode ? ivec2(floor(gridOrigin)) : clamp(ivec2(floor(gridOrigin)), ivec2(0), mipSize - 1);
    ivec2 sDir = ivec2(stepDir.x >= 0.0 ? 1 : -1, stepDir.y >= 0.0 ? 1 : -1);
    vec2 tDelta = vec2(
        abs(stepDir.x) > 1.0e-7 ? abs(1.0 / stepDir.x) : 1.0e30,
        abs(stepDir.y) > 1.0e-7 ? abs(1.0 / stepDir.y) : 1.0e30
    );
    vec2 tNext = vec2(
        stepDir.x > 1.0e-7 ? (float(cell.x + 1) - gridOrigin.x) / stepDir.x
            : (stepDir.x < -1.0e-7 ? (float(cell.x) - gridOrigin.x) / stepDir.x : 1.0e30),
        stepDir.y > 1.0e-7 ? (float(cell.y + 1) - gridOrigin.y) / stepDir.y
            : (stepDir.y < -1.0e-7 ? (float(cell.y) - gridOrigin.y) / stepDir.y : 1.0e30)
    );

    float tCur = 0.0;
    uint lastWall = RELIEF_WALL_TOP;

    for (int i = 0; i < RELIEF_MAX_STEPS; ++i) {
        float tExit = min(tNext.x, tNext.y);
        float tSegEnd = min(tExit, tStop);

        if (!smoothMode) {
            // Blocky: hit if already below the column top, or if the ray descends to it within this cell.
            ivec2 fetchCell = ivec2(
                reliefWrapOrClamp(cell.x, mipSize.x, openEdges, RELIEF_OPEN_NEG_U, RELIEF_OPEN_POS_U),
                reliefWrapOrClamp(cell.y, mipSize.y, openEdges, RELIEF_OPEN_NEG_V, RELIEF_OPEN_POS_V)
            );
            float dCol = reliefSurfaceDepth(atlas, mipOrigin, mipLevel, fetchCell);
            if (origin.z + stepDir.z * tCur >= dCol) {
                bool onLid = (i == 0) || (tCur <= 1.0e-6);
                vec2 p = origin.xy + stepDir.xy * tCur;
                res.hit = true;
                res.dt = tCur;
                res.wallCode = onLid ? RELIEF_WALL_TOP : lastWall;
                res.texel = clamp(vec2(fetchCell) + clamp(p - vec2(cell), vec2(0.0), vec2(1.0)), vec2(0.0), sizeF);
                return res;
            }
            if (stepDir.z > 1.0e-7) {
                float tTop = (dCol - origin.z) / stepDir.z;
                if (tTop <= tSegEnd + 1.0e-6) {
                    float tHit = clamp(tTop, tCur, tSegEnd);
                    vec2 p = origin.xy + stepDir.xy * tHit;
                    res.hit = true;
                    res.dt = tHit;
                    res.wallCode = RELIEF_WALL_TOP;
                    res.texel = clamp(vec2(fetchCell) + clamp(p - vec2(cell), vec2(0.0), vec2(1.0)), vec2(0.0), sizeF);
                    return res;
                }
            }
        } else {
            // Smooth: bilinear patch d(x,y) = d00 + ax*x + ay*y + axy*x*y; solve ray z(tau) = d(x(tau), y(tau)).
            int x0 = reliefWrapOrClamp(cell.x, mipSize.x, openEdges, RELIEF_OPEN_NEG_U, RELIEF_OPEN_POS_U);
            int x1 = reliefWrapOrClamp(cell.x + 1, mipSize.x, openEdges, RELIEF_OPEN_NEG_U, RELIEF_OPEN_POS_U);
            int y0 = reliefWrapOrClamp(cell.y, mipSize.y, openEdges, RELIEF_OPEN_NEG_V, RELIEF_OPEN_POS_V);
            int y1 = reliefWrapOrClamp(cell.y + 1, mipSize.y, openEdges, RELIEF_OPEN_NEG_V, RELIEF_OPEN_POS_V);

            float d00 = reliefSurfaceDepth(atlas, mipOrigin, mipLevel, ivec2(x0, y0));
            float d10 = reliefSurfaceDepth(atlas, mipOrigin, mipLevel, ivec2(x1, y0));
            float d01 = reliefSurfaceDepth(atlas, mipOrigin, mipLevel, ivec2(x0, y1));
            float d11 = reliefSurfaceDepth(atlas, mipOrigin, mipLevel, ivec2(x1, y1));

            vec2 sCur = gridOrigin + stepDir.xy * tCur;
            float fx0 = sCur.x - float(cell.x);
            float fy0 = sCur.y - float(cell.y);
            float z0 = origin.z + stepDir.z * tCur;

            float ax = d10 - d00;
            float ay = d01 - d00;
            float axy = d00 - d10 - d01 + d11;
            float C = z0 - (d00 + ax * fx0 + ay * fy0 + axy * fx0 * fy0);
            float tau = 0.0;
            bool hit = C >= 0.0;
            if (!hit) {
                float B = stepDir.z - (ax * stepDir.x + ay * stepDir.y + axy * (fx0 * stepDir.y + fy0 * stepDir.x));
                float A = -axy * stepDir.x * stepDir.y;
                hit = reliefSolveQuadratic(A, B, C, max(tSegEnd - tCur, 0.0), tau);
            }
            if (hit) {
                float tHit = tCur + tau;
                vec2 rawP = origin.xy + stepDir.xy * tHit;
                res.hit = true;
                res.dt = tHit;
                res.texel = clamp(
                    vec2(
                        reliefWrapCoord(rawP.x, sizeF.x, openEdges, RELIEF_OPEN_NEG_U, RELIEF_OPEN_POS_U),
                        reliefWrapCoord(rawP.y, sizeF.y, openEdges, RELIEF_OPEN_NEG_V, RELIEF_OPEN_POS_V)
                    ),
                    vec2(0.0),
                    sizeF
                );
                return res;
            }
        }

        // Advance to the next cell across whichever boundary is nearer, remembering the wall crossed.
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

// Normal of the bilinear surface at the hit: lid normal tilted by the depth gradient (finite differences,
// scaled to texel units).
vec3 reliefSmoothNormal(
    sampler2DArray atlas,
    ivec2 mipOrigin,
    ivec2 mipSize,
    int mipLevel,
    vec2 hitTexel,
    uint openEdges,
    float depth,
    vec3 tangent,
    vec3 vAxis,
    vec3 lidNormal
) {
    vec2 s = hitTexel - 0.5;
    ivec2 cell = ivec2(floor(s));
    vec2 f = clamp(s - vec2(cell), vec2(0.0), vec2(1.0));

    int x0 = reliefWrapOrClamp(cell.x, mipSize.x, openEdges, RELIEF_OPEN_NEG_U, RELIEF_OPEN_POS_U);
    int x1 = reliefWrapOrClamp(cell.x + 1, mipSize.x, openEdges, RELIEF_OPEN_NEG_U, RELIEF_OPEN_POS_U);
    int y0 = reliefWrapOrClamp(cell.y, mipSize.y, openEdges, RELIEF_OPEN_NEG_V, RELIEF_OPEN_POS_V);
    int y1 = reliefWrapOrClamp(cell.y + 1, mipSize.y, openEdges, RELIEF_OPEN_NEG_V, RELIEF_OPEN_POS_V);

    float d00 = reliefSurfaceDepth(atlas, mipOrigin, mipLevel, ivec2(x0, y0));
    float d10 = reliefSurfaceDepth(atlas, mipOrigin, mipLevel, ivec2(x1, y0));
    float d01 = reliefSurfaceDepth(atlas, mipOrigin, mipLevel, ivec2(x0, y1));
    float d11 = reliefSurfaceDepth(atlas, mipOrigin, mipLevel, ivec2(x1, y1));

    float ddDx = mix(d10 - d00, d11 - d01, f.y);
    float ddDy = mix(d01 - d00, d11 - d10, f.x);
    return normalize(
        lidNormal
        + tangent * (depth * float(mipSize.x) * ddDx)
        + vAxis * (depth * float(mipSize.y) * ddDy)
    );
}

// Blocky mode normal: the wall that was crossed, or the lid for top hits.
vec3 reliefWallNormal(uint wallCode, vec3 tangent, vec3 vAxis, vec3 lidNormal) {
    if (wallCode == RELIEF_WALL_NEG_U) return -tangent;
    if (wallCode == RELIEF_WALL_POS_U) return tangent;
    if (wallCode == RELIEF_WALL_NEG_V) return -vAxis;
    if (wallCode == RELIEF_WALL_POS_V) return vAxis;
    return lidNormal;
}

#endif