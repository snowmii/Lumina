// Independent quadrature / exact enumeration checks for the experimental learned-light estimators.
// Run: node src/test/shaders/learned_light_sampling.cjs (no game, native dependencies or captures).
const assert = require('node:assert/strict');
const dot = (a, b) => a.reduce((s, v, i) => s + v * b[i], 0);
const sub = (a, b) => a.map((v, i) => v - b[i]);
const power = (q, p) => q * q / (q * q + p * p);

// Surface depth is a source-vertex decision. The endpoint may already be deeper than the limit.
// Include global-only (-1) lists and the largest valid list offset; encoding preserves beta exactly.
for (const enabled of [false, true]) for (const limit of [0, 1, 2, 3, 15]) {
    for (let vertex = 0; vertex < 18; vertex++) for (const list of [-1, 0, 4096, 0x3fffffff]) {
        const surface = enabled && (limit === 0 || vertex < limit);
        const sourceEntry = surface ? (list < 0 ? -2 : list | 0x40000000) : list;
        const remembered = enabled && (sourceEntry === -2 || (sourceEntry >= 0 && (sourceEntry & 0x40000000) !== 0));
        assert.equal(remembered, surface);
        const decoded = remembered ? (sourceEntry === -2 ? -1 : sourceEntry & ~0x40000000) : sourceEntry;
        assert.equal(decoded, list);
        for (const choice of [1, 0.5]) for (const candidates of [1, 4, 8]) {
            const q = choice * 0.37 * (surface ? 0.73 : 0.19), p = 0.23;
            const integrand = 4.7;
            const nee = integrand * power(q, p);
            const bsdf = integrand * power(p, q);
            assert.ok(Math.abs(nee + bsdf - integrand) < 1e-12);
            assert.ok(candidates >= 1); // RIS changes resampling, not the source proposal's MIS PDF.
        }
    }
}
// Check production wiring rather than letting the independent calculation above hide an off-by-one.
{
    const fs = require('node:fs'), path = require('node:path');
    const shaders = path.join(__dirname, '../../main/resources/assets/lumina/shaders');
    const main = fs.readFileSync(path.join(shaders, 'taker_gi_hw.comp'), 'utf8');
    const lights = fs.readFileSync(path.join(shaders, 'include/learned_lights.glsl'), 'utf8');
    assert.match(main, /luminaLearnedLightNee\(tileListEntry, luminaLightBeta\(\), 0,/);
    assert.match(main, /luminaLearnedLightNee\(cellEntry, luminaLightBeta\(\), path.pathLength \+ 1,/);
    assert.match(main, /neeChoice, path.pathLength \+ 1\)/);
    assert.match(lights, /depth == 0 \|\| vertexDepth < depth/);
    assert.match(lights, /path.lightEntry = entry >= 0 \? entry \| 0x40000000 : -2/);
    assert.match(lights, /luminaLightSelectPdf\(entry, path.lightBeta, light\)/);
}

// The visibility split must be before the whole attribution cell, not the captured model.
// A stale small proposal must still shade a newly enlarged emitter in the same cell.
for (const normal of [[1, 0, 0], [-1, 0, 0], [0, 1, 0], [0, 0, -1], [0.6, 0.8, 0]]) {
    for (const local of [[0.000001, 0.5, 0.5], [0.999999, 0.1, 0.9]]) {
        const hit = local.map((v, i) => v + 0.01 * normal[i]);
        assert.deepEqual(hit.map((v, i) => Math.floor(v - 0.01 * normal[i])), [0, 0, 0]);
        assert.ok(hit.every(v => v > -0.02 && v < 1.02));
    }
}
for (const intersections of [
    [{t: 1, cell: -1, emission: 0}, {t: 3.2, cell: 0, emission: 5}], // blocker
    [{t: 3.02, cell: 0, emission: 5}], // outside stale bounds, inside attribution cell
    [{t: 3.5, cell: 0, emission: 0}, {t: 3.8, cell: 0, emission: 5}], // overlapping dark front face
    [{t: 3.4, cell: 0, emission: 7}], // actual mip/animation emission differs from proposal
    [],
]) {
    const split = 2.97, end = 4.03;
    const shade = hit => hit?.cell === 0 ? hit.emission : 0;
    const nearest = intersections.find(hit => hit.t <= end);
    const blocked = intersections.some(hit => hit.t < split);
    const endpoint = intersections.find(hit => hit.t >= split && hit.t <= end);
    assert.equal(blocked ? 0 : shade(endpoint), shade(nearest));
}

// Textured affine-face proposals: sum overlapping direction preimages, rather than only the
// sampled face's density. Collinear front/back rectangles exercise the hidden-face case.
// Independent area quadrature verifies the solid-angle Jacobian and complementary MIS integral.
for (const candidates of [1, 4, 8]) {
    const shares = [0.35, 0.65], distances = [2, 4];
    const bright = [0, 1, 3, 0];
    const mass = bright.map(v => v / 4);
    const mix = 0.98;
    const steps = 96;
    let integral = 0, nee = 0, bsdf = 0, proposalMass = 0;
    // Both faces subtend the same angular footprint: rear face has 4x area and distance squared.
    for (let ix = 0; ix < steps; ix++) for (let iy = 0; iy < steps; iy++) {
        const u = (ix + 0.5) / steps, v = (iy + 0.5) / steps;
        const bin = (u >= 0.5 ? 1 : 0) + (v >= 0.5 ? 2 : 0);
        const d = [u - 0.5, v - 0.5, distances[0]];
        const r2 = dot(d, d), cosine = distances[0] / Math.sqrt(r2);
        const density = shares.reduce((sum, share, i) => {
            const area = (distances[i] / distances[0]) ** 2;
            const distanceSquared = r2 * area;
            const qArea = mass[bin] / (area / 4);
            return sum + share * qArea * distanceSquared / cosine;
        }, 0);
        const q = mix * density + (1 - mix) * r2 / cosine;
        // Exact matching sampler density from each of the two generating faces, plus box fallback.
        const qAreaMarginal = mix * shares.reduce((sum, share) => sum + share * mass[bin] * 4, 0) + 1 - mix;
        assert.ok(Math.abs(q / (qAreaMarginal * r2 / cosine) - 1) < 1e-12);
        const solidAngle = cosine / r2 / steps ** 2;
        const f = bright[bin] * cosine; // actual first-hit emission, independent of hidden proposals
        const p = 0.2;
        const w = power(q, p);
        proposalMass += q * solidAngle;
        integral += f * solidAngle;
        nee += q * (f * w / q) * solidAngle;
        bsdf += p * (f * (1 - w) / p) * solidAngle;
    }
    assert.ok(Math.abs(proposalMass - 1) < 1e-12);
    assert.ok(Math.abs((nee + bsdf) / integral - 1) < 1e-12);
    // Candidate count does not multiply the proposal in the MIS partition (RIS tests below
    // independently enumerate the resampling expectation for these candidate counts).
    assert.ok(candidates >= 1);
}

// Rectangle integration in area measure versus uniform-area samples expressed in solid angle.
// Also check the directional PDF by an independent ray/plane intersection, including thin/flat bounds.
for (const [lo, hi, x] of [
    [[0, 0, 0], [1, 1, 1], [2, 3, 4]],
    [[0.4375, 0, 0.4375], [0.5625, 0.625, 0.5625], [-2, 1, 3]],
    [[0, 1, 0], [1, 1, 1], [0.5, 2, 0.5]],
    [[0, 1, 0], [1, 1, 1], [0.5, 0, 0.5]],
    [[0, 0, 0], [1, 1, 1], [200, -100, 50]],
    [[0, 0, 0], [1, 1, 1], [0.5, 0.5, 0.5]],
]) {
    const faces = [];
    for (let axis = 0; axis < 3; axis++) {
        const side = x[axis] < lo[axis] ? -1 : x[axis] > hi[axis] ? 1 : 0;
        const a = (axis + 1) % 3, b = (axis + 2) % 3;
        const area = (hi[a] - lo[a]) * (hi[b] - lo[b]);
        if (!side || !area) continue;
        const centre = lo.map((v, i) => (v + hi[i]) / 2);
        centre[axis] = side < 0 ? lo[axis] : hi[axis];
        const d = sub(x, centre);
        faces.push({axis, side, a, b, area, weight: area * side * d[axis] / Math.sqrt(dot(d, d))});
    }
    const total = faces.reduce((s, f) => s + f.weight, 0);
    if (x.every((v, i) => v >= lo[i] && v <= hi[i])) {
        assert.equal(total, 0); // No outward-facing surface proposal from inside the emitter.
        continue;
    }
    let areaIntegral = 0, angularIntegral = 0, mass = 0;
    const receiverNormal = sub(lo.map((v, i) => (v + hi[i]) / 2), x);
    const normalLength = Math.sqrt(dot(receiverNormal, receiverNormal));
    const normal = receiverNormal.map(v => v / normalLength);
    const steps = 64;
    for (const f of faces) {
        const faceProbability = f.weight / total;
        mass += faceProbability;
        for (let i = 0; i < steps; i++) for (let j = 0; j < steps; j++) {
            const point = [...lo];
            point[f.axis] = f.side < 0 ? lo[f.axis] : hi[f.axis];
            point[f.a] += (hi[f.a] - lo[f.a]) * (i + 0.5) / steps;
            point[f.b] += (hi[f.b] - lo[f.b]) * (j + 0.5) / steps;
            const d = sub(point, x), dist2 = dot(d, d), distance = Math.sqrt(dist2);
            const direction = d.map(v => v / distance);
            const emitterCos = -f.side * direction[f.axis];
            const receiverCos = Math.max(dot(normal, direction), 0);
            const qArea = faceProbability / f.area;
            const qOmega = qArea * dist2 / emitterCos;
            areaIntegral += receiverCos * emitterCos / dist2 * f.area / (steps * steps);
            angularIntegral += faceProbability * receiverCos / qOmega / (steps * steps);
            const rayDistance = (point[f.axis] - x[f.axis]) / direction[f.axis];
            const hitPdf = qArea * rayDistance ** 2 / emitterCos;
            assert.ok(Math.abs(hitPdf / qOmega - 1) < 1e-12);
        }
    }
    assert.ok(Math.abs(mass - 1) < 1e-12);
    assert.ok(Math.abs(areaIntegral / angularIntegral - 1) < 1e-12);
}

// Enumerate all candidate sets and analytically average the winner choice (no Monte Carlo tolerance).
// A wrong but positive target, an occluded light and a rejected zero-contribution candidate must still
// give the original MIS-partitioned integral. Candidate count is NOT the MIS light sample count.
const proposal = [0.1, 0.6, 0.3]; // any learned-list/global mixture
const target = [12, 0.2, 0];
const visible = [2, 0, 0];
const bsdfPdf = [0.7, 0.2, 0.4];
for (const count of [1, 4, 8]) for (const neeChoice of [0.5, 1]) for (const bsdfCount of [0, 1, 4]) {
    const w = proposal.map((q, i) => power(neeChoice * q, bsdfCount * bsdfPdf[i]));
    let expectation = 0;
    const visit = (remaining, probability, sum) => {
        if (remaining) {
            for (let i = 0; i < proposal.length; i++) {
                sum[i]++;
                visit(remaining - 1, probability * proposal[i], sum);
                sum[i]--;
            }
            return;
        }
        const weightSum = sum.reduce((s, n, i) => s + n * target[i] / proposal[i], 0);
        if (!weightSum) return;
        for (let i = 0; i < proposal.length; i++) {
            if (!sum[i] || !target[i]) continue;
            const winnerWeight = target[i] / proposal[i];
            const winnerChance = sum[i] * winnerWeight / weightSum;
            const correction = weightSum / (count * winnerWeight);
            expectation += neeChoice * probability * winnerChance * visible[i] * w[i]
                / (neeChoice * proposal[i]) * correction;
        }
    };
    visit(count, 1, [0, 0, 0]);
    const expectedNee = visible.reduce((s, f, i) => s + f * w[i], 0);
    const bsdf = visible.reduce((s, f, i) => s + f * (1 - w[i]), 0);
    assert.ok(Math.abs(expectation - expectedNee) < 1e-10, `${count}: ${expectation} vs ${expectedNee}`);
    assert.ok(Math.abs(expectation + bsdf - 2) < 1e-10);
}
// Brightness regression: complementary PDFs cannot repair different NEE and BSDF integrands.
// Filtering encoded RGB before conversion is darker than averaging actual linear texels (Jensen).
// Include a level-7 torch with 16x area compensation, glowstone, and a proxy-black/actually-bright texel.
const linear = c => c <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4;
for (const [level, boost, texels] of [[7, 16, [0.1, 0.9]], [15, 1, [0.4, 0.8]]]) {
    const scale = level / 15 * boost * 3.5;
    const real = texels.reduce((s, c) => s + linear(c), 0) / texels.length * scale;
    const proxy = linear(texels.reduce((s, c) => s + c, 0) / texels.length) * scale;
    const w = power(0.8, 0.2);
    assert.ok(w * proxy + (1 - w) * real < 0.98 * real);
    assert.ok(Math.abs((w * real + (1 - w) * real) / real - 1) < 1e-12);
}
// Enumerate two-candidate RIS when the filtering proxy is black at a genuine emitter.
// The positive floor preserves its partition; geometry misses/blockers still contribute zero.
{
    const q = [0.25, 0.75], p = [0.4, 0.6], real = [3, 0];
    const target = [1e-6, 2];
    let nee = 0;
    for (let a = 0; a < 2; a++) for (let b = 0; b < 2; b++) {
        const weights = [target[a] / q[a], target[b] / q[b]];
        const sum = weights[0] + weights[1];
        for (const [j, i] of [a, b].entries()) {
            nee += q[a] * q[b] * weights[j] / sum * sum / (2 * weights[j])
                * real[i] * power(q[i], p[i]) / q[i];
        }
    }
    const bsdf = real.reduce((s, f, i) => s + f * power(p[i], q[i]), 0);
    assert.ok(Math.abs((nee + bsdf) / 3 - 1) < 1e-12);
}
console.log('Surface PDFs, RIS/MIS and textured-emitter brightness checks passed');
