"""Compare the GPU sky table (sky_cache_build.comp), read through skyEnvironment, against direct atmosphere
scattering above the horizon, and its sun/moon transmittance entries against the direct evaluation.
Run: python src/test/shaders/sky_cache.py
"""
import math
import re
import struct

from glsl import INCLUDE, load, moderngl

settings_block = re.search(r"uniform PathSettings \{(.*?)\};", (INCLUDE / "core/settings.glsl").read_text(), re.S)[1]
SETTINGS = re.findall(r"(vec4|ivec4|mat4) (\w+);", settings_block)
FLOATS = {"vec4": 4, "ivec4": 4, "mat4": 16}
WIDTH, HEIGHT = 256, 129
TABLE_BYTES = (WIDTH * HEIGHT + 2) * 16
SAMPLES = 512

ctx = moderngl.create_standalone_context(require=430)
builder = ctx.compute_shader(load("sky_cache_build.comp"))
reader = ctx.compute_shader("#version 430\n" + load("include/light/atmosphere.glsl") + """
layout(local_size_x = 64) in;
layout(std430, binding = 0) buffer Results { vec4 results[]; };
layout(std430, binding = 1) readonly buffer Directions { vec4 directions[]; };
void main() {
    uint index = gl_GlobalInvocationID.x;
    if (index >= directions.length()) return;
    vec3 direction = normalize(directions[index].xyz);
    vec3 sun = normalize(sunDirection.xyz);
    float toPaperWhite = PI / luminance(celestialTransmittance(vec3(0.0, 1.0, 0.0)));
    results[index * 2] = vec4(atmosphereScattering(direction, sun, celestialParams.x * toPaperWhite, -sun, celestialParams.y * toPaperWhite), 1);
    results[index * 2 + 1] = vec4(skyEnvironment(direction), 1);
    if (index == 0u) {
        results[directions.length() * 2] = vec4(celestialTransmittance(sun) * toPaperWhite, 0);
        results[directions.length() * 2 + 1] = vec4(celestialTransmittance(-sun) * toPaperWhite, 0);
    }
}
""")


def settings(**values):
    return b"".join(struct.pack(f"{FLOATS[kind]}f", *values.get(name, (0,) * FLOATS[kind])) for kind, name in SETTINGS)


def direction(elevation, azimuth):
    e, a = math.radians(elevation), math.radians(azimuth)
    return (math.cos(a) * math.cos(e), math.sin(e), math.sin(a) * math.cos(e))


rays = [direction(e, a) for e in (0, 0.001, 0.1, 1, 5, 15, 45, 89.999, 90)
        for a in (-180, -179.999, -90, -1, 0, 0.1, 1, 23, 90, 179.999, 180)]
rays += [direction(math.degrees(math.asin((i + 0.5) / SAMPLES)), i * 137.507764) for i in range(SAMPLES)]
directions = ctx.buffer(b"".join(struct.pack("4f", *ray, 0) for ray in rays))
directions.bind_to_storage_buffer(1)
output = ctx.buffer(reserve=(len(rays) + 1) * 32)
output.bind_to_storage_buffer(0)
table = ctx.buffer(reserve=TABLE_BYTES)
table.bind_to_storage_buffer(22)
uniforms = ctx.buffer(reserve=len(settings()))
uniforms.bind_to_uniform_block(0)

worst = 0
for solar_elevation in (-90, -6, -3, 0, 3, 45, 90):
    for solar_azimuth in (0, 67, 179.999):
        uniforms.write(settings(sunDirection=(*direction(solar_elevation, solar_azimuth), 0),
                                celestialParams=(1, 0.03, 0.00465, 0)))
        builder.run(group_x=WIDTH // 16, group_y=(HEIGHT + 7) // 8)
        reader.run(group_x=(len(rays) + 63) // 64)
        values = struct.unpack(f"{(len(rays) + 1) * 8}f", output.read())
        cached_t = struct.unpack("8f", table.read(size=32, offset=TABLE_BYTES - 32))
        direct_t = values[len(rays) * 8:]
        for got, want in ((cached_t[0:3], direct_t[0:3]), (cached_t[4:7], direct_t[4:7])):
            assert all(math.isclose(g, w, rel_tol=1e-5, abs_tol=1e-9) for g, w in zip(got, want)), (solar_elevation, got, want)
        for i, ray in enumerate(rays):
            direct, cached = values[i * 8:i * 8 + 3], values[i * 8 + 4:i * 8 + 7]
            assert all(math.isfinite(c) and c >= 0 for c in cached), cached
            absolute_error = max(abs(a - b) for a, b in zip(direct, cached))
            worst = max(worst, absolute_error / max(0.001, max(direct)))
            assert absolute_error < 0.002 + 0.02 * max(direct), (solar_elevation, solar_azimuth, ray, direct, cached)

print(f"GPU sky table checks passed on {ctx.info['GL_RENDERER']}; worst normalized error {worst:.3%}")
