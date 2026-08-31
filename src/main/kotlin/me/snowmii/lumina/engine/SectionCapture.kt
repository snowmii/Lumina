package me.snowmii.lumina.engine

import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import me.snowmii.lumina.material.PbrMaterialAtlases
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.RenderSectionRegion
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.core.BlockPos
import java.nio.ByteOrder
import kotlin.math.floor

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
    val epoch: Long,
    val cells: ByteArray,
    /** Full expanded payload retained for software renderer. */
    val packed: PackedTriangles,
    /** Expanded only for fluids/unsupported meshes; normal baked quads use [canonical]. */
    val fallback: PackedTriangles,
    val emissives: PackedTriangles,
    val canonical: CanonicalCapture,
)

private class CaptureScratch {
    val builder = PackedTrianglesBuilder()
    val cells = ByteArray(SECTION_VOLUME)
    val occupied = ByteArray(SECTION_VOLUME)
    val emission = FloatArray(SECTION_VOLUME)
    val quadVertices = FloatArray(12)
    val quadUvs = FloatArray(8)
    val quadColors = FloatArray(12)
    val fallbackKeys = HashSet<String>()
}

/** Per-worker scratch — SectionCompiler captures on ForkJoin threads. */
private val captureScratch = ThreadLocal.withInitial { CaptureScratch() }

/** Scan block states and walk the compiled quads once; both ray scenes repack from this. */
internal fun captureSectionMeshes(
    region: RenderSectionRegion,
    origin: BlockPos,
    results: SectionCompiler.Results,
    canonical: CanonicalCapture = CanonicalCapture.EMPTY,
): SectionCapture {
    val scratch = captureScratch.get()
    scanSection(scratch, region, origin)
    val builder = scratch.builder
    builder.reset()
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
        val lightLevel = normalizedLightLevel(pbrCandidate, scratch.emission[cellIndex])
        builder.appendTri(vertices, uvs, colors, 0, 1, 2, opaque, translucent, lightLevel, cellIndex)
        builder.appendTri(vertices, uvs, colors, 2, 3, 0, opaque, translucent, lightLevel, cellIndex)
        if (GeometryCapture.triangleKey(vertices, uvs, 0, 1, 2, layer) !in scratch.fallbackKeys) {
            fallbackBuilder.appendTri(vertices, uvs, colors, 0, 1, 2, opaque, translucent, lightLevel, cellIndex)
        }
        if (GeometryCapture.triangleKey(vertices, uvs, 2, 3, 0, layer) !in scratch.fallbackKeys) {
            fallbackBuilder.appendTri(vertices, uvs, colors, 2, 3, 0, opaque, translucent, lightLevel, cellIndex)
        }
    }
    return SectionCapture(
        effectiveCanonical.epoch, scratch.cells, builder.buildHw(), fallbackBuilder.buildHw(), fallbackBuilder.buildEmissive(), effectiveCanonical,
    )
}

private fun normalizeCanonicalLighting(capture: CanonicalCapture, emissionLevels: FloatArray): CanonicalCapture {
    if (capture.geometry.placements.isEmpty()) return capture
    val shading = capture.geometry.shading.copyOf()
    val areaByCell = FloatArray(SECTION_VOLUME)
    val primitiveCells = ArrayList<Int>()
    for (placement in capture.geometry.placements) {
        val snapshot = GeometryStore.snapshot(placement.meshId)
        for (primitive in 0 until snapshot.mesh.primitiveCount) {
            val vp = primitive * 9
            val vertices = FloatArray(9) { i ->
                snapshot.vertices[vp + i] + when (i % 3) {
                    0 -> placement.localX
                    1 -> placement.localY
                    else -> placement.localZ
                }
            }
            val cell = canonicalCellIndex(vertices)
            val shade = placement.shadingOffset + (primitive shr 1) * CANONICAL_SHADING_FLOATS
            if (shading[shade] >= 0f) shading[shade] = (emissionLevels[cell] / 15f).coerceIn(0f, 1f)
            val area = triangleArea(vertices)
            primitiveCells += cell
            if (shading[shade] != 0f) areaByCell[cell] += area
        }
    }
    val emissives = ArrayList<EmissivePrimitive>()
    var primitiveIndex = 0
    for ((placementIndex, placement) in capture.geometry.placements.withIndex()) {
        val primitiveCount = GeometryStore.mesh(placement.meshId).primitiveCount
        for (primitive in 0 until primitiveCount) {
            val shade = placement.shadingOffset + (primitive shr 1) * CANONICAL_SHADING_FLOATS
            if (shading[shade] != 0f) {
                val cell = primitiveCells[primitiveIndex]
                emissives += EmissivePrimitive(placementIndex, primitive, areaByCell[cell])
            }
            primitiveIndex++
        }
    }
    return capture.copy(geometry = capture.geometry.copy(shading = shading, emissives = emissives.toTypedArray()))
}

private fun canonicalCellIndex(vertices: FloatArray): Int {
    val e1x = vertices[3] - vertices[0]; val e1y = vertices[4] - vertices[1]; val e1z = vertices[5] - vertices[2]
    val e2x = vertices[6] - vertices[0]; val e2y = vertices[7] - vertices[1]; val e2z = vertices[8] - vertices[2]
    val nx = e1y * e2z - e1z * e2y; val ny = e1z * e2x - e1x * e2z; val nz = e1x * e2y - e1y * e2x
    val length = kotlin.math.sqrt(nx * nx + ny * ny + nz * nz)
    val offset = if (length > 1e-6f) -0.01f / length else 0f
    val x = floor((vertices[0] + vertices[3] + vertices[6]) / 3f + nx * offset).toInt().coerceIn(0, SECTION_SIZE - 1)
    val y = floor((vertices[1] + vertices[4] + vertices[7]) / 3f + ny * offset).toInt().coerceIn(0, SECTION_SIZE - 1)
    val z = floor((vertices[2] + vertices[5] + vertices[8]) / 3f + nz * offset).toInt().coerceIn(0, SECTION_SIZE - 1)
    return x + y * SECTION_SIZE + z * SECTION_SIZE * SECTION_SIZE
}

private fun triangleArea(vertices: FloatArray): Float {
    val abx = vertices[3] - vertices[0]; val aby = vertices[4] - vertices[1]; val abz = vertices[5] - vertices[2]
    val acx = vertices[6] - vertices[0]; val acy = vertices[7] - vertices[1]; val acz = vertices[8] - vertices[2]
    val cx = aby * acz - abz * acy; val cy = abz * acx - abx * acz; val cz = abx * acy - aby * acx
    return 0.5f * kotlin.math.sqrt(cx * cx + cy * cy + cz * cz)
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
