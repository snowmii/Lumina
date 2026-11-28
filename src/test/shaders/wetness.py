"""GPU invariants for luminaApplyWetness (material-design.md 3.2): wetness never brightens albedo,
never raises roughness, leaves metal albedo alone, is a no-op when dry, keeps the shading normal
without a film and flattens it under a full film.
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
    hit.atlasEmission = 0.0;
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
    wetness = 0.0 if index % 4 == 0 else (1.0 if index % 6 == 1 else rng.random())
    submerged = 1.0 if index % 7 == 0 and index % 6 != 1 else 0.0
    porosity = 0.0 if index % 6 == 1 else rng.random()
    height = rng.random()
    metal = 1.0 if index % 5 == 0 else 0.0
    coverage = 1.0 if index % 3 == 0 or index % 6 == 1 else rng.random()
    if index % 6 == 1:
        roughness = 0.05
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
    if submerged > 0.5 or coverage == 0.0:
        assert all(abs(a - b) < 1e-5 for a, b in zip(shading, tilted(normal))), (index, shading)
    if index % 6 == 1:
        filmed += 1
        assert all(abs(a - b) < 1e-5 for a, b in zip(shading, normal_of(normal))), (index, shading)

assert filmed > 0, "standing water never formed a full film"
print(f"Wetness: {COUNT} cases; never brighter, never rougher, dry and metal untouched; {filmed} full films")
