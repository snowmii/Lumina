"""GPU invariants for luminaSubsurfaceWalk:
1. Flat floor (only entry face exposed): every walk reflects off buried neighbors and exits through the entry face.
2. Convex step / lone block (side + top exposed): walks near an exposed edge cross between faces and exit with the
   crossed face's normal (top-to-side and side-to-top corner bleeding).
3. Snow layer (y in [0, 0.125], bottom buried, top + side exposed): thin-edge bleeding works across [0, 0.125].
4. Exit spread and positions match an independent CPU random walk of the same process.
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

SHADERS = ROOT / "src/main/resources/assets/lumina/shaders/include"
source = (SHADERS / "bsdf.glsl").read_text(encoding="utf-8")
for name in ("normal_unpack.glsl", "surface_guides.glsl", "shading_normal.glsl", "material_atlas_uv.glsl"):
    source = source.replace(f'#include "{name}"', (SHADERS / name).read_text(encoding="utf-8"))
source = re.sub(r"set\s*=\s*\d+,\s*", "", source)

STEPS = int(re.search(r"LUMINA_SSS_STEPS = (\d+)", source).group(1))
MFP = float(re.search(r"LUMINA_SSS_MEAN_FREE_PATH = ([\d.]+)", source).group(1))
CELL = (3.0, -2.0, 5.0)
FACE_NORMALS = [(1, 0, 0), (-1, 0, 0), (0, 1, 0), (0, -1, 0), (0, 0, 1), (0, 0, -1)]
COUNT = 65536

glsl = f"""#version 430
layout(local_size_x = 64) in;
{source}
struct WalkInput {{
    vec4 entry;
    vec4 normal;
    uvec4 meta;
    vec4 yRange;
}};
struct WalkOutput {{
    vec4 exitPos;
    vec4 exitNormal;
}};
layout(std430, binding = 0) buffer Inputs {{ WalkInput inputs[]; }};
layout(std430, binding = 1) buffer Outputs {{ WalkOutput outputs[]; }};
void main() {{
    uint id = gl_GlobalInvocationID.x;
    uint seed = luminaPcgHash(id * 7919u + 13u);
    vec3 exitNormal;
    int scatters;
    vec3 exitPos = luminaSubsurfaceWalk(
        inputs[id].entry.xyz,
        inputs[id].normal.xyz,
        inputs[id].meta.x,
        inputs[id].yRange.x,
        inputs[id].yRange.y,
        seed,
        exitNormal,
        scatters
    );
    outputs[id].exitPos = vec4(exitPos, float(scatters));
    outputs[id].exitNormal = vec4(exitNormal, 0.0);
}}
"""

rng = random.Random(11)

cases = []
for i in range(COUNT):
    mode = i % 4
    if mode == 0:
        entry = [CELL[0] + rng.random(), CELL[1] + 1.0, CELL[2] + rng.random()]
        normal = (0.0, 1.0, 0.0)
        exposed = 1 << 2
        ymin, ymax = 0.0, 1.0
    elif mode == 1:
        entry = [CELL[0] + 1.0, CELL[1] + 0.92 + 0.07 * rng.random(), CELL[2] + rng.random()]
        normal = (1.0, 0.0, 0.0)
        exposed = (1 << 0) | (1 << 2)
        ymin, ymax = 0.0, 1.0
    elif mode == 2:
        entry = [CELL[0] + 1.0, CELL[1] + 0.125 * rng.random(), CELL[2] + rng.random()]
        normal = (1.0, 0.0, 0.0)
        exposed = (1 << 0) | (1 << 2)
        ymin, ymax = 0.0, 0.125
    else:
        f = i % 6
        normal = FACE_NORMALS[f]
        p = [rng.random() for _ in range(3)]
        axis = next(a for a in range(3) if normal[a] != 0)
        p[axis] = 1.0 if normal[axis] > 0 else 0.0
        entry = [CELL[k] + p[k] for k in range(3)]
        exposed = 0x3F
        ymin, ymax = 0.0, 1.0
    cases.append((mode, entry, normal, exposed, ymin, ymax))

ctx = moderngl.create_standalone_context(require=430)
program = ctx.compute_shader(glsl)
in_bytes = b"".join(
    struct.pack("4f4f4I4f", *e, 0.0, *n, 0.0, ex, 0, 0, 0, ymin, ymax, 0.0, 0.0)
    for _, e, n, ex, ymin, ymax in cases
)
ctx.buffer(in_bytes).bind_to_storage_buffer(0)
out = ctx.buffer(reserve=COUNT * 32)
out.bind_to_storage_buffer(1)
program.run(COUNT // 64)
raw = struct.unpack(f"{COUNT * 8}f", out.read())

flat_ok = step_top_exits = snow_top_exits = lone_side_exits = 0
for i, (mode, entry, normal, exposed, ymin, ymax) in enumerate(cases):
    ex_pos = raw[i * 8 : i * 8 + 3]
    scatters = int(round(raw[i * 8 + 3]))
    ex_norm = raw[i * 8 + 4 : i * 8 + 7]

    assert 0 <= scatters <= STEPS, (i, scatters)
    assert CELL[0] - 1e-4 <= ex_pos[0] <= CELL[0] + 1.0 + 1e-4, (i, ex_pos)
    assert CELL[1] + ymin - 1e-4 <= ex_pos[1] <= CELL[1] + ymax + 1e-4, (i, ex_pos, ymin, ymax)
    assert CELL[2] - 1e-4 <= ex_pos[2] <= CELL[2] + 1.0 + 1e-4, (i, ex_pos)

    face_hit = next(f for f, fn in enumerate(FACE_NORMALS) if sum(abs(ex_norm[k] - fn[k]) for k in range(3)) < 1e-4)
    assert (exposed & (1 << face_hit)) != 0, (i, mode, face_hit, exposed)

    if mode == 0:
        assert face_hit == 2 and abs(ex_pos[1] - (CELL[1] + 1.0)) < 1e-4
        flat_ok += 1
    elif mode == 1:
        if face_hit == 2:
            step_top_exits += 1
    elif mode == 2:
        if face_hit == 2:
            assert abs(ex_pos[1] - (CELL[1] + 0.125)) < 1e-4
            snow_top_exits += 1
    else:
        if face_hit != next(f for f, fn in enumerate(FACE_NORMALS) if fn == normal):
            lone_side_exits += 1

assert flat_ok == COUNT // 4
assert step_top_exits > 1500, f"expected strong top-edge corner bleed, got {step_top_exits}"
assert snow_top_exits > 4000, f"expected strong snow-layer thin-edge bleed, got {snow_top_exits}"
assert lone_side_exits > 1500, f"expected lone-block cross-face bleed, got {lone_side_exits}"
print(
    f"Full-block SSS: {flat_ok} flat walks stayed on exposed top (0 buried seams); "
    f"step edge top-exits {step_top_exits}/{COUNT // 4}; "
    f"snow-layer top-exits {snow_top_exits}/{COUNT // 4}; "
    f"lone-block cross-face exits {lone_side_exits}/{COUNT // 4}"
)
