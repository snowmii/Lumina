"""Execute production opacity lookup and layer acceptance on GL with packed atlas data.

The buffer-reference wrapper is replaced by a normal SSBO; lookup and acceptance
functions are verbatim production GLSL. Vulkan shader compilation checks the ABI.
"""
from pathlib import Path
import struct
import sys

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "build/sky-test-python"))
import moderngl

SHADERS = ROOT / "src/main/resources/assets/lumina/shaders/include"


def function(source, signature):
    start = source.index(signature)
    end = source.index("{", start)
    depth = 1
    while depth:
        end += 1
        depth += (source[end] == "{") - (source[end] == "}")
    return source[start:end + 1]


lookup = function((SHADERS / "rt_query.glsl").read_text(encoding="utf-8"), "float luminaCandidateAlpha(")
lookup = lookup.replace("meshes.alphaMask.words", "words")
accept = function((SHADERS / "lumina_atlas_hit.glsl").read_text(encoding="utf-8"), "void luminaHitOpacity(vec4 texel, float layerType")
header = """#version 430
layout(local_size_x=1) in;
layout(binding=0) uniform sampler2D blockAtlas;
layout(std430,binding=0) readonly buffer Mask { uint words[]; };
layout(std430,binding=1) buffer Output { vec4 results[]; };
struct LuminaCanonicalMeshPointer { uint atlasWidth; uint atlasHeight; };
uniform bool emptyMask;
"""
body = """
void main() {
    uint pixel = gl_GlobalInvocationID.x;
    LuminaCanonicalMeshPointer meshes;
    meshes.atlasWidth = emptyMask ? 0u : 257u;
    meshes.atlasHeight = emptyMask ? 0u : 2u;
    vec2 uv = (vec2(pixel % 257u, pixel / 257u) + 0.5) / vec2(257, 2);
    float alpha = luminaCandidateAlpha(meshes, uv);
    for (int layer = 0; layer < 3; layer++) {
        bool opaque, transmits;
        luminaHitOpacity(vec4(0, 0, 0, alpha), float(layer), opaque, transmits);
        results[pixel * 3u + uint(layer)] = vec4(alpha, float(opaque), float(transmits), 0);
    }
}
"""
ctx = moderngl.create_standalone_context(require=430)
program = ctx.compute_shader(header + lookup + accept + body)
values = list(range(257)) * 2
packed = [values[i] | values[i+1] << 16 for i in range(0, len(values), 2)]
mask = ctx.buffer(struct.pack(f"{len(packed)}I", *packed))
mask.bind_to_storage_buffer(0)
output = ctx.buffer(reserve=len(values) * 3 * 16)
output.bind_to_storage_buffer(1)
texture = ctx.texture((257, 2), 4, dtype="f1")
texture.filter = (moderngl.NEAREST, moderngl.NEAREST)
texture.use(0)
cases = 0
for fallback_alpha in (0, 2, 3, 25, 26, 128, 252, 253, 255):
    texture.write(bytes([127, 63, 31, fallback_alpha]) * len(values))
    for empty in (False, True):
        program["emptyMask"].value = empty
        program.run(group_x=len(values))
        ctx.memory_barrier()
        results = struct.unpack(f"{len(values)*12}f", output.read())
        for pixel, stored in enumerate(values):
            alpha_byte = fallback_alpha if empty or stored == 256 else stored
            expected = alpha_byte / 255
            for layer in range(3):
                alpha, opaque, transmits, _ = results[(pixel*3+layer)*4:(pixel*3+layer+1)*4]
                assert abs(alpha - expected) < 1e-6
                expected_opaque = (expected >= 0.1) if layer == 2 else (expected > 0.99 if layer == 0 else False)
                expected_transmits = False if layer == 2 else (True if layer == 1 else (not expected_opaque and expected >= 0.01))
                assert bool(opaque) == expected_opaque
                assert bool(transmits) == expected_transmits
                cases += 1
print(f"Opacity buffer: {cases} GPU lookup/acceptance cases passed, including animated fallback")
