"""GPU equivalence test for committed-hit filtering (no ray traversal).

Executes production helpers against a frozen pre-optimization reference, with
synthetic attributes and real mipmapped color, emission and property textures.
The production side decodes a packed 48-byte triangle record built here with the
same encoding as TriangleRecord.kt, so record packing is covered end to end.
Uses the same build/sky-test-python ModernGL installation as sun_cache.py.
"""
from pathlib import Path
import itertools
import math
import struct
import sys

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "build/sky-test-python"))
import moderngl

SHADERS = ROOT / "src/main/resources/assets/lumina/shaders"
production = (SHADERS / "include/rt_query.glsl").read_text()
reference = (Path(__file__).parent / "fixtures/rt_hit_reference.glsl").read_text()


def function(source, signature):
    start = source.index(signature)
    end = source.index("{", start)
    depth = 1
    while depth:
        end += 1
        depth += (source[end] == "{") - (source[end] == "}")
    return source[start:end + 1]


def struct_text(source, name):
    start = source.index(f"struct {name} {{")
    return source[start:source.index("};", start) + 2]


def reference_functions(source):
    return source[source.index("void luminaFetchTriangleShading("):source.index("bool luminaTraceSunVisibility(")]


def production_functions(source):
    return "\n".join((
        function(source, "float luminaResolveEmissionLevel("),
        struct_text(source, "LuminaBounceHit"),
        function(source, "LuminaBounceHit luminaEmptyBounceHit("),
        function(source, "vec2 luminaTriangleHitUv("),
        function(source, "LuminaBounceHit luminaMakeBounceHit("),
        function(source, "void luminaFilterHit("),
    ))


UV = (0.05, 0.05, 0.95, 0.05, 0.05, 0.95)
NORMAL = (0, 0, 1)
TANGENT = (1, 0, 0)
HANDEDNESS = -1
TINT = (0.2, 0.4, 0.6)

common = """#version 430
#define rayQueryEXT int
layout(local_size_x = 8) in;
layout(binding = 0) uniform sampler2D blockAtlas;
layout(binding = 1) uniform sampler2D luminaNormalAoAtlas;
layout(binding = 2) uniform sampler2D luminaPropertiesAtlas;
uniform vec4 viewEyeOffset;
uniform float footprint;
uniform float encodedEmission;
uniform float layer;
layout(std430, binding = 0) buffer Results { vec4 results[]; };
""" + (SHADERS / "include/lumina_atlas_hit.glsl").read_text(encoding="utf-8")

reference_header = common + f"""
const float attributes[15] = float[15](0, 0, {", ".join(str(v) for v in UV)}, {", ".join(str(v) for v in NORMAL)},
    {", ".join(str(v) for v in TANGENT)}, {HANDEDNESS});
float luminaAttrValue(uvec2 attr, uint component) {{ return component == 0u ? layer : attributes[component]; }}
float luminaShadingValue(uvec2 attr, uint component) {{ return component == 0u ? encodedEmission : 0.2 * float(component); }}
float luminaResolveEmissionLevel(float encoded, vec2 uv) {{
    return encoded >= 0.0 ? encoded : textureLod(luminaPropertiesAtlas, uv, 0.0).g;
}}
""" + (SHADERS / "include/parallax.glsl").read_text().replace("sampler2DArray", "sampler2D").replace(
    "textureSize(atlas, 0).xy", "textureSize(atlas, 0)").replace("ivec3(pixel, 0)", "pixel")

production_header = common.replace(
    "layout(binding = 1) uniform sampler2D luminaNormalAoAtlas;", "").replace(
    "layout(binding = 2) uniform sampler2D luminaPropertiesAtlas;", "") + (SHADERS / "include/triangle_record.glsl").read_text() + """
layout(binding = 3) uniform sampler2DArray luminaMaterialAtlas;
#define LUMINA_PBR_EMISSION_ATLAS luminaMaterialAtlas
uniform uvec4 recordUv01;
uniform uvec4 recordUv2Meta;
uniform uvec4 recordFrame;
"""

body = """
void main() {
    uint id = gl_GlobalInvocationID.x;
    vec2 bary = vec2(float(id % 8u), float(id / 8u)) / 16.0;
    vec3 direction = normalize(vec3(float(id % 5u) * 0.2, 0.25, -1));
    SETUP
    uint base = id * 6u;
    results[base] = vec4(hit.position, hit.emissionLevel);
    results[base+1u] = vec4(hit.uv, hit.lod, float(hit.translucentLayer));
    results[base+2u] = hit.texel;
    results[base+3u] = vec4(hit.geometricNormal, hit.distance);
    results[base+4u] = vec4(hit.tangent, hit.tangentHandedness);
    results[base+5u] = vec4(hit.tint, float(hit.hit));
}
"""
reference_setup = """
    LuminaBounceHit hit = luminaMakeBounceHit(vec3(0), direction, 2.0, uvec2(0), bary);
    hit.translucentLayer = luminaAttrTranslucentLayer(uvec2(0));
    luminaFilterHit(0, uvec2(0), direction, footprint, hit);
"""
production_setup = """
    LuminaTriangle tri = luminaDecodeTriangleRecord(LuminaTriangleRecord(recordUv01, recordUv2Meta, recordFrame));
    LuminaBounceHit hit = luminaMakeBounceHit(vec3(0), direction, 2.0, tri, bary, footprint);
    luminaFilterHit(tri, direction, footprint, hit);
"""

ctx = moderngl.create_standalone_context(require=430)
reference_program = ctx.compute_shader(
    reference_header + reference_functions(reference) + body.replace("SETUP", reference_setup))
production_program = ctx.compute_shader(
    production_header + production_functions(production) + body.replace("SETUP", production_setup))


def float_bits(value):
    return struct.unpack("<I", struct.pack("<f", value))[0]


def pack_snorm2x16(x, y):
    def snorm(v):
        return round(max(-1.0, min(1.0, v)) * 32767) & 0xFFFF
    return snorm(x) | (snorm(y) << 16)


def pack_unorm4x8(r, g, b, a):
    def unorm(v):
        return round(max(0.0, min(1.0, v)) * 255)
    return unorm(r) | (unorm(g) << 8) | (unorm(b) << 16) | (unorm(a) << 24)


def pack_record(layer, emission):
    flags = int(layer) & 3
    if HANDEDNESS < 0:
        flags |= 8
    uv01 = tuple(float_bits(v) for v in UV[:4])
    uv2_meta = (float_bits(UV[4]), float_bits(UV[5]), flags, float_bits(emission))
    frame = (
        pack_snorm2x16(NORMAL[0], NORMAL[1]),
        pack_snorm2x16(NORMAL[2], TANGENT[0]),
        pack_snorm2x16(TANGENT[1], TANGENT[2]),
        pack_unorm4x8(*TINT, 0.0),
    )
    return uv01, uv2_meta, frame


textures = []
layer_values = []
for unit in range(3):
    values = []
    for y in range(32):
        for x in range(32):
            if unit == 0:
                values.extend((x / 31, y / 31, (x + y) / 62, 0.5 if (x+y) % 7 == 0 else 1))
            elif unit == 1:
                values.extend((0.5, 0.5, 0.25 + ((x+y) % 4) * 0.25, 1))
            else:
                values.extend((0, ((x*3+y) % 9) / 8, 0.8, 0.25))
    texture = ctx.texture((32, 32), 4, struct.pack(f"{len(values)}f", *values), dtype="f4")
    texture.build_mipmaps()
    texture.filter = (moderngl.NEAREST_MIPMAP_NEAREST, moderngl.NEAREST)
    texture.use(unit)
    textures.append(texture)
    layer_values.append(values)

materials = ctx.texture_array((32, 32, 3), 4, struct.pack("12288f",
    *(layer_values[1] + [0.] * 4096 + layer_values[2])), dtype="f4")
materials.build_mipmaps()
materials.filter = (moderngl.NEAREST_MIPMAP_NEAREST, moderngl.NEAREST)
materials.use(3)

output = ctx.buffer(reserve=64 * 6 * 16)
output.bind_to_storage_buffer(0)
cases = 0
# Ray-hit relief is intentionally disabled in production (raster parallax only), so the
# reference runs with relief off.
for footprint, emission, layer in itertools.product((0, 0.0001, 0.015, 0.08, 0.25, 2), (-1, 0, 3), (0, 1, 2)):
    results = []
    reference_program["footprint"].value = footprint
    reference_program["viewEyeOffset"].value = (0, 0, 0, 0)
    reference_program["encodedEmission"].value = emission
    reference_program["layer"].value = layer
    reference_program.run(group_x=8)
    ctx.memory_barrier()
    results.append(struct.unpack("1536f", output.read()))

    uv01, uv2_meta, frame = pack_record(layer, emission)
    production_program["footprint"].value = footprint
    production_program["recordUv01"].value = uv01
    production_program["recordUv2Meta"].value = uv2_meta
    production_program["recordFrame"].value = frame
    production_program.run(group_x=8)
    ctx.memory_barrier()
    results.append(struct.unpack("1536f", output.read()))
    for index, (before, after) in enumerate(zip(*results)):
        # Normals/tangents are snorm16 and tints unorm8 in the packed record.
        assert math.isclose(before, after, rel_tol=1e-6, abs_tol=1e-4), (
            footprint, emission, layer, index, before, after)
    cases += 64
print(f"Committed-hit filtering: {cases} GPU cases match the reference through packed records (mips, cutouts, dielectrics, emission).")
