"""GPU invariants for pass-through glass (material-design.md phase 3): the crossing table ends up sorted whatever
order the ray query reports candidates in, crossings at or behind the committed hit are dropped, panes beyond the
slot count are ignored rather than made opaque, a reflective pane passes 1 - slab reflectance, and the
transmitted tint does not depend on candidate order.
"""
from pathlib import Path
import math
import random
import re
import struct
import sys

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "build/sky-test-python"))
import moderngl

SHADERS = ROOT / "src/main/resources/assets/lumina/shaders"
INCLUDE = SHADERS / "include"
bsdf = (INCLUDE / "bsdf.glsl").read_text(encoding="utf-8")
for name in ("normal_unpack.glsl", "surface_guides.glsl", "shading_normal.glsl", "material_atlas_uv.glsl"):
    bsdf = bsdf.replace(f'#include "{name}"', (INCLUDE / name).read_text(encoding="utf-8"))
bsdf = re.sub(r"set\s*=\s*\d+,\s*", "", bsdf)
record = (INCLUDE / "triangle_record.glsl").read_text(encoding="utf-8")
query = (INCLUDE / "rt_query.glsl").read_text(encoding="utf-8")
table = query[query.index("#ifndef LUMINA_GLASS_SLOTS"):query.index("vec2 luminaCommittedBary")]
path = (SHADERS / "path_trace.comp").read_text(encoding="utf-8")
start = path.index("vec3 glassTransmittance(")
mirrors = path[start:path.index("\n}\n", start) + 3]

SLOTS = 2
IOR = 1.5
COUNT = 4096
glsl = f"""#version 430
layout(local_size_x = 64) in;
#define LUMINA_GLASS_SLOTS {SLOTS}
const vec4 traceParams = vec4(0.0, 0.0, 0.0, {IOR});
{bsdf}
{record}
{table}
{mirrors}
struct Case {{ vec4 t; uvec4 data; vec4 hit; }};
layout(std430, binding = 0) buffer Cases {{ Case cases[]; }};
layout(std430, binding = 1) buffer Results {{ vec4 results[]; }};
void main() {{
    uint id = gl_GlobalInvocationID.x;
    Case c = cases[id];
    luminaClearGlassCrossings();
    for (int i = 0; i < 4; ++i) {{
        if (c.data[i] != 0u) luminaRecordGlassCrossing(c.t[i], c.data[i]);
    }}
    luminaDropGlassCrossingsBeyond(c.hit.x);
    results[id * 3u] = vec4(luminaGlassT[0], luminaGlassT[1], uintBitsToFloat(luminaGlassData[0]),
        uintBitsToFloat(luminaGlassData[1]));
    results[id * 3u + 1u] = vec4(glassTransmittance(normalize(c.hit.yzw)), 0.0);
    results[id * 3u + 2u] = vec4(0.0);
}}
"""

VALID = 1 << 27
REFLECTIVE = 1 << 24


def pack(rgb, axis, reflective):
    r, g, b = (round(c * 255) for c in rgb)
    return r | g << 8 | b << 16 | (REFLECTIVE if reflective else 0) | axis << 25 | VALID


def slab(cos_i):
    sin_t = math.sqrt(max(0.0, 1 - cos_i * cos_i)) / IOR
    cos_t = math.sqrt(max(0.0, 1 - sin_t * sin_t))
    rs = ((cos_i - IOR * cos_t) / (cos_i + IOR * cos_t)) ** 2
    rp = ((IOR * cos_i - cos_t) / (IOR * cos_i + cos_t)) ** 2
    r = 0.5 * (rs + rp)
    return 2 * r / (1 + r)


rng = random.Random(11)
cases = []
for index in range(COUNT):
    panes = rng.randint(0, 4)
    ts = [rng.uniform(0.5, 20.0) for _ in range(panes)] + [0.0] * (4 - panes)
    colors = [tuple(rng.choice((0.2, 0.6, 1.0)) for _ in range(3)) for _ in range(4)]
    data = [pack(colors[i], 1, False) if i < panes else 0 for i in range(4)]
    hit = rng.choice((5.0, 50.0, 1.0e30))
    cases.append((ts, data, hit))

direction = (0.0, -0.6, 0.8)
cos_axis = 0.6
mirror_cases = [([2.0, 0.0, 0.0, 0.0], [pack((1.0, 1.0, 1.0), 1, True), 0, 0, 0], 1.0e30)] * COUNT

ctx = moderngl.create_standalone_context(require=430)
program = ctx.compute_shader(glsl)


def run(batch):
    blob = b"".join(struct.pack("4f4I4f", *ts, *data, hit, *direction) for ts, data, hit in batch)
    ctx.buffer(blob).bind_to_storage_buffer(0)
    out = ctx.buffer(reserve=len(batch) * 48)
    out.bind_to_storage_buffer(1)
    program.run(len(batch) // 64)
    ctx.memory_barrier()
    return [struct.unpack_from("12f", out.read(), i * 48) for i in range(len(batch))]


def bits(value):
    return struct.unpack("I", struct.pack("f", value))[0]


for (ts, data, hit), result in zip(cases, run(cases)):
    kept = sorted((t, d) for t, d in zip(ts, data) if d)[:SLOTS]
    expected = [(t, d) for t, d in kept if t < hit]
    got = [(result[i], bits(result[2 + i])) for i in range(SLOTS) if bits(result[2 + i])]
    assert [d for _, d in got] == [d for _, d in expected], (ts, hit, got, expected)
    assert all(abs(a - b) < 1e-5 for (a, _), (b, _) in zip(got, expected)), "Crossings must stay sorted by distance"
    tint = [1.0, 1.0, 1.0]
    for _, d in expected:
        for c in range(3):
            tint[c] *= ((d >> (8 * c)) & 255) / 255.0
    assert all(abs(result[4 + c] - tint[c]) < 1e-5 for c in range(3)), "Tint must be the order-free product of kept panes"

for r in run(mirror_cases):
    assert all(abs(r[4 + c] - (1 - slab(cos_axis))) < 1e-5 for c in range(3)), "Clear reflective pane passes 1 - Rs"
print(f"Glass crossings: ordering, behind-hit drop, extra panes ignored, order-free tint, clear pane passes {1 - slab(cos_axis):.4f}")
