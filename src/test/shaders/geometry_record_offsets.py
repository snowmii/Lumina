"""Exercise production hit/visibility lookups for mixed BLAS geometry groups on GL.

The query supplies a geometry-local primitive index. The fixture offsets the
section buffer to emulate each geometry's device address.
"""
from pathlib import Path
import math
import re
import struct
import sys

ROOT = Path(__file__).resolve().parents[3]
SHADERS = ROOT / "src/main/resources/assets/lumina/shaders"
INCLUDE = SHADERS / "include"


def function(source, signature):
    start = source.index(signature)
    end = source.index("{", start)
    depth = 1
    while depth:
        end += 1
        depth += (source[end] == "{") - (source[end] == "}")
    return source[start:end + 1]


source = (INCLUDE / "rt_query.glsl").read_text(encoding="utf-8")
fetch = function(source, "vec4 luminaTextureTexel(")
direct_atlas_fetch = re.compile(
    r"\b(?:texture(?!Size|Query)\w*|texelFetch\w*)\s*\(\s*"
    r"(?:(?:nonuniformEXT|sampler2D)\s*\(\s*)*(?:blockAtlas\b|textures\s*\[)"
)
for path in SHADERS.rglob("*"):
    if path.suffix not in (".glsl", ".comp", ".vert", ".frag"):
        continue
    shader_source = path.read_text(encoding="utf-8")
    if path == INCLUDE / "rt_query.glsl":
        shader_source = shader_source.replace(fetch, "", 1)
        shader_source = shader_source.replace(function(source, "void luminaFilterHit("), "", 1)
    elif path == INCLUDE / "nee_at_data.glsl":
        shader_source = shader_source.replace(function(shader_source, "vec3 atEmitterRadiance("), "", 1)
    assert not direct_atlas_fetch.search(shader_source), path
assert "(info.flags & LUMINA_INDEXED_TEXTURE_FLAG) == 0u" in fetch
assert "textureLod(blockAtlas, uv, lod)" in fetch
assert "textures[nonuniformEXT(index)]" in fetch
assert "(info.flags & LUMINA_GRAYSCALE_TEXTURE_FLAG) != 0u ? vec4(vec3(1.0), texel.r) : texel" in fetch
assert "luminaTextureTexel(info, uv, 0.0).a" in function(source, "float luminaCandidateAlpha(")
record_fetch = function(source, "vec4 luminaRecordTexel(")
assert "packedMaterial & 0x00FFFFFFu" in record_fetch
assert "packedMaterial >> 24u" in record_fetch
assert "uint64_t(info.fallbackRecords) + uint64_t(info.layerOffset) + uint64_t(offset)" in record_fetch
nearest = function(source, "uint luminaTraceNearest(")
assert "luminaFlagProxySlot(uint(rayQueryGetIntersectionInstanceIdEXT(query, true)))" in nearest
assert "nearest.instanceId = uint(rayQueryGetIntersectionInstanceIdEXT(query, true))" in nearest
camera = (SHADERS / "path_camera.comp").read_text()
assert "luminaTraceNearest(origin, direction, maxDist, true, hadTir, nearest)" in camera
assert "if (totalInternal) hadTir = true;" in camera
assert "LUMINA_NEAREST_INSTANCE_MASK & ~LUMINA_VIEWER_INSTANCE_MASK" in source
assert "0x1Fu | LUMINA_VIEWER_INSTANCE_MASK" in source
assert "0x5fu | LUMINA_VIEWER_INSTANCE_MASK" in (SHADERS / "include/nee_at_visibility.glsl").read_text()
for name in ("path_indirect.comp", "path_reflection.comp"):
    assert "luminaTraceNearest(origin, dir, remaining, false, nearest)" in (SHADERS / name).read_text()
assert "luminaFlagProxySlot" not in (INCLUDE / "nee_at_visibility.glsl").read_text()
texture_flags = "\n".join(re.findall(r"^const uint LUMINA_(?:INDEXED|GRAYSCALE)_TEXTURE_FLAG = \d+u;$",
                                    source, re.MULTILINE))
assert texture_flags.splitlines() == [
    "const uint LUMINA_INDEXED_TEXTURE_FLAG = 1u;",
    "const uint LUMINA_GRAYSCALE_TEXTURE_FLAG = 4u;",
]
geometry_fields = re.search(r"struct LuminaGeometryInfo\s*\{([^}]+)\}", source).group(1)
assert geometry_fields.split() == [
    "LuminaTriangleRecordBuffer", "fallbackRecords;",
    "uint", "textureIndex;",
    "uint", "layerOffset;",
    "uint", "quadCount;",
    "uint", "flags;",
]
terrain = (ROOT / "src/main/kotlin/me/snowmii/lumina/engine/accel/TerrainAccel.kt").read_text(encoding="utf-8")
for name, value in (
    ("GEOMETRY_RECORD_BYTES", 24),
    ("TERRAIN_GEOMETRIES_PER_SLOT", 2),
    ("GEOMETRY_TRIANGLES_OFFSET", 0),
    ("GEOMETRY_TEXTURE_INDEX_OFFSET", 8),
    ("GEOMETRY_LAYER_OFFSET", 12),
    ("GEOMETRY_QUAD_COUNT_OFFSET", 16),
    ("GEOMETRY_FLAGS_OFFSET", 20),
    ("INDEXED_TEXTURE_FLAG", 1),
    ("BLOCK_ATLAS_TEXTURE_INDEX", 0),
):
    assert re.search(rf"\bconst val {name} = {value}L?\b", terrain), name
assert "const val GRAYSCALE_TEXTURE_FLAG = 1 shl 2" in terrain
assert "LUMINA_SECTION_BLOCK_ENTITIES_FLAG" not in source
assert "TerrainLayout.GEOMETRY_FLAGS_OFFSET, geometry.flags)" in terrain
assert "terrainGeometryIndex(slot: Int): Int = slot * TERRAIN_GEOMETRIES_PER_SLOT" in terrain
assert "TerrainLayout.terrainGeometryIndex(index), mask" in terrain
assert "TerrainLayout.terrainGeometryIndex(terrainCount + index), feature.mask" in terrain
assert "instanceCustomIndex(geometryIndex)" in terrain
assert "TerrainLayout.GEOMETRY_LAYER_OFFSET, geometry.layerOffset)" in terrain
print("Compact geometry layout, layer stack lookup, shared texel fetch and proxy hit feedback passed")
if "--static-only" in sys.argv:
    sys.exit(0)

try:
    import moderngl
except ImportError:
    sys.path.insert(0, str(ROOT / "build/sky-test-python"))
    import moderngl

shader = """#version 430
layout(local_size_x=1) in;
layout(binding=0) uniform sampler2D textures[2];
layout(std430,binding=0) buffer Output { vec4 results[8]; };
uniform uint recordBase, primitive, quadCount, textureFlags, layerOffset;
""" + (INCLUDE / "triangle_record.glsl").read_text(encoding="utf-8") + """
layout(std430,binding=1) readonly buffer Input { LuminaTriangleRecord sourceRecords[6]; };
struct LuminaTextureLayer { vec2 uvMin, uvMax; uint textureIndex, tint; };
struct LuminaTextureLayers { uint count, hasSubstrate; LuminaTextureLayer layers[4]; };
layout(std430,binding=2) readonly buffer LayerInput { LuminaTextureLayers fixtureLayers[2]; };
struct LuminaTriangleRecordBuffer { LuminaTriangleRecord records[6]; };
struct LuminaGeometryInfo {
    LuminaTriangleRecordBuffer fallbackRecords;
    uint textureIndex, layerOffset, quadCount, flags;
};
LuminaGeometryInfo geometry[1];
#define uint64_t(value) 1u
struct Query { bool visited, committed; };
#define rayQueryEXT Query
const int sceneTlas=0;
#define LUMINA_PROFILE_BEGIN(name)
#define LUMINA_PROFILE_END(stage, name)
#define gl_RayFlagsSkipClosestHitShaderEXT 0u
#define gl_RayFlagsTerminateOnFirstHitEXT 1u
#define gl_RayFlagsCullBackFacingTrianglesEXT 2u
#define gl_RayQueryCandidateIntersectionTriangleEXT 1
#define gl_RayQueryCommittedIntersectionNoneEXT 0
const float LUMINA_RAY_T_MIN=0.0;
void rayQueryInitializeEXT(out Query q,int scene,uint flags,uint mask,vec3 origin,float near,vec3 dir,float far) {
    q.visited=false; q.committed=false;
}
bool rayQueryProceedEXT(inout Query q) { if(q.visited)return false; q.visited=true; return true; }
int rayQueryGetIntersectionTypeEXT(Query q,bool committed) { return committed ? int(q.committed) : 1; }
uint rayQueryGetIntersectionInstanceCustomIndexEXT(Query q,bool committed) { return 0u; }
uint rayQueryGetIntersectionGeometryIndexEXT(Query q,bool committed) { return 0u; }
uint rayQueryGetIntersectionPrimitiveIndexEXT(Query q,bool committed) { return primitive; }
vec2 rayQueryGetIntersectionBarycentricsEXT(Query q,bool committed) { return vec2(0); }
float rayQueryGetIntersectionTEXT(Query q,bool committed) { return 1.0; }
void rayQueryConfirmIntersectionEXT(inout Query q) { q.committed=true; }
"""
shader += texture_flags + "\n#define blockAtlas textures[0]\n"
shader += re.search(r"^const uint LUMINA_VIEWER_INSTANCE_MASK = .*?;$", source, re.MULTILINE).group(0)
shader += re.search(r"^const uint LUMINA_LAYER_STACK_BIT = .*?;$", source, re.MULTILINE).group(0)
shader += fetch.replace(
    "nonuniformEXT(sampler2D(textures[nonuniformEXT(index)], tracerTextureSampler))", "textures[index]"
)
shader += function(source, "bool luminaHasTextureLayers(")
shader += function(source, "uint luminaRecordMaterialFlags(")
shader += function(source, "vec4 luminaBlendTextureLayers(")
stack_bytes = struct.calcsize("<2I") + 4 * struct.calcsize("<4f2I")
shader += re.sub(r"LuminaTextureLayers\(uint64_t\(info\.fallbackRecords\).*?;",
                 f"fixtureLayers[offset / {stack_bytes}u];", record_fetch)
atlas_hit = (INCLUDE / "lumina_atlas_hit.glsl").read_text(encoding="utf-8")
shader += re.search(r"^const float LUMINA_FEATURE_OPAQUE_ALPHA = .*?;$", atlas_hit, re.MULTILINE).group(0) + "\n"
shader += function(atlas_hit, "bool luminaCutoutCovered(")
shader += function(atlas_hit, "void luminaHitOpacity(vec4 texel, float layerType")
shader += function(source, "LuminaTriangleRecord luminaLoadTriangleRecord(")
shader += function(source, "LuminaTriangle luminaLoadTriangle(LuminaGeometryInfo")
visibility = (INCLUDE / "nee_at_visibility.glsl").read_text(encoding="utf-8")
shader += function(visibility, "bool atCandidateBlocks(")
shader += function(visibility, "vec3 atTransmittance(")
shader = shader.replace("0ul", "0u")
shader += """
void main() {
    geometry[0].quadCount=quadCount;
    geometry[0].textureIndex=0u;
    geometry[0].layerOffset=layerOffset;
    geometry[0].flags=textureFlags;
    for(uint i=0u;i+recordBase<6u;i++) geometry[0].fallbackRecords.records[i]=sourceRecords[recordBase+i];
    LuminaTriangle hit=luminaLoadTriangle(geometry[0],primitive);
    uvec4 uvFlags=luminaLoadTriangleRecord(geometry[0],primitive).uvFlags;
    vec2 uv=luminaRecordBarycentricUv(uvFlags,vec2(0));
    results[0]=vec4(hit.uv0,float(hit.layer),hit.emissionLevel);
    results[1]=vec4(uv,float(luminaRecordLayer(uvFlags)),hit.handedness);
    results[2]=vec4(atTransmittance(vec3(0),vec3(0,1,0),10.0),0.0);
    results[3]=vec4(hit.normal,0.0);
    results[4]=hit.rainReach;
    results[5]=vec4(hit.uv1,hit.uv2);
    results[6]=vec4(float(hit.secondTri),luminaQuadRainReach(hit,vec2(0)),0.0,0.0);
    results[7]=luminaRecordTexel(geometry[0], luminaLoadTriangleRecord(geometry[0],primitive).frame.y, uv, 0.0);
}
"""

ctx = moderngl.create_standalone_context(require=430)
program = ctx.compute_shader(shader)
texels = [v for i in range(6) for v in (1., 1., 1., 0. if i % 3 == 2 else 1.)]
atlas = ctx.texture((6, 1), 4, struct.pack("24f", *texels), dtype="f4")
atlas.filter = (moderngl.NEAREST, moderngl.NEAREST)
atlas.use(0)
own_texture = ctx.texture((6, 1), 4, struct.pack("24f", *([1.] * 24)), dtype="f4")
own_texture.filter = (moderngl.NEAREST, moderngl.NEAREST)
own_texture.use(1)
output = ctx.buffer(reserve=8 * struct.calcsize("4f"))
output.bind_to_storage_buffer(0)
normals = ((1, 0, 0), (-1, 0, 0), (0, 1, 0), (0, -1, 0), (0, 0, 1), (0, 0, -1))
oct_normals = (0x7FFF, 0x8001, 0x7FFF0000, 0x80010000, 0, 0x7FFF7FFF)
uv_scale = 1 << 15
uv_codes = [round((i + .5) / 6 * uv_scale) for i in range(6)]
rain = (3, 7, 11, 15)
rain_flags = sum(value << (16 + 4 * corner) for corner, value in enumerate(rain))
records = bytearray()
du = uv_scale // 64
for i, u in enumerate(uv_codes):
    v0 = (uv_scale // 2) << 16
    v1 = (uv_scale * 3 // 4) << 16
    uv0, uv1, uv2 = u | v0, (u + du) | v0, (u + du) | v1
    emission = struct.unpack("<I", struct.pack("<f", -i - .5))[0]
    records.extend(struct.pack("<8I", uv0, uv1, uv2, rain_flags | i % 3, oct_normals[i], 1, 0xFFFFFFFF, emission))
record_buffer = ctx.buffer(records)
record_buffer.bind_to_storage_buffer(1)
layer_buffer = ctx.buffer(reserve=2 * stack_bytes)
layer_buffer.bind_to_storage_buffer(2)
program["layerOffset"].value = 0
cases = 0
for texture_flags in (0, 1):
    program["textureFlags"].value = texture_flags
    for base, quads in ((0, 0), (1, 0), (3, 0), (0, 2), (1, 1), (3, 3)):
        for primitive in range(6 - base + quads):
            program["recordBase"].value = base
            program["quadCount"].value = quads
            program["primitive"].value = primitive
            program.run()
            ctx.memory_barrier()
            values = struct.unpack("32f", output.read())[:28]
            paired = primitive < 2 * quads
            second = paired and primitive % 2 == 1
            index = base + (primitive // 2 if paired else primitive - quads)
            u = uv_codes[index] / uv_scale
            right = u + du / uv_scale
            coords = (right, .75, u, .75, u, .5) if second else (u, .5, right, .5, right, .75)
            expected = (*coords[:2], index % 3, -index - .5,
                        *coords[:2], index % 3, 1,
                        *([float(texture_flags == 0 and index % 3 == 2)] * 3), 0,
                        *normals[index], 0, *(value / 15 for value in rain),
                        *coords[2:], float(second), rain[2 if second else 0] / 15, 0, 0)
            assert all(math.isclose(a, b, abs_tol=1e-6) for a, b in zip(values, expected)), (base, quads, primitive, values, expected)
            cases += 1

program["primitive"].value = 0
program["recordBase"].value = 0
program["quadCount"].value = 0
program["textureFlags"].value = 1
for layer_type, vertex_alpha, expected in ((1, 127, 0.), (1, 64, 1.), (1, 25, 1.), (2, 127, 1.), (2, 128, 0.)):
    glyph_words = struct.unpack_from("<8I", records)
    record_buffer.write(struct.pack("<8I", *glyph_words[:3], rain_flags | layer_type,
                                    glyph_words[4], 1 | (2 << 24), (vertex_alpha << 24) | 0xFFFFFF, 0))
    program.run()
    ctx.memory_barrier()
    visibility_rgb = struct.unpack("32f", output.read())[8:11]
    assert visibility_rgb == (expected,) * 3, (layer_type, vertex_alpha, visibility_rgb)
    cases += 1
record_buffer.write(records)

def layer(cell, texture_index, tint):
    return struct.pack("<4f2I", cell / 6, 0, (cell + 1) / 6, 1, texture_index, tint)


cloth = layer(0, 0, 0xFFFFFFFF)
red = layer(0, 1, 0xFF0000FF)
blue = layer(2, 1, 0xFFFF0000)
green = layer(4, 1, 0xFF00FF00)
header = struct.pack("<2I", 4, 1)
layer_buffer.write(header + cloth + red + blue + green + header + cloth + red + green + blue)
pattern_texels = [v for alpha in (1., 0., .5, 0., .25, 0.) for v in (1., 1., 1., alpha)]
own_texture.write(struct.pack("24f", *pattern_texels))
program["primitive"].value = 0
program["recordBase"].value = 0
program["quadCount"].value = 0
program["layerOffset"].value = 6 * struct.calcsize("<8I")
for offset, expected in ((0, (.375, .25, .375, 1.)), (stack_bytes, (.375, .125, .5, 1.))):
    record_buffer.write(struct.pack("<I", 0x80000000 | offset), offset=5 * struct.calcsize("<I"))
    program.run()
    ctx.memory_barrier()
    actual = struct.unpack("32f", output.read())[28:]
    assert all(math.isclose(a, b, abs_tol=1e-6) for a, b in zip(actual, expected)), (actual, expected)
print(f"Geometry record offsets and ordered banner blends: {cases + 2} GPU cases passed")
