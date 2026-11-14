package me.snowmii.lumina.engine.geometry

import me.snowmii.lumina.LuminaConfig
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import me.snowmii.lumina.engine.material.PbrMaterialAtlases
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.RenderSectionRegion
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.client.renderer.block.BlockAndTintGetter
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.StainedGlassBlock
import net.minecraft.world.level.block.TintedGlassBlock
import net.minecraft.world.level.block.TransparentBlock
import net.minecraft.world.level.block.state.BlockState
import java.nio.ByteOrder

private const val SECTION_SIZE = 16

class SectionCapture(
    val epoch: Long,
    val connectivity: Long,
    val fallback: PackedTriangles,
    val canonical: CanonicalCapture,
    val mediumCells: IntArray? = null,
)

internal const val MEDIUM_CELLS_SPAN = SECTION_SIZE + 2
private const val MEDIUM_CELLS_PER_WORD = 6
private const val MEDIUM_CELL_BITS = 5
internal const val MEDIUM_CELLS_WORDS =
    (MEDIUM_CELLS_SPAN * MEDIUM_CELLS_SPAN * MEDIUM_CELLS_SPAN + MEDIUM_CELLS_PER_WORD - 1) / MEDIUM_CELLS_PER_WORD

private const val CELL_AIR = 0
private const val CELL_WATER = 1
private const val CELL_GLASS = 2
private const val CELL_OTHER = 31

private fun mediumCell(state: BlockState): Int = when (val block = state.block) {
    Blocks.WATER -> CELL_WATER
    is StainedGlassBlock -> CELL_GLASS + 1 + block.color.id
    is TintedGlassBlock -> CELL_OTHER
    is TransparentBlock -> CELL_GLASS
    else -> if (state.isAir) CELL_AIR else CELL_OTHER
}

private fun mediumCells(region: BlockAndTintGetter, origin: BlockPos): IntArray {
    val words = IntArray(MEDIUM_CELLS_WORDS)
    val pos = BlockPos.MutableBlockPos()
    for (y in -1..SECTION_SIZE) for (z in -1..SECTION_SIZE) for (x in -1..SECTION_SIZE) {
        val code = mediumCell(region.getBlockState(pos.set(origin.x + x, origin.y + y, origin.z + z)))
        val index = ((y + 1) * MEDIUM_CELLS_SPAN + (z + 1)) * MEDIUM_CELLS_SPAN + (x + 1)
        val word = index / MEDIUM_CELLS_PER_WORD
        words[word] = words[word] or (code shl ((index % MEDIUM_CELLS_PER_WORD) * MEDIUM_CELL_BITS))
    }
    return words
}

private class CaptureScratch {
    val quadVertices = FloatArray(12)
    val quadUvs = FloatArray(8)
    val quadColors = FloatArray(12)
    val builder = PackedTrianglesBuilder()
    val emitters = EmitterCells()
    val pos = BlockPos.MutableBlockPos()
}

private val captureScratch = ThreadLocal.withInitial { CaptureScratch() }
private val TARGET_LAYERS = arrayOf(ChunkSectionLayer.SOLID, ChunkSectionLayer.CUTOUT, ChunkSectionLayer.TRANSLUCENT)

fun interface SectionQuadConsumer {
    fun accept(layer: ChunkSectionLayer, vertices: FloatArray, uvs: FloatArray, colors: FloatArray, emission: Int): Boolean
}

internal const val THIN_SHEET_UV2_BIT = 1

fun emptySectionCapture(epoch: Long, sourceRevision: Long): SectionCapture = SectionCapture(
    epoch, (1L shl (Direction.entries.size * Direction.entries.size)) - 1,
    PackedTriangles.EMPTY, CanonicalCapture.EMPTY.copy(epoch = epoch, sourceRevision = sourceRevision),
)

fun captureSectionQuads(
    region: BlockAndTintGetter,
    origin: BlockPos,
    epoch: Long,
    sourceRevision: Long,
    connectivity: Long,
    publish: (SectionCapture) -> Unit,
    walkQuads: (SectionQuadConsumer) -> Unit,
) {
    val scratch = captureScratch.get()
    val builder = scratch.builder
    val emitters = scratch.emitters
    builder.clear()
    emitters.clear()
    var hasTranslucent = false
    walkQuads(SectionQuadConsumer { layer, vertices, uvs, colors, meshEmission ->
        val opaque = layer == ChunkSectionLayer.SOLID
        val translucent = layer == ChunkSectionLayer.TRANSLUCENT
        hasTranslucent = hasTranslucent || translucent
        val cell = EmissiveCellResolver.cellIndexFromQuad(vertices)
        val mapped = PbrMaterialAtlases.emissionMapped(uvs)
        val emission = if (meshEmission > 0 || mapped) 1f else 0f
        if (emission != 0f) emitters.add(cell, meshEmission / 15f, quadArea(vertices),
            PbrMaterialAtlases.emissiveCoverage(uvs), quadOnCellBoundary(vertices))
        if (translucent &&
            (PbrMaterialAtlases.isWater(uvs[0], uvs[1]) || PbrMaterialAtlases.isWater(uvs[4], uvs[5]))) {
            colors.fill(1f)
        }
        val cutout = layer == ChunkSectionLayer.CUTOUT
        val thin = isThinSheet(region, origin, vertices, scratch.pos)
        builder.appendTri(vertices, uvs, colors, 0, 1, 2, opaque, translucent, emission, cell, cutout, thin)
        builder.appendTri(vertices, uvs, colors, 2, 3, 0, opaque, translucent, emission, cell, cutout, thin)
        thin
    })
    builder.resolveEmission(emitters::emission)
    publish(SectionCapture(epoch, connectivity, builder.borrowHw(),
        CanonicalCapture.EMPTY.copy(epoch = epoch, sourceRevision = sourceRevision),
        if (hasTranslucent) mediumCells(region, origin) else null))
}

private fun isThinSheet(
    region: BlockAndTintGetter,
    origin: BlockPos,
    vertices: FloatArray,
    pos: BlockPos.MutableBlockPos,
): Boolean {
    val x = EmissiveCellResolver.blockBehindQuad(vertices, 0)
    val y = EmissiveCellResolver.blockBehindQuad(vertices, 1)
    val z = EmissiveCellResolver.blockBehindQuad(vertices, 2)
    if (x !in -1..SECTION_SIZE || y !in -1..SECTION_SIZE || z !in -1..SECTION_SIZE) return false
    return !region.getBlockState(pos.set(origin.x + x, origin.y + y, origin.z + z)).canOcclude()
}

fun captureSectionMeshes(
    region: RenderSectionRegion,
    origin: BlockPos,
    results: SectionCompiler.Results,
    canonical: CanonicalCapture = CanonicalCapture.EMPTY,
    publish: (SectionCapture) -> Unit,
) {
    val sourceCanonical = if (canonical.epoch == Long.MIN_VALUE) canonical.copy(epoch = GeometryStore.epoch()) else canonical
    if (results.renderedLayers.isEmpty()) {
        publish(SectionCapture(
            sourceCanonical.epoch, copyConnectivity(results),
            PackedTriangles.EMPTY, CanonicalCapture.EMPTY.copy(epoch = sourceCanonical.epoch, sourceRevision = sourceCanonical.sourceRevision),
        ))
        return
    }
    captureSectionQuads(region, origin, sourceCanonical.epoch, sourceCanonical.sourceRevision,
        copyConnectivity(results), publish) { consumer ->
        walkMeshQuads(results) { layer, _, _, vertices, uvs, colors, emission ->
            consumer.accept(layer, vertices, uvs, colors, emission)
        }
    }
}

private fun copyConnectivity(results: SectionCompiler.Results): Long {
    var bits = 0L
    for (from in Direction.entries) for (to in Direction.entries) {
        if (results.visibilitySet.visibilityBetween(from, to)) {
            bits = bits or (1L shl (from.ordinal * Direction.entries.size + to.ordinal))
        }
    }
    return bits
}

internal fun walkMeshQuads(
    results: SectionCompiler.Results,
    block: (
        layer: ChunkSectionLayer,
        opaque: Boolean,
        translucent: Boolean,
        vertices: FloatArray,
        uvs: FloatArray,
        colors: FloatArray,
        emission: Int,
    ) -> Boolean,
) {
    val scratch = captureScratch.get()
    for (layer in TARGET_LAYERS) {
        val mesh = results.renderedLayers[layer] ?: continue
        val draw = mesh.drawState()
        if (draw.primitiveTopology() != PrimitiveTopology.QUADS) continue
        val position = draw.format().getElement("Position") ?: continue
        val color = draw.format().getElement("Color") ?: continue
        val uv = draw.format().getElement("UV0") ?: continue
        val light = draw.format().getElement("UV2")
        val buffer = mesh.vertexBuffer().duplicate().order(ByteOrder.nativeOrder())
        val stride = draw.format().vertexSize
        val vertices = scratch.quadVertices
        val uvs = scratch.quadUvs
        val colors = scratch.quadColors
        val opaque = layer == ChunkSectionLayer.SOLID
        val translucent = layer == ChunkSectionLayer.TRANSLUCENT
        for (quad in 0..<draw.vertexCount() / 4) {
            var emission = 0
            for (vertex in 0..<4) {
                val vertexOffset = (quad * 4 + vertex) * stride
                if (light != null) {
                    emission = maxOf(emission, buffer.getShort(buffer.position() + light.offset() + vertexOffset).toInt() and 0xF)
                }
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
            if (block(layer, opaque, translucent, vertices, uvs, colors, emission) && light != null) {
                for (vertex in 0..<4) {
                    val at = buffer.position() + light.offset() + (quad * 4 + vertex) * stride + 2
                    buffer.putShort(at, (buffer.getShort(at).toInt() or THIN_SHEET_UV2_BIT).toShort())
                }
            }
        }
    }
}
