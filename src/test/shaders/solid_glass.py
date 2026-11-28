"""GPU invariants for luminaInterfaceEvent (material-design.md 5.17.2): the IOR table per face side,
Snell's law, energy split R + T = 1, total internal reflection above the critical angle, a parallel
slab that exits along its entry direction, panes that keep the direction with Rs = 2R/(1+R), and the
(n1/n2)^2 radiance scale a camera path picks up when it refracts (cancels over an in-and-out round trip),
and seams between differently tinted glass blocks that neither reflect nor bend.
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

GLASS_IOR = 1.5
WATER_IOR = 1.0 + 2.0 * 21.0 / 127.0
WATER, BACK, SUBMERGED, PANE, SEAM = 1, 2, 4, 8, 16

glsl = f"""#version 430
layout(local_size_x = 64) in;
{source}
struct Case {{ vec4 direction; vec4 normal; }};
layout(std430, binding = 0) buffer Cases {{ Case cases[]; }};
layout(std430, binding = 1) buffer Results {{ vec4 results[]; }};
void main() {{
    uint id = gl_GlobalInvocationID.x;
    Case c = cases[id];
    uint bits = floatBitsToUint(c.normal.w);
    LuminaInterfaceEvent event = luminaInterfaceEvent(normalize(c.direction.xyz), normalize(c.normal.xyz),
        (bits & 1u) != 0u, (bits & 2u) != 0u, (bits & 4u) != 0u, (bits & 8u) != 0u, (bits & 16u) != 0u,
        {GLASS_IOR});
    results[id * 2u] = vec4(event.refracted, event.totalInternal ? -1.0 : event.reflectance);
    results[id * 2u + 1u] = vec4(event.ior, event.radianceScale, 0.0);
}}
"""


def normalize(v):
    length = math.sqrt(sum(c * c for c in v))
    return [c / length for c in v]


def dot(a, b):
    return sum(x * y for x, y in zip(a, b))


def indices(bits):
    water, back, submerged = bits & WATER, bits & BACK, bits & SUBMERGED
    outside = WATER_IOR if submerged else 1.0
    if water:
        return (WATER_IOR, 1.0) if back else (1.0, WATER_IOR)
    return (GLASS_IOR, outside) if back else (outside, GLASS_IOR)


def run(cases):
    padded = cases + [cases[-1]] * (-len(cases) % 64)
    data = b"".join(struct.pack("3fI3fI", *d, 0, *n, bits) for d, n, bits in padded)
    ctx = moderngl.create_standalone_context(require=430)
    program = ctx.compute_shader(glsl)
    ctx.buffer(data).bind_to_storage_buffer(0)
    out = ctx.buffer(reserve=len(padded) * 32)
    out.bind_to_storage_buffer(1)
    program.run(len(padded) // 64)
    values = struct.unpack(f"{len(padded) * 8}f", out.read())
    return [values[i * 8:i * 8 + 8] for i in range(len(cases))]


def incoming(angle):
    return [math.sin(angle), -math.cos(angle), 0.0]


UP = [0.0, 1.0, 0.0]
rng = random.Random(11)
cases = [
    (incoming(0.0), UP, 0),
    (incoming(0.0), UP, PANE),
    (incoming(math.radians(60.0)), UP, PANE),
    (incoming(math.radians(45.0)), UP, BACK),
    (incoming(math.radians(40.0)), UP, BACK),
    (incoming(math.radians(50.0)), UP, WATER | BACK),
    (incoming(math.radians(47.0)), UP, WATER | BACK),
    (incoming(math.radians(30.0)), UP, SUBMERGED),
    (incoming(0.0), UP, PANE | SUBMERGED),
]
for _ in range(4096):
    normal = normalize([rng.uniform(-1, 1) for _ in range(3)])
    direction = normalize([rng.uniform(-1, 1) for _ in range(3)])
    if dot(direction, normal) >= -1e-3:
        direction = [d - 2.0 * dot(direction, normal) * n for d, n in zip(direction, normal)]
    cases.append((direction, normal, rng.choice([0, BACK, WATER, WATER | BACK, SUBMERGED, SUBMERGED | BACK])))
results = run(cases)

normal_glass = results[0]
assert abs(normal_glass[3] - 0.04) < 1e-4, normal_glass
assert abs(normal_glass[1] + 1.0) < 1e-5, normal_glass

pane = results[1]
assert abs(pane[3] - 2 * 0.04 / 1.04) < 1e-4, pane
oblique_pane = results[2]
assert all(abs(a - b) < 1e-5 for a, b in zip(oblique_pane[:3], incoming(math.radians(60.0)))), oblique_pane

critical_glass = math.degrees(math.asin(1.0 / GLASS_IOR))
critical_water = math.degrees(math.asin(1.0 / WATER_IOR))
assert results[3][3] == -1.0, ("45 deg inside glass must reflect totally", critical_glass, results[3])
assert results[4][3] >= 0.0, ("40 deg inside glass must transmit", critical_glass, results[4])
assert results[5][3] == -1.0, ("50 deg under water must reflect totally", critical_water, results[5])
assert results[6][3] >= 0.0, ("47 deg under water must transmit", critical_water, results[6])

submerged = results[7]
sin_out = math.sqrt(submerged[0] ** 2 + submerged[2] ** 2)
assert abs(WATER_IOR * math.sin(math.radians(30.0)) - GLASS_IOR * sin_out) < 1e-4, submerged

submerged_pane = results[8]
r0_water_glass = ((WATER_IOR - GLASS_IOR) / (WATER_IOR + GLASS_IOR)) ** 2
expected_submerged_pane = 2.0 * r0_water_glass / (1.0 + r0_water_glass)
assert abs(submerged_pane[3] - expected_submerged_pane) < 1e-4, (submerged_pane, expected_submerged_pane)

entry = incoming(math.radians(35.0))
inside_event = run([(entry, UP, 0)])[0]
inside = inside_event[:3]
exit_ray = run([(inside, [0.0, 1.0, 0.0], BACK)])[0]
assert exit_ray[3] >= 0.0 and all(abs(a - b) < 1e-4 for a, b in zip(exit_ray[:3], entry)), (inside, exit_ray)

edge_entry = run([(incoming(math.radians(40.0)), UP, 0)])[0][:3]
back_x = 0.2 - edge_entry[0] / edge_entry[1]
return_direction = (edge_entry[0], -edge_entry[1], edge_entry[2])
side_distance = (1.0 - back_x) / return_direction[0]
front_distance = 1.0 / return_direction[1]
assert 0.0 < back_x < 1.0 and 0.0 < side_distance < front_distance
assert run([(return_direction, [-1.0, 0.0, 0.0], BACK)])[0][3] == -1.0

for (direction, normal, bits), result in zip(cases[9:], results[9:]):
    rx, ry, rz, reflectance, event_n1, event_n2, scale = result[:7]
    n1, n2 = indices(bits)
    assert abs(event_n1 - n1) < 1e-5 and abs(event_n2 - n2) < 1e-5, (bits, event_n1, event_n2)
    assert abs(scale - (n1 / n2) ** 2) < 1e-4, (bits, scale)
    cos_in = -dot(direction, normal)
    sin_in = math.sqrt(max(0.0, 1.0 - cos_in * cos_in))
    if n1 * sin_in / n2 >= 1.0 + 1e-4:
        assert reflectance == -1.0, (direction, normal, bits, reflectance)
        continue
    if n1 * sin_in / n2 > 1.0 - 1e-4:
        continue
    assert 0.0 <= reflectance <= 1.0, reflectance
    refracted = [rx, ry, rz]
    assert abs(dot(refracted, refracted) - 1.0) < 1e-4, refracted
    cos_out = -dot(refracted, normal)
    assert cos_out > 0.0, (refracted, normal)
    sin_out = math.sqrt(max(0.0, 1.0 - cos_out * cos_out))
    assert abs(n1 * sin_in - n2 * sin_out) < 2e-4, (n1, n2, sin_in, sin_out)

assert abs(pane[6] - 1.0) < 1e-6 and abs(submerged_pane[6] - 1.0) < 1e-6, (pane, submerged_pane)
assert abs(inside_event[6] * exit_ray[6] - 1.0) < 1e-4, (inside_event, exit_ray)
water_entry = run([(incoming(0.0), UP, WATER)])[0]
assert abs(water_entry[6] - 1.0 / WATER_IOR ** 2) < 1e-4, water_entry

seam_direction = incoming(math.radians(70.0))
seam = run([(seam_direction, UP, SEAM)])[0]
assert abs(seam[3]) < 1e-6 and abs(seam[6] - 1.0) < 1e-6, seam
assert all(abs(a - b) < 1e-5 for a, b in zip(seam[:3], seam_direction)), seam

print(f"solid_glass: {len(results)} cases ok (critical glass {critical_glass:.1f}, water {critical_water:.1f} deg)")

motion_source = (SHADERS / "specular_motion.glsl").read_text(encoding="utf-8")
motion_context = moderngl.create_standalone_context(require=430)
motion = motion_context.compute_shader(f"""#version 430
layout(local_size_x = 1) in;
{motion_source}
layout(std430, binding = 0) buffer Results {{ vec4 distances; }};
void main() {{
    float ior = {GLASS_IOR};
    vec3 normal = vec3(0.0, 1.0, 0.0);
    vec3 ray = vec3(sqrt(0.75), -0.5, 0.0);
    vec3 bent = refract(ray, normal, 1.0 / ior);
    float air = 2.0 / -ray.y;
    float glass = 4.0 / (-bent.y * ior);
    float sagittal = air + glass;
    float meridional = air + glass * luminaMeridionalScale(ray, bent, normal);
    distances = vec4(
        luminaRefractedMotionDistance(sagittal, meridional, ray, normal, vec3(0.1, 0.0, 0.0)),
        luminaRefractedMotionDistance(sagittal, meridional, ray, normal, vec3(0.0, 0.0, 0.1)),
        luminaRefractedMotionDistance(sagittal, meridional, ray, normal, vec3(0.0)),
        luminaRefractedMotionDistance(air, air, -normal, normal, vec3(0.1, 0.0, 0.0)));
}}
""")


def slab_intercept(slope_x, slope_z):
    glass_denominator = math.sqrt(GLASS_IOR ** 2 + (GLASS_IOR ** 2 - 1.0) * (slope_x ** 2 + slope_z ** 2))
    return tuple(2.0 * slope + 4.0 * slope / glass_denominator for slope in (slope_x, slope_z))


motion_output = motion_context.buffer(reserve=16)
motion_output.bind_to_storage_buffer(0)
motion.run()
actual_distances = struct.unpack("4f", motion_output.read())
slope = math.sqrt(3.0)
delta = 1e-5
meridional_distance = (slab_intercept(slope + delta, 0.0)[0] - slab_intercept(slope - delta, 0.0)[0]) / delta
sagittal_distance = (slab_intercept(slope, delta)[1] - slab_intercept(slope, -delta)[1]) / delta
expected_distances = (meridional_distance, sagittal_distance, sagittal_distance, 4.0)
assert all(abs(a - b) < 1e-5 for a, b in zip(actual_distances, expected_distances)), (actual_distances, expected_distances)
print("solid_glass: both refraction motion axes match the Snell finite differences")

path_source = (SHADERS / "path_dielectric.glsl").read_text(encoding="utf-8")
budget_source = path_source[path_source.index("const int PATH_MAX_SECONDARY_INTERFACES"):
                            path_source.index("vec3 pathInterfaceNormal")]
budget = motion_context.compute_shader(f"""#version 430
layout(local_size_x = 1) in;
{budget_source}
layout(std430, binding = 0) buffer Results {{ uvec4 result; }};
void main() {{
    float distance = 32.0;
    uint slabs = 0;
    for (int crossing = 0; crossing < 10; ++crossing) {{
        if (pathAdvanceSecondaryInterface(crossing, 0.5, distance)) slabs++;
    }}
    float remaining = 0.5;
    bool reachedEnd = !pathAdvanceSecondaryInterface(0, 0.5, remaining) && remaining == 0.5;
    bool stalled = !pathAdvanceSecondaryInterface(0, 0.0, distance) && distance == 27.0;
    float limitDistance = 128.0;
    uint crossed = 0;
    for (int crossing = 0; crossing <= PATH_MAX_SECONDARY_INTERFACES; ++crossing) {{
        if (pathAdvanceSecondaryInterface(crossing, 1.0, limitDistance)) crossed++;
    }}
    result = uvec4(slabs, uint(reachedEnd), uint(stalled), uint(crossed == uint(PATH_MAX_SECONDARY_INTERFACES)));
}}
""")
budget.run()
motion_context.memory_barrier()
budget_results = struct.unpack("4I", motion_output.read())
assert budget_results == (10, 1, 1, 1), budget_results
print("solid_glass: ten secondary crossings, distance exhaustion, stalled ray and safety cap passed")
