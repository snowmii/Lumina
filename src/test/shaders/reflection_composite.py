"""Execute the production pre-RR resolve phase with GPU reflection composite."""
from pathlib import Path
import math
import re
import struct
import sys

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "build/sky-test-python"))
import moderngl

SHADERS = ROOT / "src/main/resources/assets/lumina/shaders"
WIDTH, HEIGHT = 8, 2
CAPACITY = 64
SCALE = 65536.0
LIT = 1.0


def expand(text, directory=SHADERS):
    return re.sub(r'#include "([^"]+)"',
                  lambda m: expand((directory / m[1]).read_text(encoding="utf-8"), (directory / m[1]).parent), text)


def gl_source(text):
    return expand(text).replace("#version 460", "#version 430").replace("set = 0, ", "").replace(
        "layout(push_constant) uniform ResolvePhase { int phase; };", "uniform int phase;")


ctx = moderngl.create_standalone_context(require=430)
resolve = ctx.compute_shader(gl_source((SHADERS / "resolve_gi_hw.comp").read_text()))

shared = ctx.buffer(reserve=WIDTH * HEIGHT * 16)
shared.bind_to_storage_buffer(23)
direct = ctx.buffer(reserve=WIDTH * HEIGHT * 16)
direct.bind_to_storage_buffer(13)
settings = ctx.buffer(reserve=256)
settings.bind_to_uniform_block(0)
output = ctx.texture((WIDTH, HEIGHT), 4, dtype="f2")
output.bind_to_image(4)
reflection = ctx.texture((WIDTH, HEIGHT), 4, bytes(WIDTH * HEIGHT * 8), dtype="f2")
reflection.bind_to_image(3, read=True, write=False)

textures = {}
for unit, name in ((2, "normal"), (8, "position"), (13, "material"), (14, "optical"), (18, "depth")):
    texture = ctx.texture((WIDTH, HEIGHT), 4, dtype="f4")
    texture.filter = (moderngl.NEAREST, moderngl.NEAREST)
    texture.use(unit)
    textures[name] = texture


def index(x, y):
    return y * WIDTH + x


class Scene:
    def __init__(self, flags):
        self.flags = flags
        self.sun_y = 1.0
        n = WIDTH * HEIGHT
        self.position = [(0.1 * (i % WIDTH), 0.1 * (i // WIDTH), -5.0, 0.5) for i in range(n)]
        self.normal = [(0.0, 0.0, 1.0, 0.5)] * n
        self.material = [(0.5, 0.5, 0.5, 1.0)] * n
        self.optical = [(0.0, 0.0, 0.0, 0.0)] * n
        self.depth = [(0.5, 0.0, 0.0, 0.0)] * n
        self.color = [(0.0, 0.0, 0.0, 1.0)] * n
        self.direct = [(0.0, 0.0, 0.0)] * n
        self.scratch = [(0.0, 0.0, 0.0, 0.0)] * n

    def add_path(self, pixel, hits, throughput=(0.5, 0.5, 0.5)):
        for i, (lit, sun) in enumerate(hits):
            if not lit: continue
            contribution = tuple(a * b for a, b in zip(sun, throughput))
            if self.flags == 4 and i > 0:
                old = self.scratch[pixel]
                self.scratch[pixel] = tuple(a + b for a, b in zip(old[:3], contribution)) + (old[3],)
            else:
                old = self.color[pixel]
                self.color[pixel] = tuple(a + b for a, b in zip(old[:3], contribution)) + (old[3],)

    def upload(self):
        for name in ("position", "normal", "material", "optical", "depth"):
            textures[name].write(struct.pack(f"{4 * WIDTH * HEIGHT}f", *(c for v in getattr(self, name) for c in v)))
        output.write(struct.pack(f"{4 * WIDTH * HEIGHT}e", *(c for v in self.color for c in v)))
        data = bytearray(WIDTH * HEIGHT * 16)
        scratch = bytearray(WIDTH * HEIGHT * 16)
        for i in range(WIDTH * HEIGHT):
            fixed = [int(round(c * SCALE)) for c in self.direct[i]]
            struct.pack_into('4I', data, i * 16, *fixed, 0)
            struct.pack_into('4f', scratch, i * 16, *self.scratch[i])
        direct.write(bytes(data))
        shared.write(bytes(scratch))
        block = bytearray(256)
        struct.pack_into("f", block, 100, 500.0)
        struct.pack_into("i", block, 184, self.flags)
        struct.pack_into("f", block, 240, 1.0)
        struct.pack_into("f", block, 228, self.sun_y)
        settings.write(bytes(block))

    def run(self, phases):
        self.upload()
        for phase in phases:
            resolve["phase"].value = phase
            resolve.run(group_x=1, group_y=1)
            ctx.memory_barrier()
        values = struct.unpack(f"{4 * WIDTH * HEIGHT}e", output.read())
        return [values[i * 4:(i + 1) * 4] for i in range(WIDTH * HEIGHT)]


def check(actual, expected, label):
    for a, e in zip(actual, expected):
        assert math.isclose(a, e, rel_tol=2e-3, abs_tol=2e-3), (label, actual, expected)


# The final phase must add reflection once without gathering sunlight again,
# regardless of the reduced-rate settings or whether sunlight was active.
for flags, phases, sun_y in ((0, [0], -0.05), (0, [0], 1.0), (1, [0, 1], 1.0), (4, [1], 1.0)):
    scene = Scene(flags)
    scene.sun_y = sun_y
    if flags == 1:
        scene.color[1] = (0.0, 0.0, 0.0, 3.0)  # actual skipped pixel
        scene.color[4] = (0.3, 0.3, 0.3, 0.0)  # actual sky/emitter pixel
    if flags == 4:
        scene.color[4] = (0.3, 0.3, 0.3, 2.0)
        scene.scratch[4] = (0.2, 0.2, 0.2, 1.0)
    baseline = scene.run(phases)
    reflected = [(0.25, 0.5, 1.0, 0.0)] * (WIDTH * HEIGHT)
    reflected[1] = (0.0, 0.0, 0.0, 0.0)  # Outside dielectric coverage.
    reflected[2] = (float('nan'), 0.0, 0.0, 0.0)
    reflected[3] = (65504.0, 65504.0, 65504.0, 0.0)
    reflection.write(struct.pack(f"{WIDTH * HEIGHT * 4}e", *(v for row in reflected for v in row)))
    combined = scene.run(phases)
    for i, (base, value) in enumerate(zip(baseline, combined)):
        addition = (0.0, 0.0, 0.0) if i == 2 else reflected[i][:3]
        expected = tuple(min(65504.0, max(0.0, a + b)) for a, b in zip(base[:3], addition)) + (base[3],)
        check(value, expected, f"pre-RR reflection phase flags={flags} pixel={i}")
    reflection.write(bytes(WIDTH * HEIGHT * 8))
print("Pre-RR reflection composite: night/full-rate/checkerboard/half-rate, coverage, HDR clamp and alpha passed.")
