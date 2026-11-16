"""GPU invariants for luminaApplyWetness (material-design.md 3.2): wetness never brightens albedo,
never raises roughness, leaves metal albedo alone, skips the film under water, is a no-op when dry,
darkens soaked pores by the trapped-light (Lekner-Dorf) factor, and blends toward a smooth film as standing
water deepens past the surface roughness.
"""
from pathlib import Path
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

COUNT = 16384
glsl = f"""#version 430
layout(local_size_x = 64) in;
{source}
struct Case {{ vec4 albedoRoughness; vec4 normal; vec4 params; vec4 position; }};
layout(std430, binding = 0) buffer Cases {{ Case cases[]; }};
layout(std430, binding = 1) buffer Results {{ vec4 results[]; }};
void main() {{
    uint id = gl_GlobalInvocationID.x;
    Case c = cases[id];
    LuminaHitSurface hit;
    hit.material = luminaSurfaceFromPrimary(c.albedoRoughness.rgb, vec3(0.04), c.albedoRoughness.a, 1.0);
    hit.shadingNormal = normalize(c.normal.xyz + vec3(0.2, 0.0, 0.1));
    hit.emissionRadiance = vec3(0.0);
    LuminaWetness wet = LuminaWetness(c.params.x, c.position.w, c.params.y > 0.5);
    luminaApplyWetness(hit, normalize(c.normal.xyz), wet, c.params.z, c.position.z > 0.5);
    results[id * 3u] = vec4(hit.material.diffuseAlbedo, hit.material.linearRoughness);
    results[id * 3u + 1u] = vec4(hit.shadingNormal, 0.0);
    results[id * 3u + 2u] = vec4(hit.material.specularF0, 0.0);
}}
"""

rng = random.Random(7)
cases = []
for index in range(COUNT):
    albedo = [rng.random() for _ in range(3)]
    roughness = rng.random()
    normal = rng.choice([(0, 1, 0), (1, 0, 0), (0, -1, 0), (0.3, 0.9, 0.1)])
    wetness = 0.0 if index % 4 == 0 else rng.random()
    submerged = 1.0 if index % 7 == 0 else 0.0
    porosity = rng.random()
    height = rng.random()
    metal = 1.0 if index % 5 == 0 else 0.0
    coverage = 1.0 if index % 3 else rng.random()
    position = (rng.random(), 0.0, metal, coverage)
    cases.append((albedo, roughness, normal, wetness, submerged, porosity, height, position))

data = b"".join(
    struct.pack("16f", *albedo, roughness, *normal, 0.0, wetness, submerged, porosity, height, *position)
    for albedo, roughness, normal, wetness, submerged, porosity, height, position in cases
)

ctx = moderngl.create_standalone_context(require=430)
program = ctx.compute_shader(glsl)
ctx.buffer(data).bind_to_storage_buffer(0)
out = ctx.buffer(reserve=COUNT * 3 * 16)
out.bind_to_storage_buffer(1)
program.run(COUNT // 64)
values = struct.unpack(f"{COUNT * 12}f", out.read())

WATER_IOR = 1.0 + 2.0 * 21.0 / 127.0
TRAPPED = 1.0 - (1.0 - 0.066) / (WATER_IOR * WATER_IOR)


def normal_of(normal):
    length = sum(c * c for c in normal) ** 0.5
    return [c / length for c in normal]


def tilted(normal):
    v = [normal[i] + d for i, d in enumerate((0.2, 0.0, 0.1))]
    length = sum(c * c for c in v) ** 0.5
    return [c / length for c in v]


def same(a, b):
    return tuple(a) == tuple(struct.unpack(f"{len(b)}f", struct.pack(f"{len(b)}f", *b)))


filmed = 0
for index, (albedo, roughness, normal, wetness, submerged, porosity, height, position) in enumerate(cases):
    metal, coverage = position[2] > 0.5, position[3]
    wet_albedo = values[index * 12:index * 12 + 3]
    wet_roughness = values[index * 12 + 3]
    shading = values[index * 12 + 4:index * 12 + 7]
    for before, after in zip(albedo, wet_albedo):
        assert after <= before + 1e-6, (index, albedo, wet_albedo)
    assert wet_roughness <= roughness + 1e-6, (index, roughness, wet_roughness)
    if wetness == 0.0:
        assert same(wet_albedo, albedo) and same([wet_roughness], [roughness]), index
        continue
    if metal:
        assert same(wet_albedo, albedo), index
    absorbed = min(wetness, porosity)
    standing = 0.0 if submerged > 0.5 else wetness - absorbed
    film = coverage * min(1.0, standing / max(roughness, 0.04))
    expected_roughness = roughness if roughness <= 0.04 else (roughness ** 0.5 + (0.2 - roughness ** 0.5) * film) ** 2
    assert abs(wet_roughness - expected_roughness) < 1e-5, (index, roughness, film, wet_roughness)
    if film == 0.0:
        assert all(abs(a - b) < 1e-5 for a, b in zip(shading, tilted(normal))), (index, shading)
    if film >= 1.0:
        filmed += 1
        assert all(abs(a - b) < 1e-5 for a, b in zip(shading, normal_of(normal))), (index, shading)
    if not metal:
        weight = max(coverage * (absorbed / porosity if porosity > 0.0 else 0.0), film)
        for before, after in zip(albedo, wet_albedo):
            expected = before + (before * (1 - TRAPPED) / (1 - TRAPPED * before) - before) * weight
            assert abs(after - expected) < 1e-4, (index, before, after, expected)

assert filmed > 0, "standing water never formed a full film"
print(f"Wetness: {COUNT} cases; never brighter, never rougher, dry and metal untouched, soaked darkening matches "
      f"the water-layer model, film shine blends evenly; {filmed} full films")
