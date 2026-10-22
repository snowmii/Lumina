"""Execute the production atmosphere and screen shaders on a standalone GL context.

Run: python -m pip install --target build/sky-test-python moderngl
     python src/test/shaders/atmosphere.py
"""
import math
from pathlib import Path
import re
import struct
import sys

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "build/sky-test-python"))
import moderngl

shaders = ROOT / "src/main/resources/assets/lumina/shaders"
atmosphere = (shaders / "include/atmosphere.glsl").read_text(encoding="utf-8")
ctx = moderngl.create_standalone_context(require=430)
ctx.disable_direct(0x0BD0)  # GL_DITHER: test shader dithering, matching the Vulkan path.
compute = ctx.compute_shader("#version 430\n" + atmosphere + """
layout(local_size_x = 1) in;
layout(std430, binding = 0) buffer Result { vec4 result; };
uniform vec3 ray, sun;
uniform float solar, lunar, radius;
void main() {
    result = vec4(luminaEvaluateAtmosphere(ray, sun, solar, -sun, lunar, radius), 1);
}
""")
buffer = ctx.buffer(reserve=16)
buffer.bind_to_storage_buffer(0)


def evaluate(ray, sun=(0, 1, 0), solar=1, lunar=0, radius=0.00465):
    for name, value in dict(ray=ray, sun=sun, solar=solar, lunar=lunar, radius=radius).items():
        compute[name].value = value
    compute.run()
    result = struct.unpack("4f", buffer.read())[:3]
    assert all(math.isfinite(c) and c >= 0 for c in result), result
    return result


noon = evaluate((0, 1, 0))
assert min(noon) > 10, ("Sun disk must survive planet intersections behind the ray", noon)
assert max(evaluate((0, -1, 0), sun=(0, -1, 0))) < 0.1, "Planet must hide the sun below the observer"
blue = evaluate((0, 1, 0), sun=(math.sqrt(0.5), math.sqrt(0.5), 0), radius=0)
assert blue[2] > blue[0] > 0, ("Day sky must scatter blue light", blue)
assert max(evaluate((0, 1, 0), solar=0, lunar=0)) == 0
assert max(evaluate((0, 1, 0), sun=(0, -1, 0), solar=0, lunar=0.03)) > 0.1

# Swapping sun and moon must preserve the angular scattering pattern (up to lunar tint).
direction = (0.1, 1, 0)
day = evaluate(direction, radius=0)
night = evaluate(direction, sun=(0, -1, 0), solar=0, lunar=1, radius=0)
for a, b, tint in zip(day, night, (0.75, 0.88, 1.15)):
    assert math.isclose(a * tint, b, rel_tol=1e-4), (day, night)

for elevation in (-6, -3, 0, 3, 45, 90):
    angle = math.radians(elevation)
    sun = (math.cos(angle), math.sin(angle), 0)
    for y in (-1, -0.01, 0, 0.01, 1):
        evaluate((1, y, 0), sun=sun)

# Compile and draw the actual raster fragment shader, with equivalent standalone uniforms.
fragment = (shaders / "sky_atmosphere.fsh").read_text(encoding="utf-8")
fragment = fragment.replace("#version 330", "#version 430")
fragment = fragment.replace("#include <lumina:atmosphere.glsl>", atmosphere)
fragment = re.sub(r"#include <minecraft:[^>]+>", "", fragment)
fragment = fragment.replace("layout(location = 0) in vec2 texCoord;",
    "uniform mat4 ProjMat, ModelViewMat, TextureMat;\nlayout(location = 0) in vec2 texCoord;")
vertex = """#version 430
layout(location = 0) out vec2 texCoord;
void main() {
    vec2 uv = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
    gl_Position = vec4(uv * 2 - 1, 0, 1);
    texCoord = uv;
}
"""
program = ctx.program(vertex_shader=vertex, fragment_shader=fragment)
# Minecraft's reverse-Z, Y-flipped perspective. Looking forward along -Z.
program["ProjMat"].write(struct.pack("16f", 1,0,0,0, 0,-1,0,0, 0,0,0,-1, 0,0,0.05,0))
program["ModelViewMat"].write(struct.pack("16f", 1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1))
sun = (0, 0.5, -1)
length = math.sqrt(sum(c*c for c in sun))
sun = tuple(c/length for c in sun)
program["TextureMat"].write(struct.pack("16f", *sun,1, *(-c for c in sun),0, 0.04,0,0,0, 0,0,0,1))
target = ctx.simple_framebuffer((101, 101), components=4, dtype="f2")
target.use()
ctx.vertex_array(program, []).render(vertices=3)
pixels = struct.unpack("%df" % (101 * 101 * 4), target.read(components=4, dtype="f4"))


def pixel(x, y):
    return pixels[(y * 101 + x)*4:(y * 101 + x)*4+3]


assert min(pixel(50, 25)) > 10, ("Sun must retain HDR highlights at the correct position", pixel(50, 25))
assert max(pixel(50, 75)) < 0.2, ("Sky must not be mirrored vertically", pixel(50, 75))
# Raster and ray misses must agree in linear HDR, within half-float precision.
radiance = evaluate((0, -(10.5 / 101 * 2 - 1), -1), sun=sun, radius=0.04)
for actual, linear in zip(pixel(50, 10), radiance):
    assert math.isclose(actual, linear, rel_tol=0.002, abs_tol=1e-7), (actual, linear)

# The production screen pass must draw the procedural moon as well as its scattering.
program["TextureMat"].write(struct.pack("16f", *(-c for c in sun),0, *sun,0.03, 0.04,0,0,0, 0,0,0,1))
ctx.vertex_array(program, []).render(vertices=3)
pixels = struct.unpack("%df" % (101 * 101 * 4), target.read(components=4, dtype="f4"))
assert min(pixel(50, 25)) > 0.1, ("Procedural moon missing from screen sky", pixel(50, 25))
assert max(pixel(50, 10)) < 0.1, "Night scattering should remain darker than the moon"

# Night gradients keep many sub-byte levels in the actual RGBA16F sky target.
assert len({pixels[(y * 101 + 50)*4+2] for y in range(5, 20)}) > 10
assert 0 < pixel(50, 10)[2] < 1 / 255

# Scene preservation passes sky HDR unchanged, while opaque raster draws cover it.
surface = (shaders / "pt_surface.fsh").read_text(encoding="utf-8").replace("#version 330", "#version 430")
surface = surface.replace("#include <lumina:scene_radiance.glsl>", (shaders / "include/scene_radiance.glsl").read_text(encoding="utf-8"))
compositor = ctx.program(vertex_shader=vertex, fragment_shader=surface)
# Deliberately opaque alpha on uncovered background: alpha is not geometry coverage.
raster = ctx.texture((6, 1), 4, struct.pack("24f", 0,0,0,1, 0,0,0,1, 0,0,0,1, 0,0,0,0.5, 0.5,0.5,0.5,0, 0.5,0.5,0.5,0), dtype="f4")
hdr_sky = ctx.texture((6, 1), 4, struct.pack("24e", 150,100,50,1, 0.0001,0.0002,0.0003,1, 150,100,50,1, 150,100,50,1, 1,1,1,1, 0,0,0,0), dtype="f2")
raster.use(0)
hdr_sky.use(1)
depth = ctx.texture((6, 1), 1, struct.pack("6f", 0, 0, 0.5, 0.5, 0, 0), dtype="f4")
depth.use(2)
compositor["ColorTexture"].value = 0
compositor["SkyTexture"].value = 1
compositor["DepthTexture"].value = 2
composite = ctx.simple_framebuffer((6, 1), components=4, dtype="f2")
composite.use()
ctx.vertex_array(compositor, []).render(vertices=3)
result = struct.unpack("24f", composite.read(components=4, dtype="f4"))
assert result[:3] == (150, 100, 50), "Opaque background alpha must not erase HDR sky at clear depth"
assert 0 < result[4] < result[5] < result[6] < 0.001, "Night precision lost before RR"
assert result[8:11] == (0, 0, 0), "Opaque raster foreground must hide sky"
assert result[12:15] == (75, 50, 25), "Translucent foreground must retain HDR sky behind it"
assert result[16] > 1, "Additive raster light with zero coverage must survive"
assert 0 < result[20] < 1, "Frames without atmosphere must retain their raster background"
assert math.isclose(result[16] - 1, result[20], abs_tol=0.001)
print("Atmosphere GPU checks passed:", ctx.info["GL_RENDERER"])
print("Noon disk:", noon, "day sky:", blue)
