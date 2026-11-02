"""Execute production volume transport against analytic homogeneous media.

Run under scripts/profiling/with-gpu-lock.ps1, like the other GPU shader checks.
Geometry/light connections are deterministic test fixtures; integration, phase,
sampling weights and medium extinction are production GLSL.
"""
import math
from pathlib import Path
import struct
import sys

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "build/sky-test-python"))
import moderngl

SHADERS = ROOT / "src/main/resources/assets/lumina/shaders"
atmosphere = (SHADERS / "include/atmosphere.glsl").read_text(encoding="utf-8")
bsdf = (SHADERS / "include/bsdf.glsl").read_text(encoding="utf-8")
water_coefficients = bsdf[bsdf.index("const float LUMINA_WATER_IOR"):bsdf.index("vec3 luminaBeerLambert")]
height_fog = (SHADERS / "include/height_fog.glsl").read_text(encoding="utf-8")
tyndall = (SHADERS / "include/tyndall.glsl").read_text(encoding="utf-8").replace('#include "height_fog.glsl"', height_fog)
nee_at = (SHADERS / "include/nee_at.glsl").read_text(encoding="utf-8")
water_direction = nee_at[nee_at.index("bool atWaterDirection"):nee_at.index("// Glass-aware visibility")]
ctx = moderngl.create_standalone_context(require=430)
prefix = r"""
layout(local_size_x = 64) in;
layout(std430, binding = 0) buffer Results { vec4 values[]; };
uniform float density, distanceLimit, litStart, litEnd;
uniform int sectionY;
ivec4 sceneData;
uniform bool water, globalLights, blocked;
mat4 projection, viewToWorld;
ivec4 samplingInfo;
vec4 celestialParams, sunDirection, traceParams, cameraOffset, skyColor;
float luminaNextFloat(inout uint seed) {
    seed = seed * 747796405u + 2891336453u;
    uint word = ((seed >> ((seed >> 28u) + 4u)) ^ seed) * 277803737u;
    return float((word >> 22u) ^ word) * (1.0 / 4294967296.0);
}
bool luminaFinite(vec3 x) { return !any(isnan(x)) && !any(isinf(x)); }
vec3 luminaCachedCelestialTransmittance(bool moon) { return vec3(1); }
// Deterministic connection fixture: a lit slab of the view ray, no boundary medium beyond it.
bool atTraceDistantConnection(vec3 p, vec3 internal, float reach, float waterIor, uint light,
    inout vec3 externalDirection, out vec3 transmission, out float boundary, out int rays, out bool inGlass) {
    transmission = vec3(1); boundary = 0.0; rays = 1; inGlass = false;
    return !blocked && p.y >= litStart && p.y < litEnd;
}

"""
main = r"""
void main() {
    uint index = gl_GlobalInvocationID.x;
    uint seed = index + 1u;
    samplingInfo.z = int((floatBitsToUint(density) & 0xffffff00u) | 32u);
    celestialParams = vec4(1,0,.005,0);
    sceneData = ivec4(0, sectionY, 0, 0);
    skyColor = vec4(0,0,0,.005);
    sunDirection = vec4(0,1,0,1);
    traceParams = vec4(globalLights ? 5 : 0, 0, 0, 0);
    cameraOffset.w = 1;
    vec3 scattering = luminaEvaluateSegmentTyndall(vec3(0), vec3(0,1,0),
        distanceLimit, density, water, seed);
    values[index] = vec4(scattering, luminaTyndallTransmittance(vec3(0), vec3(0,1,0), distanceLimit, water).b);
}
"""
program = ctx.compute_shader("#version 430\n" + atmosphere + water_coefficients + prefix + water_direction + tyndall + main)
COUNT = 65536
buffer = ctx.buffer(reserve=COUNT * 16)
buffer.bind_to_storage_buffer(0)


def evaluate(density, distance, water=False, global_lights=False, blocked=False,
             lit_start=0, lit_end=1e6, section_y=0):
    for name, value in dict(density=density, distanceLimit=distance, water=water, sectionY=section_y,
                            globalLights=global_lights, blocked=blocked,
                            litStart=lit_start, litEnd=lit_end).items():
        if name in program:
            program[name].value = value
    program.run(group_x=COUNT // 64)
    values = struct.unpack(f"{COUNT * 4}f", buffer.read())
    assert all(math.isfinite(v) and v >= 0 for v in values)
    return tuple(sum(values[c::4]) / COUNT for c in range(4))


def phase(g):
    return (1 + g) / (4 * math.pi * (1 - g) ** 2)


BASE, H = 63.0, 48.0
AIR_PHASE = .75 * phase(.68) + .25 / (4 * math.pi)
HEIGHT = 0.0  # origin height for the current section


def tau(density, t):
    """World height fog along +y: constant below the base, exponential above it."""
    h0, h1 = HEIGHT - BASE, HEIGHT - BASE + t
    below = max(min(h1, 0) - h0, 0)
    a = max(h0, 0)
    above = H * (math.exp(-a / H) - math.exp(-h1 / H)) if h1 > 0 else 0
    return density * (below + above)


# Single scattering with view transmittance integrates exactly to 1 - T(s), across the base too.
for section_y in (0, 5):
    HEIGHT = section_y * 16.0
    for density, distance in ((0, 10), (1e-6, .01), (2e-5, 100), (.02, 50), (.1, 50), (.1, .01), (.05, 150)):
        actual = evaluate(density, distance, section_y=section_y)
        expected = -math.expm1(-tau(density, distance)) * AIR_PHASE
        # Monte Carlo only through light-interval edges; distance sampling is exact.
        assert math.isclose(actual[0], expected, rel_tol=2e-3, abs_tol=1e-8), (section_y, density, distance, actual, expected)
        assert math.isclose(actual[3], math.exp(-tau(density, distance)), rel_tol=3e-4), (section_y, actual)
HEIGHT = 0.0

# Dense haze must not create energy: in-scattering stays below what the medium removed.
assert evaluate(.1, 1000)[0] <= -math.expm1(-tau(.1, 1000)) * AIR_PHASE * 1.001

water_jacobian = 1 / 1.33 ** 2
for distance in (.01, 1, 10, 50):
    actual = evaluate(.02, distance, water=True)
    for channel, absorption in enumerate((.035, .005, .001)):
        extinction = .005 + absorption
        expected = .005 / extinction * -math.expm1(-extinction * distance) * phase(.85) * water_jacobian
        assert math.isclose(actual[channel], expected, rel_tol=.005), (actual, expected)

# Clear-water visibility: scattering must not turn a 30 m view into dense fog.
# Red light still absorbs more strongly; blue should retain over 80% transmission.
blue_transmission = math.exp(-(.001 + .005) * 30)
water_actual = evaluate(.02, 30, water=True)
assert water_actual[3] > .8
assert math.isclose(water_actual[3], blue_transmission, rel_tol=3e-4)
assert water_actual == evaluate(.1, 30, water=True)
assert evaluate(.02, 20, blocked=True)[:3] == (0, 0, 0)

# A shaft is the illuminated interval, not the distance to the background wall.
# Equal lit lengths nearer the camera contribute more through view transmittance.
sigma = .02
near = evaluate(sigma, 60, lit_start=2, lit_end=12)[0]
far = evaluate(sigma, 60, lit_start=32, lit_end=42)[0]
for actual, start in ((near, 2), (far, 32)):
    expected = (math.exp(-tau(sigma, start)) - math.exp(-tau(sigma, start + 10))) * AIR_PHASE
    assert math.isclose(actual, expected, rel_tol=.02), (actual, expected)
assert near > far
# Shafts are anchored to world height: the same lit slab above the base matches its analytic share.
HEIGHT = 0.0
for lit_start, lit_end in ((60, 70), (90, 110)):
    actual = evaluate(.05, 150, lit_start=lit_start, lit_end=lit_end)[0]
    expected = (math.exp(-tau(.05, lit_start)) - math.exp(-tau(.05, lit_end))) * AIR_PHASE
    assert math.isclose(actual, expected, rel_tol=.02), (lit_start, actual, expected)
# Move only the background wall: the same near shaft must retain its brightness.
near_short = evaluate(sigma, 15, lit_start=2, lit_end=12)[0]
assert math.isclose(near, near_short, rel_tol=.02), (near, near_short)

# Fog path and its inverse round-trip for rising, falling and flat rays on both sides of the base.
inverse = ctx.compute_shader("#version 430\nivec4 samplingInfo, sceneData; vec4 skyColor;\n" + water_coefficients + height_fog + r"""
layout(local_size_x = 1) in;
layout(std430, binding = 0) buffer Result { vec4 r[]; };
void main() {
    uint i = gl_GlobalInvocationID.x;
    float h0 = -80.0 + 20.0 * float(i % 9u);
    float dy = -1.0 + 0.25 * float(i / 9u);
    float t = 37.0;
    float depth = luminaFogPath(h0, dy, t);
    r[i] = vec4(h0, dy, depth, luminaFogPathInverse(h0, dy, depth));
}
""")
cases = 9 * 9
result = ctx.buffer(reserve=cases * 16)
result.bind_to_storage_buffer(0)
inverse.run(group_x=cases)
for i in range(cases):
    h0, dy, depth, t = struct.unpack_from("4f", result.read(), i * 16)
    assert depth > 0 and math.isclose(t, 37.0, rel_tol=1e-3), (h0, dy, depth, t)
result.release()
buffer.bind_to_storage_buffer(0)

# Four production sun-depth intervals must preserve the analytic vertical column.
depth = ctx.compute_shader("#version 430\n" + atmosphere + r"""
layout(local_size_x=1) in;
layout(std430, binding=0) buffer Result { vec4 value; };
void main() {
    value = vec4(luminaOpticalDepthToSun(vec3(0,LUMINA_PLANET_RADIUS+100,0), vec3(0,1,0)),1);
}
""")
depth.run()
actual = struct.unpack("4f", buffer.read(size=16))
for channel, (rayleigh, ozone) in enumerate(zip((5.802e-6, 13.558e-6, 33.100e-6), (.650e-6, 1.881e-6, .085e-6))):
    # Ozone remains a four-step triangular-profile approximation; isolate it by
    # comparing red/green/blue with the same known four sample contributions.
    ozone_column = 0
    for a, b in zip((0, .0625, .25, .5625), (.0625, .25, .5625, 1)):
        ds = 99900 * (b - a)
        h = 100 + 99900 * (a + b) / 2
        ozone_column += max(0, 1 - abs(h - 25000) / 15000) * ds
    expected = rayleigh * 8000 * math.exp(-100 / 8000) + 4.440e-6 * 1200 * math.exp(-100 / 1200) + ozone * ozone_column
    assert math.isclose(actual[channel], expected, rel_tol=3e-4), (actual, expected)

print("Production Tyndall analytic, energy, water extinction, visibility, near/far shafts, background independence and atmospheric column checks passed:", ctx.info["GL_RENDERER"])
