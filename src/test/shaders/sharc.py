"""Radiance cache key and changed-block checks (include/sharc.glsl, sharc_resolve.comp), mirrored in Python."""
import math
from pathlib import Path
import re

SHADERS = Path(__file__).resolve().parents[3] / "src/main/resources/assets/lumina/shaders"
M32 = 0xFFFFFFFF


def read_path_trace_shader():
    pattern = re.compile(r'#include\s+"(include/(?:path_trace_guide|nee_at_requests|nee_at_passes|path_trace_wavefront)\.glsl)"')
    text = (SHADERS / "path_trace.comp").read_text(encoding="utf-8")
    return pattern.sub(lambda m: (SHADERS / m.group(1)).read_text(encoding="utf-8"), text)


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
    taker = read_path_trace_shader()
    assert "(face << 22u) | (level << 25u) | 0x80000000u" in glsl
    assert "sharcSigned(uint(lo.x) - k0, 22) <= 0" in resolve
    assert "historyR *= scale;" in resolve and "samples = min(samples, SHARC_MIN_SAMPLES);" in resolve
    assert "sharcRequestEntry" not in taker
    assert taker.count("sharcEntry = r.cacheEntry;") == 2
    assert "sharcEntry = atDecodeCacheEntry(at[b + 7u * stride], at[b + 10u * stride] >> 24u);" in taker
    for entry in range(1 << 18):
        blue = 0x3C00
        packed_blue = blue | ((entry & 0xFFFF) << 16)
        flags = 0x1F | ((entry >> 16) << 6)
        assert ((packed_blue >> 16) | ((flags >> 6) << 16)) == entry
        assert packed_blue & 0xFFFF == blue and flags & 0x3F == 0x1F
    assert "coneWidth >= float(1u << sharcLevel(cameraDistance))" in taker
    assert "if (request && !cut) atStoreRequest(" in taker and "vertex > 0 &&" in taker
    assert "historyR * keep + r" in resolve and "SHARC_HISTORY_FRAMES" in glsl
    assert "if (meta > 0xFFFFu) sharc[sharcCell(entry) + 9u] = meta & 0xFFFFu;" in glsl
    store = taker.index("mediumColor, throughput / float(spp), sharcEntry);")
    assert taker.index("if (cut) continuation = false;") > store
    print("Radiance cache key, level and changed-block reach checks passed")


if __name__ == "__main__":
    main()
