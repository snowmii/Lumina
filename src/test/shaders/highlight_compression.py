"""Verify tonemap.comp in both SDR sRGB8 and linear RGBA16F output modes."""
import math
import struct

from glsl import load, moderngl

ctx = moderngl.create_standalone_context(require=450)
base = load("tonemap.comp").replace("layout(push_constant)", "layout(std140, binding = 1)")
tonemap_sdr = ctx.compute_shader(base)
tonemap_linear = ctx.compute_shader(base.replace("#version 430", "#version 430\n#define TONEMAP_HDR_OUTPUT"))

constants = ctx.buffer(reserve=32)
constants.bind_to_uniform_block(1)
dummy_bloom = ctx.texture((1, 1), 4, struct.pack("4e", 0.0, 0.0, 0.0, 0.0), dtype="f2")
dummy_bloom.use(2)


def render_sdr(pixels, width, height, exposure=1.0, op=0):
    source = ctx.texture((width, height), 4, struct.pack(f"{len(pixels)}e", *pixels), dtype="f2")
    source.bind_to_image(0, read=True, write=False)
    output = ctx.texture((width, height), 4, dtype="f1")
    output.bind_to_image(1, read=False, write=True)
    constants.write(struct.pack("fifif12x", exposure, op, 0.0, 1, 1.0))
    tonemap_sdr.run((width + 7) // 8, (height + 7) // 8)
    ctx.memory_barrier()
    raw = output.read()
    output.release()
    source.release()
    return [tuple(raw[i:i + 3]) for i in range(0, len(raw), 4)]


def render_linear(pixels, width, height, exposure=1.0, op=0, headroom=1.0):
    source = ctx.texture((width, height), 4, struct.pack(f"{len(pixels)}e", *pixels), dtype="f2")
    source.bind_to_image(0, read=True, write=False)
    output = ctx.texture((width, height), 4, dtype="f2")
    output.bind_to_image(1, read=False, write=True)
    constants.write(struct.pack("fifif12x", exposure, op, 0.0, 1, headroom))
    tonemap_linear.run((width + 7) // 8, (height + 7) // 8)
    ctx.memory_barrier()
    raw = struct.unpack(f"{width * height * 4}e", output.read())
    output.release()
    source.release()
    return [(raw[i], raw[i + 1], raw[i + 2]) for i in range(0, len(raw), 4)]


for width, height in ((1, 1), (17, 11), (256, 144)):
    previous = -1
    for value in (0.0, 0.002, 0.02, 0.18, 2.0, 100.0):
        result = render_sdr([value, value, value, 1.0] * (width * height), width, height)
        assert result[0][0] >= previous, ("Brightness ordering lost", value, result[0])
        previous = result[0][0]
        if value == 0.0:
            assert max(max(pixel) for pixel in result) == 0, "Display mapping invented light"

width, height = 256, 144
forest = (0.004, 0.008, 0.012, 1.0)
sky = (0.12, 0.45, 0.9, 1.0)
pixels = [c for y in range(height) for x in range(width)
          for c in (forest if x < width // 2 else sky)]
hdr_out = render_linear(pixels, width, height, exposure=4.0, op=0, headroom=5.0)
sdr_out = render_linear(pixels, width, height, exposure=4.0, op=0, headroom=1.0)
shadow_hdr = hdr_out[height // 2 * width + width // 4]
shadow_sdr = sdr_out[height // 2 * width + width // 4]
for a, b in zip(shadow_hdr, shadow_sdr):
    assert abs(a - b) < 1e-3, ("Unified ACES diverged in midtones", shadow_hdr, shadow_sdr)

highlight_hdr = hdr_out[height // 2 * width + width * 3 // 4]
assert highlight_hdr[2] > highlight_hdr[1] > highlight_hdr[0], ("Sky lost its blue color", highlight_hdr)
assert highlight_hdr[2] > 1.0 and highlight_hdr[2] <= 5.01, ("HDR headroom unused", highlight_hdr)

surface = (0.01, 0.01, 0.01, 1.0)
reference = render_sdr(list(surface) * (width * height), width, height, exposure=24.0)
maximum_halo = 0
for neighbor in (0.02, 0.04, 0.08, 0.16, 2.0):
    for offset in (121, 123, 129):
        mask = [x < offset + y // 8 for y in range(height) for x in range(width)]
        scene = [c for keep in mask for c in (surface if keep else (neighbor, neighbor, neighbor, 1.0))]
        result = render_sdr(scene, width, height, exposure=24.0)
        maximum_halo = max(maximum_halo, max(
            abs(a - b) for keep, actual, expected in zip(mask, result, reference) if keep
            for a, b in zip(actual, expected)))
assert maximum_halo == 0, ("Neighboring brightness changed an unchanged surface", maximum_halo)

for invalid in (float("nan"), float("inf")):
    assert render_sdr([invalid, 1.0, 1.0, 1.0], 1, 1)[0] == (0, 0, 0)
    assert render_linear([invalid, 1.0, 1.0, 1.0], 1, 1, headroom=5.0)[0] == (0.0, 0.0, 0.0)

print(f"Unified ACES & tonemap.comp GPU checks passed on {ctx.info['GL_RENDERER']}")
