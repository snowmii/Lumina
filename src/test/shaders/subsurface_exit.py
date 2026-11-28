"""Exercise the production Burley walk against analytic snow-layer surfaces."""
from pathlib import Path
import math
import re
import struct
import sys

ROOT = Path(__file__).resolve().parents[3]
try:
    import moderngl
except ImportError:
    sys.path.insert(0, str(ROOT / "build/sky-test-python"))
    import moderngl

SHADERS = ROOT / "src/main/resources/assets/lumina/shaders/include"
query = (SHADERS / "rt_query.glsl").read_text(encoding="utf-8")
bsdf = (SHADERS / "bsdf.glsl").read_text(encoding="utf-8")
epsilon = re.search(r"const float LUMINA_RAY_ORIGIN_EPSILON = .*?;", query)[0]
pi = re.search(r"^#define LUMINA_BSDF_PI .+$", bsdf, re.MULTILINE)[0]
basis = bsdf[bsdf.index("void luminaOrthonormalBasis("):bsdf.index("vec3 luminaToWorld(")]
walk = query[query.index("float luminaSampleBurleyRadius("):query.index("\n#endif", query.index("bool luminaTraceSubsurfaceWalk("))]

fixture = """
layout(local_size_x = 1) in;
layout(std430, binding = 0) buffer Results { vec4 results[]; };

float luminaNextFloat(inout uint seed) {
    bool corner = gl_GlobalInvocationID.x == 3u;
    float samples[3] = float[3](0.74, corner ? 0.5 : 0.25, corner ? 0.77 : 0.1);
    return samples[seed++];
}

bool luminaSssSolidQuery(vec3 origin, vec3 direction, float maxDist, bool boundaryProbe,
    out float hitT, out vec3 hitNormal, out bool hitHasSss) {
    uint scenario = gl_GlobalInvocationID.x;
    int boxes = scenario == 1u || scenario == 2u ? 2 : 1;
    hitT = maxDist;
    hitHasSss = false;
    for (int box = 0; box < boxes; ++box) {
        vec3 lo = vec3(box == 0 ? 0.0 : 1.025, scenario == 2u && box == 1 ? 0.15 : 0.0, 0.0);
        vec3 hi = vec3(scenario == 0u || box == 1 ? 2.0 : 1.0,
            scenario == 2u && box == 1 ? 0.2 : 0.125, 1.0);
        for (int axis = 0; axis < 3; ++axis) {
            if (abs(direction[axis]) < 1e-6) continue;
            for (int face = 0; face < 2; ++face) {
                if (scenario == 2u && (axis != 1 || face == 0)) continue;
                float facing = face == 0 ? -1.0 : 1.0;
                if (!boundaryProbe && facing * direction[axis] >= 0.0) continue;
                float t = ((face == 0 ? lo[axis] : hi[axis]) - origin[axis]) / direction[axis];
                if (t < 0.0 || t >= hitT) continue;
                vec3 p = origin + direction * t;
                p[axis] = clamp(p[axis], lo[axis], hi[axis]);
                if (any(lessThan(p, lo)) || any(greaterThan(p, hi))) continue;
                hitT = t;
                hitHasSss = true;
                hitNormal = vec3(0.0);
                hitNormal[axis] = facing;
            }
        }
    }
    return hitHasSss;
}
"""

main = """
void main() {
    uint scenario = gl_GlobalInvocationID.x;
    uint seed = 0u;
    vec3 exitPos, exitNormal;
    bool moved = luminaTraceSubsurfaceWalk(vec3(0.94, 0.125, 0.5), vec3(0.0, 1.0, 0.0),
        0.1, seed, exitPos, exitNormal);
    results[scenario * 2u] = vec4(exitPos, moved ? 1.0 : 0.0);
    results[scenario * 2u + 1u] = vec4(exitNormal, float(seed));
}
"""


def close(actual, expected):
    return all(math.isclose(a, e, abs_tol=1e-6) for a, e in zip(actual, expected, strict=True))


ctx = moderngl.create_standalone_context(require=430)
program = ctx.compute_shader("\n".join(("#version 430", epsilon, pi, basis, fixture, walk, main)))
out = ctx.buffer(reserve=4 * 32)
out.bind_to_storage_buffer(0)
program.run(4)
adjacent, adjacent_normal, separated, separated_normal, raised, raised_normal, corner, corner_normal = (
    struct.iter_unpack("4f", out.read())
)
assert adjacent[0] > 1.0 and adjacent[3] == 1.0, adjacent
assert close(adjacent_normal[:3], (0, 1, 0)), adjacent_normal
for gap, normal in ((separated, separated_normal), (raised, raised_normal)):
    assert close(gap, (0.94, 0.125, 0.5, 0)), gap
    assert close(normal[:3], (0, 1, 0)), normal
assert close((corner[0], corner[3]), (1, 1)) and 0.0 < corner[1] < 0.125, corner
assert close(corner_normal[:3], (1, 0, 0)), corner_normal
print("Production SSS probe passed adjacent snow, two air gaps, and connected corner cases")
