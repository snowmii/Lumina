#ifndef LUMINA_GI_STORAGE_GLSL
#define LUMINA_GI_STORAGE_GLSL
// Separate, tightly packed vec4 arrays for reconstruction scratch and screen sunlight.
const uint LUMINA_GI_ROWS = 1u;
const uint LUMINA_SCRATCH_ROW = 0u;
const uint LUMINA_DIRECT_ROW = 0u;
uint luminaScratchRow(uint pixel) { return pixel * LUMINA_GI_ROWS + LUMINA_SCRATCH_ROW; }
uint luminaDirectBase(uint pixel) { return (pixel * LUMINA_GI_ROWS + LUMINA_DIRECT_ROW) * 4u; }
#endif
