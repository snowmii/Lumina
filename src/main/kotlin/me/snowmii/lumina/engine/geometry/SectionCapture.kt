package me.snowmii.lumina.engine.geometry

import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import me.snowmii.lumina.engine.material.PbrMaterialAtlases
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.RenderSectionRegion
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.client.renderer.block.BlockAndTintGetter
import me.snowmii.lumina.mixin.accessor.RenderSectionRegionAccessor
import net.minecraft.core.BlockPos
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import net.minecraft.world.level.Level
import net.minecraft.world.level.LightLayer
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.levelgen.Heightmap
import net.minecraft.world.level.material.Fluids
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.IceBlock
import net.minecraft.world.level.block.StainedGlassPaneBlock
import net.minecraft.world.level.block.StainedGlassBlock
import net.minecraft.world.level.block.TintedGlassBlock
import net.minecraft.world.level.block.TransparentBlock
import net.minecraft.world.level.block.state.BlockState
import java.nio.ByteOrder

private const val SECTION_SIZE = 16

class SectionCapture(
    val epoch: Long,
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

interface RainProbe {
    fun rainsInBiome(pos: BlockPos): Boolean

    fun lowestOpenY(x: Int, z: Int): Int

    companion object {
        val NEVER = object : RainProbe {
            override fun rainsInBiome(pos: BlockPos) = false
            override fun lowestOpenY(x: Int, z: Int) = Int.MAX_VALUE
        }

        fun of(level: Level, origin: BlockPos): RainProbe = CachedRainProbe(level, origin)
    }
}

private const val SKY_LIGHT_DRY = 13
private const val SKY_LIGHT_RANGE = 2f
private const val RAIN_CORNER_MAX = 15
private const val HEIGHT_CACHE_RADIUS = 1
private const val HEIGHT_CACHE_SPAN = SECTION_SIZE + 2 * HEIGHT_CACHE_RADIUS + 1

private class CachedRainProbe(private val level: Level, origin: BlockPos) : RainProbe {
    private val minX = origin.x - HEIGHT_CACHE_RADIUS
    private val minZ = origin.z - HEIGHT_CACHE_RADIUS
    private val heights = IntArray(HEIGHT_CACHE_SPAN * HEIGHT_CACHE_SPAN) { Int.MIN_VALUE }

    override fun rainsInBiome(pos: BlockPos) =
        level.getBiome(pos).value().getPrecipitationAt(pos, level.seaLevel) == Biome.Precipitation.RAIN

    override fun lowestOpenY(x: Int, z: Int): Int {
        val cx = x - minX
        val cz = z - minZ
        if (cx !in 0..<HEIGHT_CACHE_SPAN || cz !in 0..<HEIGHT_CACHE_SPAN) {
            return level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z)
        }
        val index = cz * HEIGHT_CACHE_SPAN + cx
        if (heights[index] == Int.MIN_VALUE) heights[index] = level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z)
        return heights[index]
    }
}

fun interface SectionQuadConsumer {
    fun accept(layer: ChunkSectionLayer, vertices: FloatArray, uvs: FloatArray, colors: FloatArray, emission: Int)
}

fun emptySectionCapture(epoch: Long, sourceRevision: Long): SectionCapture = SectionCapture(
    epoch,
    PackedTriangles.EMPTY, CanonicalCapture.EMPTY.copy(epoch = epoch, sourceRevision = sourceRevision),
)

fun captureSectionQuads(
    region: BlockAndTintGetter,
    origin: BlockPos,
    epoch: Long,
    sourceRevision: Long,
    publish: (SectionCapture) -> Unit,
    rain: RainProbe = RainProbe.NEVER,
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
        val water = translucent &&
            (PbrMaterialAtlases.isWater(uvs[0], uvs[1]) || PbrMaterialAtlases.isWater(uvs[4], uvs[5]))
        if (water) colors.fill(1f)
        val cutout = layer == ChunkSectionLayer.CUTOUT
        val thin = isThinSheet(region, origin, vertices, scratch.pos)
        val faceFlags = faceFlags(region, origin, vertices, translucent, water, scratch.pos)
        val rainReach = cornerRainReach(region, origin, vertices, rain, scratch.pos)
        builder.appendTri(vertices, uvs, colors, 0, 1, 2, opaque, translucent, emission, cell, cutout, thin, faceFlags, rainReach)
        builder.appendTri(vertices, uvs, colors, 2, 3, 0, opaque, translucent, emission, cell, cutout, thin,
            faceFlags or TriangleRecord.FLAG_QUAD_SECOND_TRI, rainReach)
        if (translucent && isHollowGlassWall(faceFlags)) {
            builder.appendTri(vertices, uvs, colors, 0, 2, 1, opaque, translucent, emission, cell, cutout, thin,
                faceFlags, deduplicate = false)
            builder.appendTri(vertices, uvs, colors, 2, 0, 3, opaque, translucent, emission, cell, cutout, thin,
                faceFlags or TriangleRecord.FLAG_QUAD_SECOND_TRI, deduplicate = false)
        }
    })
    builder.resolveEmission(emitters::emission)
    publish(SectionCapture(epoch, builder.borrowHw(),
        CanonicalCapture.EMPTY.copy(epoch = epoch, sourceRevision = sourceRevision),
        if (hasTranslucent) mediumCells(region, origin) else null))
}

private fun isHollowGlassWall(faceFlags: Int) =
    (faceFlags and TriangleRecord.FLAG_REFLECTIVE) != 0 &&
        TriangleRecord.thicknessCode(faceFlags) != TriangleRecord.THICKNESS_PANE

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

private const val MAX_GLASS_RUN = 14

private fun inCaptureRegion(x: Int, y: Int, z: Int) =
    x in -1..SECTION_SIZE && y in -1..SECTION_SIZE && z in -1..SECTION_SIZE

private fun isWaterCell(state: BlockState) = state.fluidState.type.isSame(Fluids.WATER)

private fun isGlassPane(state: BlockState) = state.block == Blocks.GLASS_PANE || state.block is StainedGlassPaneBlock

private fun isReflectiveSlab(state: BlockState) =
    state.block is TransparentBlock || state.block is IceBlock || isGlassPane(state)

private fun faceFlags(
    region: BlockAndTintGetter,
    origin: BlockPos,
    vertices: FloatArray,
    translucent: Boolean,
    water: Boolean,
    pos: BlockPos.MutableBlockPos,
): Int {
    var flags = if (water) TriangleRecord.FLAG_WATER else 0
    val fx = EmissiveCellResolver.blockBehindQuad(vertices, 0, 0.01f)
    val fy = EmissiveCellResolver.blockBehindQuad(vertices, 1, 0.01f)
    val fz = EmissiveCellResolver.blockBehindQuad(vertices, 2, 0.01f)
    if (!inCaptureRegion(fx, fy, fz)) return flags
    pos.set(origin.x + fx, origin.y + fy, origin.z + fz)
    val frontWater = isWaterCell(region.getBlockState(pos))
    if (frontWater) flags = flags or TriangleRecord.FLAG_SUBMERGED
    if (!translucent || water) return flags
    return flags or glassFlags(region, origin, vertices, frontWater, pos)
}

internal fun cornerRainReach(
    region: BlockAndTintGetter,
    origin: BlockPos,
    vertices: FloatArray,
    rain: RainProbe,
    pos: BlockPos.MutableBlockPos,
): Int {
    if (rain === RainProbe.NEVER) return 0
    val fx = EmissiveCellResolver.blockBehindQuad(vertices, 0, 0.01f)
    val fy = EmissiveCellResolver.blockBehindQuad(vertices, 1, 0.01f)
    val fz = EmissiveCellResolver.blockBehindQuad(vertices, 2, 0.01f)
    if (!inCaptureRegion(fx, fy, fz)) return 0
    val bx = EmissiveCellResolver.blockBehindQuad(vertices, 0)
    val by = EmissiveCellResolver.blockBehindQuad(vertices, 1)
    val bz = EmissiveCellResolver.blockBehindQuad(vertices, 2)
    val (faceAxis, upwardInsideBlock) = quadOrientation(vertices, fx == bx && fy == by && fz == bz)
    val a1 = if (faceAxis == 0) 1 else 0
    val a2 = if (faceAxis == 2) 1 else 2
    val frontLocal = when (faceAxis) {
        0 -> fx
        1 -> if (upwardInsideBlock) fy + 1 else fy
        else -> fz
    }
    var reach = 0
    for (corner in 0..3) {
        val v1 = vertices[corner * 3 + a1]
        val v2 = vertices[corner * 3 + a2]
        val lo1 = floor(v1 - 0.05f).toInt()
        val hi1 = floor(v1 + 0.05f).toInt()
        val lo2 = floor(v2 - 0.05f).toInt()
        val hi2 = floor(v2 + 0.05f).toInt()
        var sum = 0f
        var samples = 0
        for (c1 in lo1..hi1) for (c2 in lo2..hi2) {
            val lx = if (faceAxis == 0) frontLocal else c1
            val ly = if (faceAxis == 1) frontLocal else if (faceAxis == 0) c1 else c2
            val lz = if (faceAxis == 2) frontLocal else c2
            if (!inCaptureRegion(lx, ly, lz)) continue
            val wx = origin.x + lx
            val wy = origin.y + ly
            val wz = origin.z + lz
            if (region.getBlockState(pos.set(wx, wy, wz)).canOcclude()) continue
            sum += blockRainExposure(region, rain, wx, wy, wz, pos)
            samples++
        }
        val avg = if (samples > 0) {
            sum / samples
        } else {
            val fallbackY = origin.y + if (upwardInsideBlock && fy < SECTION_SIZE) fy + 1 else fy
            blockRainExposure(region, rain, origin.x + fx, fallbackY, origin.z + fz, pos)
        }
        val level = (avg * RAIN_CORNER_MAX).roundToInt().coerceIn(0, RAIN_CORNER_MAX)
        reach = reach or (level shl (corner * PackedTriangles.CORNER_REACH_BITS))
    }
    return reach
}

private fun quadOrientation(vertices: FloatArray, insideOwnBlock: Boolean): Pair<Int, Boolean> {
    val e1x = vertices[3] - vertices[0]
    val e1y = vertices[4] - vertices[1]
    val e1z = vertices[5] - vertices[2]
    val e2x = vertices[6] - vertices[0]
    val e2y = vertices[7] - vertices[1]
    val e2z = vertices[8] - vertices[2]
    val nx = e1y * e2z - e1z * e2y
    val ny = e1z * e2x - e1x * e2z
    val nz = e1x * e2y - e1y * e2x
    val anx = abs(nx)
    val any = abs(ny)
    val anz = abs(nz)
    return when {
        any >= anx && any >= anz -> 1 to (insideOwnBlock && ny > 0f)
        anx >= anz -> 0 to false
        else -> 2 to false
    }
}

private fun blockRainExposure(
    region: BlockAndTintGetter,
    rain: RainProbe,
    wx: Int,
    wy: Int,
    wz: Int,
    pos: BlockPos.MutableBlockPos,
): Float {
    if (!rain.rainsInBiome(pos.set(wx, wy, wz))) return 0f
    if (rain.lowestOpenY(wx, wz) <= wy) return 1f
    val sky = region.getBrightness(LightLayer.SKY, pos)
    if (sky >= RAIN_CORNER_MAX) return 0f
    return ((sky - SKY_LIGHT_DRY) / SKY_LIGHT_RANGE).coerceIn(0f, 1f)
}

private fun glassFlags(
    region: BlockAndTintGetter,
    origin: BlockPos,
    vertices: FloatArray,
    frontWater: Boolean,
    pos: BlockPos.MutableBlockPos,
): Int {
    var x = EmissiveCellResolver.blockBehindQuad(vertices, 0)
    var y = EmissiveCellResolver.blockBehindQuad(vertices, 1)
    var z = EmissiveCellResolver.blockBehindQuad(vertices, 2)
    if (!inCaptureRegion(x, y, z)) return 0
    val own = region.getBlockState(pos.set(origin.x + x, origin.y + y, origin.z + z))
    if (!isReflectiveSlab(own)) return 0
    if (isGlassPane(own)) return TriangleRecord.FLAG_REFLECTIVE or (TriangleRecord.THICKNESS_PANE shl TriangleRecord.THICKNESS_SHIFT)
    val step = axisStepIntoQuad(vertices) ?: return TriangleRecord.FLAG_REFLECTIVE
    var run = 0
    var beyond: BlockState? = own
    while (beyond != null && isReflectiveSlab(beyond) && !isGlassPane(beyond)) {
        run++
        x += step[0]; y += step[1]; z += step[2]
        beyond = if (inCaptureRegion(x, y, z)) region.getBlockState(pos.set(origin.x + x, origin.y + y, origin.z + z)) else null
    }
    if (beyond == null) return TriangleRecord.FLAG_REFLECTIVE
    val thickness = (minOf(run, MAX_GLASS_RUN) + 1) shl TriangleRecord.THICKNESS_SHIFT
    val mediaDiffer = if (isWaterCell(beyond) != frontWater) TriangleRecord.FLAG_MEDIA_DIFFER else 0
    return TriangleRecord.FLAG_REFLECTIVE or thickness or mediaDiffer
}

private fun axisStepIntoQuad(vertices: FloatArray): IntArray? {
    val step = IntArray(3)
    for (axis in 0..2) {
        val front = EmissiveCellResolver.blockBehindQuad(vertices, axis, 0.01f)
        val behind = EmissiveCellResolver.blockBehindQuad(vertices, axis)
        step[axis] = behind - front
    }
    return if (step.sumOf { kotlin.math.abs(it) } == 1) step else null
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
            sourceCanonical.epoch,
            PackedTriangles.EMPTY, CanonicalCapture.EMPTY.copy(epoch = sourceCanonical.epoch, sourceRevision = sourceCanonical.sourceRevision),
        ))
        return
    }
    val rain = RainProbe.of((region as RenderSectionRegionAccessor).`lumina$getLevel`(), origin)
    captureSectionQuads(region, origin, sourceCanonical.epoch, sourceCanonical.sourceRevision,
        publish, rain) { consumer ->
        walkMeshQuads(results) { layer, _, _, vertices, uvs, colors, emission ->
            consumer.accept(layer, vertices, uvs, colors, emission)
        }
    }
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
    ) -> Unit,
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
            block(layer, opaque, translucent, vertices, uvs, colors, emission)
        }
    }
}
