package me.snowmii.lumina.engine

import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import me.snowmii.lumina.material.PbrMaterialAtlases
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.RenderSectionRegion
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.world.level.LightLayer
import java.nio.ByteOrder
import kotlin.math.floor

private const val SECTION_SIZE = 16
private const val SECTION_VOLUME = SECTION_SIZE * SECTION_SIZE * SECTION_SIZE

internal fun packCellLight(block: Int, sky: Int): Byte =
    ((block.coerceIn(0, 15)) or (sky.coerceIn(0, 15) shl 4)).toByte()

internal fun packBlockLight(block: Int): Byte = packCellLight(block, 0)

/**
 * One mesh scan of a compiled section for [HardwareRayScene].
 *
 * [lightCells] is freshly allocated and may be retained. [cells] is borrowed from
 * per-thread scratch until the next capture on the same thread.
 */
internal class SectionCapture(
    val epoch: Long,
    val cells: ByteArray,
    /** Vanilla BLOCK light per cell. */
    val lightCells: ByteArray,
    /** Copied face-pair visibility; never retain Minecraft's compiled mesh state. */
    val connectivity: Long,
    /** Expanded only for fluids/unsupported meshes; normal baked quads use [canonical]. */
    val fallback: PackedTriangles,
    val canonical: CanonicalCapture,
)

private class CaptureScratch {
    val cells = ByteArray(SECTION_VOLUME)
    val occupied = ByteArray(SECTION_VOLUME)
    val emission = FloatArray(SECTION_VOLUME)
    val lightCells = ByteArray(SECTION_VOLUME)
    val quadVertices = FloatArray(12)
    val quadUvs = FloatArray(8)
    val quadColors = FloatArray(12)
    val fallbackKeys = HashSet<String>()
}

/** Per-worker scratch — SectionCompiler captures on ForkJoin threads. */
private val captureScratch = ThreadLocal.withInitial { CaptureScratch() }

/** Scan block states and walk compiled quads once for hardware ray capture. */
internal fun captureSectionMeshes(
    region: RenderSectionRegion,
    origin: BlockPos,
    results: SectionCompiler.Results,
    canonical: CanonicalCapture = CanonicalCapture.EMPTY,
): SectionCapture {
    val scratch = captureScratch.get()
    scanSection(scratch, region, origin)
    val sourceCanonical = if (canonical.epoch == Long.MIN_VALUE) canonical.copy(epoch = GeometryStore.epoch()) else canonical
    val effectiveCanonical = GeometryStore.withCurrentEpoch(sourceCanonical.epoch) {
        normalizeCanonicalLighting(sourceCanonical, scratch.emission)
    } ?: CanonicalCapture(
        SectionGeometry(emptyArray(), FloatArray(0)), emptySet(), sourceCanonical.epoch, sourceCanonical.sourceRevision,
    )
    scratch.fallbackKeys.clear()
    scratch.fallbackKeys.addAll(effectiveCanonical.triangles)
    val fallbackBuilder = PackedTrianglesBuilder()
    walkMeshQuads(scratch, results) { layer, opaque, translucent, vertices, uvs, colors ->
        val cellIndex = Triangle.emissiveCellIndex(
            vertices, opaque, translucent, scratch.cells, scratch.occupied, scratch.emission,
        )
        val pbrCandidate = PbrMaterialAtlases.emissionCandidateStrength(uvs)
        val emissionLevel = normalizedLightLevel(pbrCandidate, scratch.emission[cellIndex])
        if (GeometryCapture.triangleKey(vertices, uvs, 0, 1, 2, layer) !in scratch.fallbackKeys) {
            fallbackBuilder.appendTri(vertices, uvs, colors, 0, 1, 2, opaque, translucent, emissionLevel, cellIndex)
        }
        if (GeometryCapture.triangleKey(vertices, uvs, 2, 3, 0, layer) !in scratch.fallbackKeys) {
            fallbackBuilder.appendTri(vertices, uvs, colors, 2, 3, 0, opaque, translucent, emissionLevel, cellIndex)
        }
    }
    return SectionCapture(
        effectiveCanonical.epoch, scratch.cells, scratch.lightCells.copyOf(), copyConnectivity(results),
        fallbackBuilder.buildHw(), effectiveCanonical,
    )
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

private fun normalizeCanonicalLighting(capture: CanonicalCapture, emissionLevels: FloatArray): CanonicalCapture {
    if (capture.geometry.placements.isEmpty()) return capture
    val shading = capture.geometry.shading.copyOf()
    for (placement in capture.geometry.placements) {
        val cell = canonicalCellIndex(placement.localX, placement.localY, placement.localZ)
        val primitiveCount = GeometryStore.snapshot(placement.meshId).mesh.primitiveCount
        for (primitive in 0 until primitiveCount) {
            val shade = placement.shadingOffset + (primitive shr 1) * CANONICAL_SHADING_FLOATS
            if (shading[shade] >= 0f) shading[shade] = (emissionLevels[cell] / 15f).coerceIn(0f, 1f)
        }
    }
    return capture.copy(geometry = capture.geometry.copy(shading = shading))
}

internal fun canonicalCellIndex(placementX: Float, placementY: Float, placementZ: Float): Int {
    val x = floor(placementX).toInt().coerceIn(0, SECTION_SIZE - 1)
    val y = floor(placementY).toInt().coerceIn(0, SECTION_SIZE - 1)
    val z = floor(placementZ).toInt().coerceIn(0, SECTION_SIZE - 1)
    return x + y * SECTION_SIZE + z * SECTION_SIZE * SECTION_SIZE
}

private fun scanSection(scratch: CaptureScratch, region: RenderSectionRegion, origin: BlockPos) {
    val cells = scratch.cells
    val occupied = scratch.occupied
    val emissionLevels = scratch.emission
    val lightCells = scratch.lightCells
    cells.fill(0)
    occupied.fill(0)
    emissionLevels.fill(0f)
    lightCells.fill(0)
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
                lightCells[cell] = packCellLight(
                    region.getBrightness(LightLayer.BLOCK, pos),
                    region.getBrightness(LightLayer.SKY, pos)
                )
            }
        }
    }
}

private inline fun walkMeshQuads(
    scratch: CaptureScratch,
    results: SectionCompiler.Results,
    block: (
        layer: ChunkSectionLayer,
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
            block(layer, opaque, translucent, vertices, uvs, colors)
        }
    }
}
