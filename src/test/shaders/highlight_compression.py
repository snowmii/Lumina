"""Run both production output shaders, including regression checks for exposure halos."""
from pathlib import Path
import math
import struct
import sys

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "build/sky-test-python"))
import moderngl

SHADERS = ROOT / "src/main/resources/assets/lumina/shaders"
NATIVE = ROOT.parent / "mc-dlss/streamline/native"
common = (SHADERS / "include/highlight_compression.glsl").read_text(encoding="utf-8")
assert common == (NATIVE / "highlight_compression.glsl").read_text(encoding="utf-8"), "Output paths have drifted"
ctx = moderngl.create_standalone_context(require=450)
native = (NATIVE / "mc_dlss_tonemap.comp").read_text(encoding="utf-8")
native = native.replace("#extension GL_GOOGLE_include_directive : require", "")
native = native.replace('#include "highlight_compression.glsl"', common).replace("set = 0, ", "")
native = native.replace("layout(push_constant)", "layout(std140, binding = 1)")
tonemap = ctx.compute_shader(native)
vertex = """#version 330
out vec2 texCoord;
void main() {
    texCoord = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
    gl_Position = vec4(texCoord * 2.0 - 1.0, 0.0, 1.0);
}
"""
fragment = (SHADERS / "pt_preview.fsh").read_text(encoding="utf-8")
fragment = fragment.replace("#include <lumina:highlight_compression.glsl>", common)
preview = ctx.program(vertex_shader=vertex, fragment_shader=fragment)
preview["ColorTexture"] = 0
preview["LuminaExposureSettings"].binding = 0
preview_vao = ctx.vertex_array(preview, [])
constants = ctx.buffer(reserve=16)
constants.bind_to_uniform_block(1)
exposure_uniform = ctx.buffer(reserve=16)
exposure_uniform.bind_to_uniform_block(0)


def render(pixels, width, height, exposure=24.0):
    source = ctx.texture((width, height), 4, struct.pack(f"{len(pixels)}e", *pixels), dtype="f2")
    source.filter = (moderngl.NEAREST, moderngl.NEAREST)
    source.use(0)
    output = ctx.texture((width, height), 4, dtype="f1")
    output.bind_to_image(1, read=False, write=True)
    constants.write(struct.pack("iif4x", width, height, exposure))
    exposure_uniform.write(struct.pack("4f", exposure, exposure, 0.18, 0.18))
    tonemap.run((width + 7) // 8, (height + 7) // 8)
    ctx.memory_barrier()
    native_pixels = output.read()
    preview_output = ctx.texture((width, height), 4, dtype="f1")
    framebuffer = ctx.framebuffer([preview_output])
    framebuffer.use()
    preview_vao.render(vertices=3)
    ctx.memory_barrier()
    preview_pixels = preview_output.read()
    assert max(abs(a - b) for a, b in zip(native_pixels, preview_pixels)) <= 1
    for resource in (framebuffer, preview_output, output, source):
        resource.release()
    return [tuple(native_pixels[i:i + 3]) for i in range(0, len(native_pixels), 4)]


for width, height in ((1, 1), (17, 11), (256, 144)):
    previous = -1
    for value in (0.0, 0.002, 0.02, 0.18, 2.0, 10000.0):
        result = render([value, value, value, 1.0] * (width * height), width, height)
        assert result[0][0] > previous, ("Brightness ordering lost", value, result[0])
        previous = result[0][0]
        if value == 0:
            assert max(max(pixel) for pixel in result) == 0, "Display mapping invented light"

width, height = 256, 144
forest = (0.004, 0.008, 0.012, 1.0)
sky = (0.12, 0.45, 0.9, 1.0)
pixels = [c for y in range(height) for x in range(width)
          for c in (forest if x < width // 2 else sky)]
result = render(pixels, width, height)
shadow = result[height // 2 * width + width // 4]
highlight = result[height // 2 * width + width * 3 // 4]
assert shadow[1] > 95, ("Forest is still too dark", shadow)
assert highlight[2] - highlight[0] > 50, ("Sky lost its blue color", highlight)
assert max(highlight) < 250, ("Sky clipped", highlight)

# Regression: the previous coarse meter darkened an unchanged 0.01 surface by
# 34 display levels near a 0.16 neighbor. Test unaligned, diagonal, moving edges
# and tiny openings, not just a silhouette aligned to the old meter cells.
surface = (0.01, 0.01, 0.01, 1.0)
reference = render(list(surface) * (width * height), width, height)
maximum_halo = 0
for neighbor in (0.02, 0.04, 0.08, 0.16, 2.0):
    for offset in (121, 123, 129):
        mask = [x < offset + y // 8 for y in range(height) for x in range(width)]
        pixels = [c for keep in mask for c in (surface if keep else (neighbor, neighbor, neighbor, 1.0))]
        result = render(pixels, width, height)
        maximum_halo = max(maximum_halo, max(
            abs(a - b) for keep, actual, expected in zip(mask, result, reference) if keep
            for a, b in zip(actual, expected)))
assert maximum_halo == 0, ("Neighboring brightness changed an unchanged surface", maximum_halo)
assert render(list(surface) * (width * height), width, height) == reference, "Stale exposure history"

pixels = list(forest) * (width * height)
center = height // 2 * width + width // 2
pixels[center * 4:center * 4 + 4] = sky
small_sky = render(pixels, width, height)[center]
assert max(abs(a - b) for a, b in zip(small_sky, highlight)) <= 1

pixels = [c for y in range(height) for x in range(width)
          for c in ((0.008, 0.008, 0.008, 1.0) if x % 2 == 0 else (0.012, 0.012, 0.012, 1.0))]
detail = render(pixels, width, height)
assert detail[1][0] - detail[0][0] > 15, ("Surface detail flattened", detail[:2])
for invalid in (float("nan"), float("inf")):
    assert render([invalid, 1.0, 1.0, 1.0], 1, 1)[0] == (0, 0, 0)

# Check the actual floating-point curve before ACES/8-bit quantization.
curve = ctx.compute_shader("""#version 450
layout(local_size_x = 1) in;
layout(std430, binding = 0) readonly buffer Inputs { vec4 inputs[]; };
layout(std430, binding = 1) writeonly buffer Outputs { vec4 outputs[]; };
""" + common + """
void main() {
    uint i = gl_GlobalInvocationID.x;
    outputs[i] = vec4(compressHighlights(inputs[i].rgb, 1.0), 1.0);
}
""")
values = [(v, v, v, 1.0) for v in (0.0, 0.01, 0.2999, 0.3, 0.3001, 0.4, 1.0, 10.0, 65504.0)]
values.append((1.0, 2.0, 4.0, 1.0))
inputs = ctx.buffer(struct.pack(f"{len(values) * 4}f", *(c for pixel in values for c in pixel)))
outputs = ctx.buffer(reserve=len(values) * 16)
inputs.bind_to_storage_buffer(0)
outputs.bind_to_storage_buffer(1)
curve.run(len(values))
ctx.memory_barrier()
raw = list(struct.iter_unpack("4f", outputs.read()))
assert all(math.isfinite(c) for pixel in raw for c in pixel)
assert all(raw[i][0] < raw[i + 1][0] for i in range(len(values) - 2))
assert abs(raw[2][0] - 0.2999) < 1e-6
assert abs(raw[4][0] - 0.3001) < 1e-6, "Discontinuity at highlight knee"
assert abs(raw[-1][1] / raw[-1][0] - 2.0) < 1e-6
assert abs(raw[-1][2] / raw[-1][0] - 4.0) < 1e-6, "Compression changed RGB ratios"
print(f"Highlight compression GPU checks passed on {ctx.info['GL_RENDERER']}")
print(f"Forest RGB: {shadow}; sky RGB: {highlight}; maximum neighbor-induced halo: {maximum_halo} levels")
print("Preview/DLSS parity, silhouettes, motion, small highlights, detail, black, monotonicity and color checks passed")
