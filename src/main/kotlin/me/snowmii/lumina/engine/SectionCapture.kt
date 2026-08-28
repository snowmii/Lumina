package me.snowmii.lumina.engine

import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import me.snowmii.lumina.material.PbrMaterialAtlases
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.RenderSectionRegion
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.core.BlockPos
import java.nio.ByteOrder

private const val SECTION_SIZE = 16
private const val SECTION_VOLUME = SECTION_SIZE * SECTION_SIZE * SECTION_SIZE

/**
 * One mesh scan of a compiled section, shared by [RayScene] and [HardwareRayScene].
 *
 * [packed] and [emissives] are freshly allocated and may be retained. [cells] is borrowed
 * from per-thread scratch and is only valid until the next [captureSectionMeshes] call on
 * the same thread — consumers that keep it must copy.
 */
internal class SectionCapture(
    val cells: ByteArray,
    val packed: PackedTriangles,
    val emissives: PackedTriangles,
)

private class CaptureScratch {
    val builder = PackedTrianglesBuilder()
    val cells = ByteArray(SECTION_VOLUME)
    val occupied = ByteArray(SECTION_VOLUME)
    val emission = FloatArray(SECTION_VOLUME)
    val quadVertices = FloatArray(12)
    val quadUvs = FloatArray(8)
    val quadColors = FloatArray(12)
}

/** Per-worker scratch — SectionCompiler captures on ForkJoin threads. */
private val captureScratch = ThreadLocal.withInitial { CaptureScratch() }

/** Scan block states and walk the compiled quads once; both ray scenes repack from this. */
internal fun captureSectionMeshes(
    region: RenderSectionRegion,
    origin: BlockPos,
    results: SectionCompiler.Results,
): SectionCapture {
    val scratch = captureScratch.get()
    scanSection(scratch, region, origin)
    val builder = scratch.builder
    builder.reset()
    walkMeshQuads(scratch, results) { opaque, translucent, vertices, uvs, colors ->
        val cellIndex = Triangle.emissiveCellIndex(
            vertices, opaque, translucent, scratch.cells, scratch.occupied, scratch.emission,
        )
        val pbrLevel = PbrMaterialAtlases.emissionStrength(uvs)
        val lightLevel = normalizedLightLevel(pbrLevel, scratch.emission[cellIndex])
        builder.appendTri(vertices, uvs, colors, 0, 1, 2, opaque, translucent, lightLevel, cellIndex)
        builder.appendTri(vertices, uvs, colors, 2, 3, 0, opaque, translucent, lightLevel, cellIndex)
    }
    return SectionCapture(scratch.cells, builder.buildHw(), builder.buildEmissive())
}

private fun scanSection(scratch: CaptureScratch, region: RenderSectionRegion, origin: BlockPos) {
    val cells = scratch.cells
    val occupied = scratch.occupied
    val emissionLevels = scratch.emission
    cells.fill(0)
    occupied.fill(0)
    emissionLevels.fill(0f)
    val pos = BlockPos.MutableBlockPos()
    for (z in 0 until SECTION_SIZE) {
        for (y in 0 until SECTION_SIZE) {
            for (x in 0 until SECTION_SIZE) {
                pos.setWithOffset(origin, x, y, z)
                val state = region.getBlockState(pos)
                val cell = x + y * SECTION_SIZE + z * SECTION_SIZE * SECTION_SIZE
                if (state.isSolidRender) cells[cell] = 1
                if (!state.isAir) occupied[cell] = 1
                emissionLevels[cell] = state.lightEmission.toFloat()
            }
        }
    }
}

private inline fun walkMeshQuads(
    scratch: CaptureScratch,
    results: SectionCompiler.Results,
    block: (
        opaque: Boolean,
        translucent: Boolean,
        vertices: FloatArray,
        uvs: FloatArray,
        colors: FloatArray,
    ) -> Unit,
) {
    for (layer in arrayOf(ChunkSectionLayer.SOLID, ChunkSectionLayer.CUTOUT, ChunkSectionLayer.TRANSLUCENT)) {
        val mesh = results.renderedLayers[layer] ?: continue
        val draw = mesh.drawState()
        if (draw.primitiveTopology() != PrimitiveTopology.QUADS) continue
        val position = draw.format().getElement("Position") ?: continue
        val color = draw.format().getElement("Color") ?: continue
        val uv = draw.format().getElement("UV0") ?: continue
        val buffer = mesh.vertexBuffer().duplicate().order(ByteOrder.nativeOrder())
        val stride = draw.format().vertexSize
        val vertices = scratch.quadVertices
        val uvs = scratch.quadUvs
        val colors = scratch.quadColors
        val opaque = layer == ChunkSectionLayer.SOLID
        val translucent = layer == ChunkSectionLayer.TRANSLUCENT
        for (quad in 0 until draw.vertexCount() / 4) {
            for (vertex in 0 until 4) {
                val vertexOffset = (quad * 4 + vertex) * stride
                val positionOffset = buffer.position() + position.offset() + vertexOffset
                vertices[vertex * 3] = buffer.getFloat(positionOffset)
                vertices[vertex * 3 + 1] = buffer.getFloat(positionOffset + 4)
                vertices[vertex * 3 + 2] = buffer.getFloat(positionOffset + 8)
                val uvOffset = buffer.position() + uv.offset() + vertexOffset
                uvs[vertex * 2] = buffer.getFloat(uvOffset)
                uvs[vertex * 2 + 1] = buffer.getFloat(uvOffset + 4)
                val colorOffset = buffer.position() + color.offset() + vertexOffset
                colors[vertex * 3] = (buffer.get(colorOffset).toInt() and 0xFF) / 255f
                colors[vertex * 3 + 1] = (buffer.get(colorOffset + 1).toInt() and 0xFF) / 255f
                colors[vertex * 3 + 2] = (buffer.get(colorOffset + 2).toInt() and 0xFF) / 255f
            }
            block(opaque, translucent, vertices, uvs, colors)
        }
    }
}
