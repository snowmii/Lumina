"""Radiance cache key, trust, retention, and changed-block checks (include/sharc.glsl, sharc_resolve.comp)."""
import math
from pathlib import Path

SHADERS = Path(__file__).resolve().parents[3] / "src/main/resources/assets/lumina/shaders"
M32 = 0xFFFFFFFF
TRUSTED = 0x80000000
PENDING_KEY = 0x40000000
IDLE_MASK = 0x7FFF0000
MIN_SAMPLES = 32.0
MIN_DARK_SAMPLES = 4096.0
EDIT_KEEP_SAMPLES = 4.0
MAX_RELATIVE_VARIANCE = 0.0625


def signed(value, bits):
    value &= (1 << bits) - 1
    return value - (1 << bits) if value >> (bits - 1) else value


def key(block, face, distance):
    level = int(min(max(math.floor(math.log2(max(distance, 1.0) / 16.0)), 0), 3))
    x, y, z = (c >> level for c in block)
    return ((x & 0x3FFFFF) | face << 22 | level << 25 | 0x80000000) & M32, ((z & 0x3FFFFF) | (y & 0x3FF) << 22) & M32


def changed(k0, k1, block):
    level = (k0 >> 25) & 3
    section = [(c >> 4) * 16 for c in block]
    lo = [(c - 15) >> level for c in section]
    hi = [(c + 15 + 15) >> level for c in section]
    cell = ((k0, 22), (k1 >> 22, 10), (k1, 22))
    return all(signed(l - c, bits) <= 0 <= signed(h - c, bits) for l, h, (c, bits) in zip(lo, hi, cell))


def trusted(values):
    n = float(len(values))
    if n < MIN_SAMPLES:
        return False
    mean = sum(values) / n
    if mean <= 1e-9:
        return n >= MIN_DARK_SAMPLES
    variance = max(sum(v * v for v in values) / n - mean * mean, 0.0)
    return variance <= MAX_RELATIVE_VARIANCE * mean * mean * n


def trusted_variance():
    steady = [0.5 + 0.01 * (i % 3) for i in range(32)]
    indirect = [0.5 if i % 6 == 0 else 0.0 for i in range(120)]
    sparse_unconverged = [0.3 if i % 40 == 0 else 0.0 for i in range(200)]
    sparse_converged = [0.3 if i % 40 == 0 else 0.0 for i in range(800)]
    assert trusted(steady)
    assert trusted(indirect)
    assert not trusted(sparse_unconverged)
    assert trusted(sparse_converged)
    assert not trusted([0.0] * 64)
    assert not trusted([0.0] * 1024)
    assert trusted([0.0] * int(MIN_DARK_SAMPLES))


def edit_invalidation_drops_below_trust():
    history_n = 500.0
    history_r = 250.0
    history_sq = 150.0
    scale = EDIT_KEEP_SAMPLES / history_n
    history_r *= scale
    history_n = EDIT_KEEP_SAMPLES
    history_sq *= scale
    assert history_n < MIN_SAMPLES
    assert math.isclose(history_r / history_n, 0.5)


def age_untrained(meta, touched=False):
    idle = 0 if touched else ((meta & IDLE_MASK) >> 16) + 1
    return (meta & ~IDLE_MASK) | idle << 16 if idle <= 120 else 0


def retention_and_key_publication():
    meta = TRUSTED
    for age in range(1, 121):
        meta = age_untrained(meta)
        assert meta == TRUSTED | age << 16
    assert age_untrained(meta) == 0
    assert age_untrained(meta, touched=True) == TRUSTED

    for point in ((0, 0, 0), (-23, -55, 5), (35, 17, 0)):
        for face in range(6):
            for distance in (0, 32, 64, 128):
                k0, _ = key(point, face, distance)
                pending = (k0 & ~TRUSTED) | PENDING_KEY
                assert pending != 0 and not (pending & TRUSTED)
                assert ((pending & ~PENDING_KEY) | TRUSTED) == k0


def main():
    assert [(key((0, 0, 0), 0, d)[0] >> 25) & 3 for d in (0, 31.9, 32, 64, 128, 1e6)] == [0, 0, 1, 2, 3, 3]
    keys = {key((x, y, z), f, 8) for x in (-1, 0, 1) for y in (-64, 0, 319) for z in (-1, 0, 1) for f in range(6)}
    assert len(keys) == 3 * 3 * 3 * 6
    for origin in ((0, 64, 0), (-5, -60, -5), ((1 << 21) - 3, 100, -(1 << 21) + 2), (29_999_000, 70, -29_999_000)):
        k0, k1 = key(origin, 3, 8)
        ox, oy, oz = origin
        assert changed(k0, k1, (ox + 15, oy, oz - 15))
        assert changed(k0, k1, (ox - 15, oy + 15, oz))
        assert not changed(k0, k1, (ox + 31, oy, oz)) and not changed(k0, k1, (ox - 31, oy, oz))
        assert not changed(k0, k1, (ox, oy + 31, oz)) and not changed(k0, k1, (ox, oy, oz - 31))
        far0, far1 = key(origin, 3, 200)
        assert changed(far0, far1, (ox + 15, oy - 15, oz)) and not changed(far0, far1, (ox + 40, oy, oz))

    glsl = (SHADERS / "include/sharc.glsl").read_text()
    resolve = (SHADERS / "sharc_resolve.comp").read_text()
    indirect = (SHADERS / "path_indirect.comp").read_text()
    reflection = (SHADERS / "path_reflection.comp").read_text()
    mega = (SHADERS / "path_trace.comp").read_text()
    cache_kt = (SHADERS.parents[3] / "kotlin/me/snowmii/lumina/engine/gi/SharcCache.kt").read_text()

    assert "const uint SHARC_CELL_WORDS = 16u;" in glsl
    assert "private const val CELL_WORDS = 16" in cache_kt
    assert "uint sharcCell(uint entry) { return 64u + (entry << 4u); }" in glsl
    assert "(face << 22u) | (level << 25u) | SHARC_OCCUPIED_KEY" in glsl
    assert "atomicCompSwap(sharc[b + 2u], 0u, pending)" in glsl
    assert "return vacant | SHARC_NEW_ENTRY;" in glsl
    assert "entry &= ~SHARC_NEW_ENTRY;" in glsl
    assert "vec3 sharcRadiance(uint entry)" in glsl
    assert "sharcSigned(uint(lo.x) - k0, 22) <= 0" in resolve
    assert "SHARC_EDIT_KEEP_SAMPLES / historyN" in resolve
    assert "historyN >= SHARC_MIN_DARK_SAMPLES" in resolve
    assert "count = 0u" not in resolve
    assert "uint idle = (meta & SHARC_IDLE_MASK) >> 16u;" in resolve
    assert "sharc[b] = k0;" in resolve
    assert "layout(push_constant) uniform SharcChanges" in resolve
    assert "historyR * keep + r" in resolve and "historyN * keep + float(count)" in resolve
    assert "uint count = frameCount & ~SHARC_TOUCHED;" in resolve
    assert "if (touched) idle = 0u;" in resolve
    assert "if (touched) sharc[b + 6u] = 0u;" in resolve
    assert "flushSharcChain" in indirect and "sharcRadiance(entry)" in indirect
    assert "sharcFootprintEligible" in indirect and "sharcFootprintEligible" in reflection and "sharcFootprintEligible" in mega
    assert "sharcRadiance(entry)" in reflection and "sharcRadiance(entry)" in mega

    trusted_variance()
    edit_invalidation_drops_below_trust()
    retention_and_key_publication()
    print("Radiance cache key, retention, variance, layout, and changed-block checks passed")


if __name__ == "__main__":
    main()
