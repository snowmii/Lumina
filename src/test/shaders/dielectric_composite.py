"""Run the native post-RR shader: add the HDR layer before nonlinear tone mapping."""
from pathlib import Path
import struct
import sys

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / 'build/sky-test-python'))
import moderngl

native = ROOT.parent / 'mc-dlss/streamline/native'
source = (native / 'mc_dlss_tonemap.comp').read_text(encoding="utf-8")
source = source.replace('#version 450', '#version 430').replace('#extension GL_GOOGLE_include_directive : require', '')
source = source.replace('#include "highlight_compression.glsl"', (native / 'highlight_compression.glsl').read_text(encoding="utf-8"))
source = source.replace('set = 0, ', '').replace('layout(push_constant)', 'layout(std140, binding = 3)')
ctx = moderngl.create_standalone_context(require=430)
program = ctx.compute_shader(source)
output = ctx.texture((2, 2), 4, dtype='f1')
output.bind_to_image(1)
base = ctx.texture((2, 2), 4, dtype='f4')
layer = ctx.texture((1, 1), 4, dtype='f4')
base.use(0)
layer.use(2)
settings = ctx.buffer(reserve=16)
settings.bind_to_uniform_block(3)

def render(background, reflection, enabled):
    base.write(struct.pack('16f', *(background + (1.,)) * 4))
    layer.write(struct.pack('4f', *reflection, 1.))
    settings.write(struct.pack('iifi', 2, 2, 1., int(enabled)))
    program.run()
    ctx.memory_barrier()
    return output.read()

for bg, refl in (((.1, .2, .3), (.05, .1, .2)), ((2., 4., 8.), (1., 2., 3.)), ((0., 0., 0.), (.9, .1, .3))):
    combined = render(bg, refl, True)
    reference = render(tuple(a+b for a,b in zip(bg,refl)), (0.,0.,0.), False)
    assert combined == reference, 'The reflection must be composited in linear HDR before tone mapping'
    assert render(bg, refl, False) == render(bg, (0.,0.,0.), False), 'Disabled layer must not leak between frames'
print('Post-RR GPU composite: HDR addition, resolution mapping, and disabled-layer cases passed')
