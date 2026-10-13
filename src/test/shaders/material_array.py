"""GPU comparison of array material decoding/filtering with Minecraft's 2D sampling."""
from pathlib import Path
import re
import struct
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "build/sky-test-python"))
import moderngl

SHADERS = ROOT / "src/main/resources/assets/lumina/shaders/include"
version = re.search(r"^minecraft_version=(.*)$", (ROOT / "gradle.properties").read_text(encoding="utf-8"), re.M)[1]
jar_dir = Path.home() / ".gradle/caches/fabric-loom/minecraftMaven/net/minecraft/minecraft-merged-deobf" / version
with zipfile.ZipFile(jar_dir / f"minecraft-merged-deobf-{version}.jar") as jar:
    vanilla_sampling = jar.read("assets/minecraft/shaders/include/texture_sampling.glsl").decode()


def expand(source):
    return re.sub(r'#include ["<](?:lumina:)?([^">]+)[">]',
                  lambda m: expand((SHADERS / m[1]).read_text(encoding="utf-8")), source)


ctx = moderngl.create_standalone_context(require=430)
header = """#version 430
#define LUMINA_FILTERED_MATERIAL
uniform int UseRgss;
uniform float uvScale;
uniform int selectedLayer;
uniform sampler2D normalReference, specularReference, propertiesReference;
layout(location=0) out vec4 sampled;
layout(location=1) out vec4 expected;
""" + vanilla_sampling + expand((SHADERS / "material.glsl").read_text(encoding="utf-8"))
header += expand((SHADERS / "raster_sampling.glsl").read_text(encoding="utf-8"))
body = """
vec4 referenceSample(sampler2D source, vec2 uv, vec2 pixelSize) {
    if (LuminaRelief.w == 0.0) return UseRgss == 1 ? sampleRGSS(source, uv, pixelSize) : sampleNearest(source, uv, pixelSize);
    return luminaSampleTerrain(source, uv, pixelSize, UseRgss == 1);
}
void main() {
    vec2 uv = gl_FragCoord.xy / 16.0 * uvScale + vec2(0.031, 0.047);
    vec2 pixelSize = vec2(1.0 / 32.0);
    if (selectedLayer >= 0) {
        vec4 l0, l1, l2;
        luminaSampleMaterialLayers(LuminaMaterials, uv, pixelSize, UseRgss == 1, l0, l1, l2);
        sampled = selectedLayer == 0 ? l0 : (selectedLayer == 1 ? l1 : l2);
        if (selectedLayer == 0) expected = UseRgss == 1 ? sampleRGSS(normalReference, uv, pixelSize) : sampleNearest(normalReference, uv, pixelSize);
        if (selectedLayer == 1) expected = UseRgss == 1 ? sampleRGSS(specularReference, uv, pixelSize) : sampleNearest(specularReference, uv, pixelSize);
        if (selectedLayer == 2) expected = UseRgss == 1 ? sampleRGSS(propertiesReference, uv, pixelSize) : sampleNearest(propertiesReference, uv, pixelSize);
    } else {
        LuminaMaterial a = luminaMaterialAtFiltered(uv, pixelSize);
        LuminaMaterial b = luminaDecodeMaterial(
            referenceSample(normalReference, uv, pixelSize),
            referenceSample(specularReference, uv, pixelSize),
            referenceSample(propertiesReference, uv, pixelSize));
        sampled = vec4(length(a.tangentNormal - b.tangentNormal), abs(a.ambientOcclusion - b.ambientOcclusion),
            length(a.specularF0 - b.specularF0), abs(a.linearRoughness - b.linearRoughness));
        sampled += vec4(abs(a.diffuseWeight - b.diffuseWeight), abs(a.emissionStrength - b.emissionStrength),
            abs(a.transmissionWeight - b.transmissionWeight), abs(a.ior - b.ior));
        sampled += vec4(a.emissionMapped == b.emissionMapped ? 0.0 : 1.0);
        expected = vec4(0.0);
    }
}
"""
program = ctx.program(vertex_shader="""#version 430
void main(){vec2 p=vec2((gl_VertexID<<1)&2,gl_VertexID&2);gl_Position=vec4(p*2-1,0,1);}
""", fragment_shader=header + body)
layers = [bytes((37 * layer + 17 * x + 11 * y + 23 * channel) % 256
               for y in range(32) for x in range(32) for channel in range(4)) for layer in range(3)]
materials = ctx.texture_array((32, 32, 3), 4, b"".join(layers))
references = [ctx.texture((32, 32), 4, pixels) for pixels in layers]
for unit, texture in enumerate([materials] + references):
    texture.build_mipmaps()
    texture.filter = (moderngl.LINEAR_MIPMAP_LINEAR, moderngl.LINEAR)
    texture.repeat_x = texture.repeat_y = False
    texture.use(unit)
for unit, name in enumerate(("LuminaMaterials", "normalReference", "specularReference", "propertiesReference")):
    program[name].value = unit
outputs = [ctx.texture((16, 16), 4, dtype="f4") for _ in range(2)]
fbo = ctx.framebuffer(outputs)
fbo.use()
vao = ctx.vertex_array(program, [])
cases = 0
for scale in (.125, .5, .75, 1., 2., 4.):
    program["uvScale"].value = scale
    for rgss in (0, 1):
        program["UseRgss"].value = rgss
        for layer in (-1, 0, 1, 2):
            program["selectedLayer"].value = layer
            vao.render(vertices=3)
            actual, expected = [struct.unpack("1024f", texture.read()) for texture in outputs]
            error = max(abs(a - b) for a, b in zip(actual, expected))
            assert error < 2e-5, (scale, rgss, layer, error)
            cases += 1
print(f"Material array: {cases} raster GPU cases preserve layer decoding, nearest/RGSS filtering and mips")

# Give each color mip a constant, distinct value. The expected level follows the
# known 4-texel/pixel footprint, independently of the production sampling helpers.
color_program = ctx.program(vertex_shader="""#version 430
void main(){vec2 p=vec2((gl_VertexID<<1)&2,gl_VertexID&2);gl_Position=vec4(p*2-1,0,1);}
""", fragment_shader=header + """
void main() {
    vec2 uv = gl_FragCoord.xy / 16.0 * 2.0;
    sampled = luminaSampleTerrain(normalReference, uv, vec2(1.0 / 32.0), UseRgss == 1);
    expected = vec4(0.0);
}
""")
mips = ctx.texture((32, 32), 4, dtype="f4")
mips.build_mipmaps()
for level in range(6):
    side = 32 >> level
    mips.write(struct.pack("4f", level / 5.0, 0.0, 0.0, 1.0) * (side * side), level=level)
mips.filter = (moderngl.LINEAR_MIPMAP_LINEAR, moderngl.LINEAR)
mips.repeat_x = mips.repeat_y = True
mips.use(1)
color_program["normalReference"].value = 1
color_program["LuminaMaterialSettings"].binding = 0
settings = ctx.buffer(reserve=16)
settings.bind_to_uniform_block(0)
color_vao = ctx.vertex_array(color_program, [])
for bias in (0.0, -1.58468075, -2.0):
    settings.write(struct.pack("4f", 0.0, 1.5, 1.0, bias))
    for rgss in (0, 1):
        color_program["UseRgss"].value = rgss
        color_vao.render(vertices=3)
        red = struct.unpack("1024f", outputs[0].read())[::4]
        target = max(0.0, 2.0 + bias) / 5.0
        # Hardware gradient LOD/interpolation has finite sub-mip precision.
        assert max(abs(value - target) for value in red) < 1e-3, (bias, rgss, target, red[0])
print("Raster mip bias: 6 GPU cases select the expected mip for gradient and explicit RGSS LOD paths")

for unit, texture in enumerate([materials] + references):
    texture.use(unit)
program["LuminaMaterialSettings"].binding = 0
program["selectedLayer"].value = -1
for bias in (-1.58468075, -2.0):
    settings.write(struct.pack("4f", 0.0, 1.5, 1.0, bias))
    for scale in (.5, 1., 4.):
        program["uvScale"].value = scale
        for rgss in (0, 1):
            program["UseRgss"].value = rgss
            vao.render(vertices=3)
            values = struct.unpack("1024f", outputs[0].read())
            assert max(abs(value) for value in values) < 2e-5, (bias, scale, rgss)
print("Biased material/color agreement: 12 GPU cases preserve decoded guides at matching LOD")
