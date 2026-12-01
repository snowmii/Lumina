"""Execute production candidate alpha and layer acceptance on GL for every alpha byte and layer class.

Layer classes: solid, translucent (clear dielectric, whatever its subsurface bits), cutout.
The lookup runs the production geometry texture selection with OpenGL sampler bindings.
"""
import re
import struct

from glsl import function, load, moderngl

query = load("include/rt_query.glsl")
texture_flags = "\n".join(re.findall(r"^const uint LUMINA_(?:INDEXED|GRAYSCALE)_TEXTURE_FLAG = \d+u;$",
                                    query, re.MULTILINE))
lookup = texture_flags + "\n" + function(query, "vec4 luminaTextureTexel(") + function(query, "float luminaCandidateAlpha(")
atlas_hit = load("include/lumina_atlas_hit.glsl")
accept = function(atlas_hit, "bool luminaCutoutCovered(") + function(atlas_hit, "void luminaHitOpacity(vec4 texel, float layerType")
header = """#version 430
layout(local_size_x=64) in;
layout(binding=0) uniform sampler2D textures[1];
#define blockAtlas textures[0]
layout(std430,binding=0) buffer Output { vec4 results[]; };
struct LuminaGeometryInfo { uint flags; uint textureIndex; };
"""
body = """
void main() {
    uint i = gl_GlobalInvocationID.x;
    uint texel = i % 256u;
    uint cls = i / 256u;
    LuminaGeometryInfo info;
    info.flags = 0u;
    info.textureIndex = 0u;
    float alpha = luminaCandidateAlpha(info, (vec2(texel) + 0.5) / vec2(256.0, 1.0));
    float layerType = cls == 0u ? 0.0 : (cls == 2u ? 2.0 : 1.0);
    bool opaque, transmits;
    luminaHitOpacity(vec4(0.0, 0.0, 0.0, alpha), layerType, opaque, transmits);
    results[i] = vec4(alpha, float(opaque), float(transmits), float(cls));
}
"""
ctx = moderngl.create_standalone_context(require=430)
program = ctx.compute_shader(header + lookup + accept + body)
atlas = ctx.texture((256, 1), 4, bytes(v for a in range(256) for v in (127, 63, 31, a)), dtype="f1")
atlas.filter = (moderngl.NEAREST, moderngl.NEAREST)
atlas.use(0)
output = ctx.buffer(reserve=768 * 16)
output.bind_to_storage_buffer(0)
program.run(group_x=12)
ctx.memory_barrier()
results = struct.unpack("3072f", output.read())
cases = 0
for i in range(768):
    alpha, opaque, transmits, cls = results[i * 4:i * 4 + 4]
    byte = i % 256
    cls = i // 256
    expected = byte / 255
    assert abs(alpha - expected) < 1e-6, (i, alpha, expected)
    if cls == 0:
        if byte == 255:
            assert (bool(opaque), bool(transmits)) == (True, False), (cls, byte, opaque, transmits)
        elif byte == 0:
            assert (bool(opaque), bool(transmits)) == (False, False), (cls, byte, opaque, transmits)
        elif byte == 128:
            assert (bool(opaque), bool(transmits)) == (False, True), (cls, byte, opaque, transmits)
    elif cls == 1:
        assert (bool(opaque), bool(transmits)) == (False, True), (cls, byte, opaque, transmits)
    else:
        assert (bool(opaque), bool(transmits)) == (expected >= 0.5, False), (cls, byte, opaque, transmits)
    cases += 1
print(f"Opacity acceptance: {cases} GPU alpha/layer cases passed (solid, translucent, cutout)")
