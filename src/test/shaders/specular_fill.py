"""GPU checks for reflection-length hole filling at depth and sky silhouettes."""
from pathlib import Path
import struct
import sys

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "build/sky-test-python"))
import moderngl

SHADERS = ROOT / "src/main/resources/assets/lumina/shaders"
source = (SHADERS / "include/specular_fill.glsl").read_text(encoding="utf-8")
motion_pass = (SHADERS / "path_specular_motion.comp").read_text(encoding="utf-8")
fill_length = motion_pass[motion_pass.index("float fillLength("):motion_pass.index("void writeMotionAndBias(")]
TAPS = 25
CENTER = 12

glsl = f"""#version 430
layout(local_size_x = 1) in;
{source}
const int WINDOW = SPECULAR_FILL_WIDTH;
shared vec2 windowGuide[SPECULAR_FILL_TAPS];
{fill_length}
layout(std430, binding = 0) buffer Lengths {{ float lengthsIn[]; }};
layout(std430, binding = 1) buffer Depths {{ float depthsIn[]; }};
layout(std430, binding = 2) buffer Results {{ float results[]; }};
void main() {{
    uint id = gl_GlobalInvocationID.x;
    for (int tap = 0; tap < SPECULAR_FILL_TAPS; ++tap) {{
        uint index = id * {TAPS}u + uint(tap);
        windowGuide[tap] = vec2(lengthsIn[index], depthsIn[index]);
    }}
    vec2 center = windowGuide[SPECULAR_FILL_CENTER];
    results[id] = center.x == 0.0 ? fillLength(ivec2(SPECULAR_FILL_RADIUS), center.y) : center.x;
}}
"""


def case(center, neighbour, depth=0.01, neighbour_depth=0.01):
    lengths = [neighbour] * TAPS
    lengths[CENTER] = center
    depths = [neighbour_depth] * TAPS
    depths[CENTER] = depth
    return lengths, depths


cases = {
    "not glossy": case(-1.0, 10.0),
    "hole fills": case(0.0, 10.0),
    "hole across depth edge": case(0.0, 10.0, neighbour_depth=0.02),
    "dielectric hole ignores opaque neighbour": case(0.0, 10.0, depth=-0.01),
    "dielectric hole accepts dielectric neighbour": case(0.0, 10.0, depth=-0.01, neighbour_depth=-0.01),
    "hole next to mirrors": case(0.0, -1.0),
    "steady sample": case(10.0, 10.0),
    "sample survives depth silhouette": case(80.0, 10.0),
    "short sample survives": case(0.01, 10.0),
    "sky neighbours": case(0.0, 65504.0),
}
mixed_lengths, mixed_depths = case(0.0, 4.0)
for tap in range(0, CENTER):
    mixed_lengths[tap] = 8.0
cases["hole copies adjacent finite distance"] = (mixed_lengths, mixed_depths)

sky_minority_lengths, sky_minority_depths = case(0.0, 5.0)
for tap in range(4):
    sky_minority_lengths[tap] = 65504.0
cases["hole finite majority with sky"] = (sky_minority_lengths, sky_minority_depths)

sky_majority_lengths, sky_majority_depths = case(0.0, 65504.0)
for tap in range(4):
    sky_majority_lengths[tap] = 5.0
cases["hole sky majority with finite"] = (sky_majority_lengths, sky_majority_depths)

sky_nearby_lengths, sky_nearby_depths = case(0.0, 5.0)
sky_nearby_lengths[CENTER - 1] = 65504.0
cases["nearest sky wins over farther finite hits"] = (sky_nearby_lengths, sky_nearby_depths)

sampled_sky_minority_lengths = list(sky_minority_lengths)
sampled_sky_minority_lengths[CENTER] = 5.0
cases["sampled finite with sky outlier"] = (sampled_sky_minority_lengths, sky_minority_depths)

sampled_sky_majority_lengths = list(sky_majority_lengths)
sampled_sky_majority_lengths[CENTER] = 65504.0
cases["sampled sky with finite outlier"] = (sampled_sky_majority_lengths, sky_majority_depths)

names = list(cases)
ctx = moderngl.create_standalone_context(require=430)
program = ctx.compute_shader(glsl)
ctx.buffer(struct.pack(f"{len(names) * TAPS}f", *(v for n in names for v in cases[n][0]))).bind_to_storage_buffer(0)
ctx.buffer(struct.pack(f"{len(names) * TAPS}f", *(v for n in names for v in cases[n][1]))).bind_to_storage_buffer(1)
out = ctx.buffer(reserve=len(names) * 4)
out.bind_to_storage_buffer(2)
program.run(len(names))
result = dict(zip(names, struct.unpack(f"{len(names)}f", out.read())))

expected = {
    "not glossy": -1.0,
    "hole fills": 10.0,
    "hole across depth edge": 0.0,
    "dielectric hole ignores opaque neighbour": 0.0,
    "dielectric hole accepts dielectric neighbour": 10.0,
    "hole next to mirrors": 0.0,
    "steady sample": 10.0,
    "sample survives depth silhouette": 80.0,
    "short sample survives": 0.01,
    "sky neighbours": 65504.0,
    "hole copies adjacent finite distance": 8.0,
    "hole finite majority with sky": 5.0,
    "hole sky majority with finite": 65504.0,
    "nearest sky wins over farther finite hits": 65504.0,
    "sampled finite with sky outlier": 5.0,
    "sampled sky with finite outlier": 65504.0,
}
for name, value in expected.items():
    assert abs(result[name] - value) <= 1e-3 * max(1.0, value), (name, result[name], value)
print(f"Specular fill: {len(names)} cases; nearest compatible samples fill holes and traced lengths are preserved")
