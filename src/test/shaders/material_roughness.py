"""Exercise the production atlas decoder and the GGX limit on a GPU."""
from pathlib import Path
import math
import re
import struct

import moderngl


INCLUDES = Path(__file__).resolve().parents[3] / "src/main/resources/assets/lumina/shaders/include"
source = (INCLUDES / "bsdf.glsl").read_text(encoding="utf-8")
for name in ("normal_unpack.glsl", "surface_guides.glsl", "shading_normal.glsl", "material_atlas_uv.glsl"):
    source = source.replace(f'#include "{name}"', (INCLUDES / name).read_text(encoding="utf-8"))
source = re.sub(r"set\s*=\s*\d+,\s*", "", source)

compute = """
layout(local_size_x = 64) in;
uniform sampler2DArray materialAtlas;
layout(std430, binding = 0) writeonly buffer Results { vec4 results[]; };

void main() {
    uint index = gl_GlobalInvocationID.x;
    float encoded = float(index) / 255.0;
    float alpha = luminaDecodeMaterialProperties(vec4(encoded, 0, 0, 0)).r;
    float effective = luminaClampRoughness(alpha);
    vec3 normal = vec3(0, 0, 1);
    vec3 halfway = normalize(vec3(effective, 0, 1));
    LuminaSurface metal = luminaSurfaceFromPrimary(vec3(1), vec3(0.7), alpha, 0.0);
    float pdf;
    luminaEvaluateBsdfAndPdf(metal, normal, normal, normal, pdf);
    LuminaBsdfVertex prepared = luminaPrepareBsdfVertex(metal, normal, normal);
    uint seed = index + 1u;
    LuminaBsdfSample sampled = luminaSampleBsdf(metal, normal, normal, seed);
    results[index * 3u] = vec4(alpha, sqrt(effective), luminaExactDelta(metal), sampled.exactDelta);
    results[index * 3u + 1u] = vec4(luminaGgxD(normal, normal, effective),
        luminaGgxD(normal, halfway, effective), pdf, luminaBsdfPdfPrepared(prepared, normal, normal, normal));

    vec4 normalAo, materialProps;
    luminaSampleMaterialLayersLod(materialAtlas, vec2(0.25), 0.5, normalAo, materialProps);
    vec4 single = luminaSampleMaterialLod(materialAtlas, vec2(0.25), 1, 0.5);
    results[index * 3u + 2u] = index == 0u ? luminaDefaultMaterialLayer(1)
        : (index == 1u ? materialProps : single);
}
"""

ctx = moderngl.create_standalone_context(require=430)
program = ctx.compute_shader("#version 430\n" + source + compute)
layer0 = bytes((128, 128, 255, 255)) * 4
left = bytes((0, 20, 230, 128))
right = bytes((254, 220, 236, 0))
atlas = ctx.texture_array((2, 2, 2), 4, layer0 + (left + right) * 2)
atlas.build_mipmaps(0, 1)
atlas.filter = (moderngl.NEAREST_MIPMAP_NEAREST, moderngl.NEAREST)
atlas.use(0)
program["materialAtlas"].value = 0
lookup = ctx.texture((1, 1), 4, bytes(4))
lookup.use(program["luminaMaterialLookup"].value)
output = ctx.buffer(reserve=256 * 3 * 16)
output.bind_to_storage_buffer(0)
program.run(group_x=4)
ctx.memory_barrier()

for index, values in enumerate(struct.iter_unpack("12f", output.read())):
    alpha, roughness, delta, sampled_delta, peak, off_axis, pdf, prepared_pdf, *props = values
    expected_alpha = (index / 255.0) ** 2
    effective = max(expected_alpha, 1.0 / 255.0**2)
    a2 = effective**2
    peak_expected = 1.0 / (math.pi * a2)
    off_axis_expected = peak_expected * (1.0 + a2) ** 2 / 4.0
    assert math.isclose(alpha, expected_alpha, rel_tol=1e-6), (index, alpha)
    assert math.isclose(roughness, math.sqrt(effective), rel_tol=1e-6), (index, roughness)
    assert delta == sampled_delta == (index == 0), (index, delta, sampled_delta)
    assert math.isclose(peak, peak_expected, rel_tol=2e-6), (index, peak)
    assert math.isclose(off_axis, off_axis_expected, rel_tol=2e-6), (index, off_axis)
    expected_pdf = 0.0 if index == 0 else peak_expected / 4.0
    assert math.isclose(pdf, expected_pdf, rel_tol=2e-6), (index, pdf)
    assert math.isclose(prepared_pdf, expected_pdf, rel_tol=2e-6), (index, prepared_pdf)
    expected_props = (1.0, 1.0, 10.0 / 255, 147.0 / 255) if index == 0 else (
        0.5 * (127.0 / 255) ** 2, 70.0 / 255, 230.0 / 255, 128.0 / 255
    )
    assert all(math.isclose(a, b, abs_tol=1e-6) for a, b in zip(props, expected_props)), (index, props)

print("Material roughness: all 256 codes, mip interpolation, exact mirror and GGX evaluation/PDF limits passed.")

remap = ctx.compute_shader("#version 430\n" + (INCLUDES / "material_atlas_uv.glsl").read_text(encoding="utf-8") + """
layout(local_size_x = 1) in;
layout(binding = 0) uniform sampler2DArray atlas;
layout(std430, binding = 0) writeonly buffer Results { vec4 results[2]; };

void main() {
    LuminaMaterialUv mapped = luminaRemapMaterialUv(atlas, vec2(0.75));
    LuminaMaterialUv missing = luminaRemapMaterialUv(atlas, vec2(0.25));
    results[0] = vec4(mapped.uv, mapped.scale * float(mapped.mapped));
    results[1] = vec4(missing.uv, missing.scale * float(missing.mapped));
}
""")
remap.run()
ctx.memory_barrier()
assert output.read(size=32) == struct.pack("8f", 0.75, 0.75, 1, 1, 0.25, 0.25, 1, 1)

packed_lookup = ctx.texture((3, 2), 4, bytes((2, 2, 1, 0xA7)) + bytes(12)
                            + bytes((0x7F, 0xFE, 0x7F, 0xFD)) + bytes(4))
packed_lookup.use(remap["luminaMaterialLookup"].value)
remap.run()
ctx.memory_barrier()
assert output.read(size=32) == struct.pack("8f", 0.5, 0, 2, 2, 0.25, 0.25, 0, 0)
print("Material UV remap: separate lookup stride, empty cells and unpacked identity passed.")
