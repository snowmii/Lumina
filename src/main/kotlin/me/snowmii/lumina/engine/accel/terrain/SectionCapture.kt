package me.snowmii.lumina.engine.accel.terrain

import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.material.Emission
import me.snowmii.lumina.engine.material.TerrainBlockRules
import me.snowmii.lumina.engine.material.atlas.PbrMaterialAtlases
import me.snowmii.lumina.engine.material.labpbr.ReliefSpriteTable
import me.snowmii.lumina.mixin.accessor.RenderSectionRegionAccessor
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.setting.ReliefMode
import net.minecraft.client.renderer.block.BlockAndTintGetter
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.RenderSectionRegion
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos.SECTION_SIZE
import net.minecraft.world.level.Level
import net.minecraft.world.level.LightLayer
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.CrossCollisionBlock
import net.minecraft.world.level.block.LeavesBlock
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.levelgen.Heightmap
import net.minecraft.world.level.lighting.LightEngine
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal class CaptureScratch {
    val quadVertices = FloatArray(12)
    val quadUvs = FloatArray(8)
    val quadColors = FloatArray(12)
    val builder = PackedTrianglesBuilder()
    val emitters = EmitterCells()
    val pos = BlockPos.MutableBlockPos()
    val cells = QuadCells()
    val packScratch = SectionPackScratch()
    private val rain = CachedRainProbe()

    @Volatile
    var retainedBytes = primitiveBytes()
        private set

    fun prepareRain(level: Level, origin: BlockPos): RainProbe = rain.apply { reset(level, origin) }

    fun finishCapture() {
        rain.releaseLevel()
        retainedBytes = primitiveBytes()
    }

    private fun primitiveBytes(): Long = (quadVertices.size + quadUvs.size + quadColors.size) * Float.SIZE_BYTES.toLong() +
        builder.retainedBytes + emitters.retainedBytes + rain.retainedBytes + packScratch.retainedBytes
}

private val TARGET_LAYERS = arrayOf(ChunkSectionLayer.SOLID, ChunkSectionLayer.CUTOUT, ChunkSectionLayer.TRANSLUCENT)

interface RainProbe {
    fun rainsInBiome(pos: BlockPos): Boolean

    fun lowestOpenY(x: Int, z: Int): Int

    companion object {
        val NEVER = object : RainProbe {
            override fun rainsInBiome(pos: BlockPos) = false
            override fun lowestOpenY(x: Int, z: Int) = Int.MAX_VALUE
        }

        fun of(level: Level, origin: BlockPos): RainProbe = CachedRainProbe().apply { reset(level, origin) }
    }
}

// Sideways drift cap of the slanted-rain model, docs/design/material-design.md "rain reach".
private const val RAIN_DRIFT_BLOCKS = 8f
private const val RAIN_CORNER_MAX = (1 shl PackedTriangles.CORNER_REACH_BITS) - 1
private const val HEIGHT_CACHE_RADIUS = 1
private const val HEIGHT_CACHE_SPAN = SECTION_SIZE + 2 * HEIGHT_CACHE_RADIUS + 1
private const val RAIN_UNKNOWN: Byte = 0
private const val RAIN_DRY: Byte = 1
private const val RAIN_WET: Byte = 2

private class CachedRainProbe : RainProbe {
    private var level: Level? = null
    private var minX = 0
    private var minY = 0
    private var minZ = 0
    private val heights = IntArray(HEIGHT_CACHE_SPAN * HEIGHT_CACHE_SPAN)
    private val rains = ByteArray(HEIGHT_CACHE_SPAN * HEIGHT_CACHE_SPAN * HEIGHT_CACHE_SPAN)

    val retainedBytes: Long get() = heights.size * Int.SIZE_BYTES.toLong() + rains.size

    fun reset(level: Level, origin: BlockPos) {
        this.level = level
        minX = origin.x - HEIGHT_CACHE_RADIUS
        minY = origin.y - HEIGHT_CACHE_RADIUS
        minZ = origin.z - HEIGHT_CACHE_RADIUS
        heights.fill(Int.MIN_VALUE)
        rains.fill(RAIN_UNKNOWN)
    }

    fun releaseLevel() {
        level = null
    }

    override fun rainsInBiome(pos: BlockPos): Boolean {
        val cx = pos.x - minX
        val cy = pos.y - minY
        val cz = pos.z - minZ
        if (cx !in 0..<HEIGHT_CACHE_SPAN || cy !in 0..<HEIGHT_CACHE_SPAN || cz !in 0..<HEIGHT_CACHE_SPAN) {
            return queryRain(pos)
        }
        val index = (cy * HEIGHT_CACHE_SPAN + cz) * HEIGHT_CACHE_SPAN + cx
        if (rains[index] == RAIN_UNKNOWN) rains[index] = if (queryRain(pos)) RAIN_WET else RAIN_DRY
        return rains[index] == RAIN_WET
    }

    private fun queryRain(pos: BlockPos): Boolean {
        val current = checkNotNull(level)
        return current.getBiome(pos).value().getPrecipitationAt(pos, current.seaLevel) == Biome.Precipitation.RAIN
    }

    override fun lowestOpenY(x: Int, z: Int): Int {
        val cx = x - minX
        val cz = z - minZ
        if (cx !in 0..<HEIGHT_CACHE_SPAN || cz !in 0..<HEIGHT_CACHE_SPAN) {
            return checkNotNull(level).getHeight(Heightmap.Types.MOTION_BLOCKING, x, z)
        }
        val index = cz * HEIGHT_CACHE_SPAN + cx
        if (heights[index] == Int.MIN_VALUE) {
            heights[index] = checkNotNull(level).getHeight(Heightmap.Types.MOTION_BLOCKING, x, z)
        }
        return heights[index]
    }
}

fun interface SectionQuadConsumer {
    fun accept(layer: ChunkSectionLayer, vertices: FloatArray, uvs: FloatArray, colors: FloatArray, emission: Int)
}

fun captureSectionQuads(
    region: BlockAndTintGetter,
    origin: BlockPos,
    publish: (PackedTriangles) -> Unit,
    rain: RainProbe = RainProbe.NEVER,
    reliefMode: ReliefMode = LuminaConfig.reliefMode,
    reliefSprites: ReliefSpriteTable = PbrMaterialAtlases.reliefSprites,
    isWaterUv: (Float, Float) -> Boolean = PbrMaterialAtlases::isWater,
    walkQuads: (SectionQuadConsumer) -> Unit,
) = captureSectionQuads(region, origin, CaptureScratch(), publish, rain, reliefMode, reliefSprites, isWaterUv, walkQuads)

private fun captureSectionQuads(
    region: BlockAndTintGetter,
    origin: BlockPos,
    scratch: CaptureScratch,
    publish: (PackedTriangles) -> Unit,
    rain: RainProbe,
    reliefMode: ReliefMode,
    reliefSprites: ReliefSpriteTable,
    isWaterUv: (Float, Float) -> Boolean,
    walkQuads: (SectionQuadConsumer) -> Unit,
) {
    val builder = scratch.builder
    val emitters = scratch.emitters
    builder.clear()
    emitters.clear()
    walkQuads(
        SectionQuadConsumer { layer, vertices, uvs, colors, meshEmission ->
            val opaque = layer == ChunkSectionLayer.SOLID
            val translucent = layer == ChunkSectionLayer.TRANSLUCENT
            val cells = scratch.cells.of(vertices)
            val cell = cells.emitterCell
            val coverage = Emission.quadEmissiveCoverage(uvs, meshEmission)
            val emits = coverage >= 0f
            val emission = if (emits) 1f else 0f
            val water = translucent &&
                (isWaterUv(uvs[0], uvs[1]) || isWaterUv(uvs[4], uvs[5]))
            if (translucent && !water && isOccupiedGlassFace(
                    region,
                    origin,
                    vertices,
                    cells,
                    scratch.pos,
                )
            ) return@SectionQuadConsumer
            if (water) {
                val front = frontState(region, origin, vertices, cells, true, scratch.pos)
                if (front != null && (TerrainBlockRules.isGlassCube(front) || TerrainBlockRules.isWater(front))) {
                    return@SectionQuadConsumer
                }
                colors.fill(1f)
            }
            val cutout = layer == ChunkSectionLayer.CUTOUT
            if (cutout && isInsetFacingOccluder(region, origin, vertices, cells, scratch.pos, checkOpposite = false)) {
                return@SectionQuadConsumer
            }
            val quadState = quadBlock(region, origin, cells, scratch.pos)
            val thin = quadState != null && TerrainBlockRules.isThinSheet(quadState)
            val reliefFlags = if (opaque && !thin) {
                reliefFaceFlags(region, origin, vertices, uvs, cells, quadState, reliefMode, reliefSprites, scratch.pos)
            } else 0
            val faceFlags = faceFlags(region, origin, vertices, cells, translucent, water, scratch.pos) or reliefFlags
            val rainReach = cornerRainReach(region, origin, vertices, rain, scratch.pos, cells)
            val allowTwin = cutout && allowCutoutBackFaceTwin(region, origin, vertices, cells, quadState, scratch.pos)
            val inwardSubmerged = allowTwin && quadState != null && TerrainBlockRules.isWater(quadState)
            builder.appendQuad(
                vertices, uvs, colors, opaque, translucent, emission, cell, cutout, thin, faceFlags, rainReach,
                allowBackFaceTwin = allowTwin,
                inwardSubmerged = inwardSubmerged,
            )
            if (emits) emitters.add(
                cell, Emission.normalizeBlockLight(meshEmission), quadArea(vertices),
                coverage, quadOnCellBoundary(vertices),
            )
        },
    )
    builder.duplicateSingleSidedCutouts()
    builder.offsetCoplanarOverlays()
    builder.resolveEmission(emitters::emission)
    publish(builder.borrowHw())
}

private fun quadBlock(
    region: BlockAndTintGetter,
    origin: BlockPos,
    cells: QuadCells,
    pos: BlockPos.MutableBlockPos,
): BlockState? {
    if (cells.bx !in -1..SECTION_SIZE || cells.by !in -1..SECTION_SIZE || cells.bz !in -1..SECTION_SIZE) return null
    return region.getBlockState(pos.set(origin.x + cells.bx, origin.y + cells.by, origin.z + cells.bz))
}

private fun allowCutoutBackFaceTwin(
    region: BlockAndTintGetter,
    origin: BlockPos,
    vertices: FloatArray,
    cells: QuadCells,
    quadState: BlockState?,
    pos: BlockPos.MutableBlockPos,
): Boolean {
    if (quadState != null && quadState.canOcclude()) return false
    if (isInsetFacingOccluder(region, origin, vertices, cells, pos, checkOpposite = true)) return false
    if (!cells.flat && !inSection(cells.fx, cells.fy, cells.fz) && inCaptureRegion(cells.fx, cells.fy, cells.fz)) {
        val front = region.getBlockState(pos.set(origin.x + cells.fx, origin.y + cells.fy, origin.z + cells.fz))
        if (front.canOcclude() || front.block == quadState?.block ||
            (quadState?.block is LeavesBlock && front.block is LeavesBlock) ||
            TerrainBlockRules.isGlassCube(front) || TerrainBlockRules.isWater(front)
        ) return false
    }
    return true
}

private fun inSection(x: Int, y: Int, z: Int) =
    x in 0..<SECTION_SIZE && y in 0..<SECTION_SIZE && z in 0..<SECTION_SIZE

private const val MAX_GLASS_RUN = 14
private const val INSET_SHEET_MAX_DEPTH = 1f / 16f

private fun quadDominantDirection(vertices: FloatArray, axisAlignedOnly: Boolean = false): Direction? {
    val e1x = vertices[3] - vertices[0]
    val e1y = vertices[4] - vertices[1]
    val e1z = vertices[5] - vertices[2]
    val e2x = vertices[6] - vertices[0]
    val e2y = vertices[7] - vertices[1]
    val e2z = vertices[8] - vertices[2]
    val nx = e1y * e2z - e1z * e2y
    val ny = e1z * e2x - e1x * e2z
    val nz = e1x * e2y - e1y * e2x
    val ax = abs(nx)
    val ay = abs(ny)
    val az = abs(nz)
    val maxAxis = maxOf(ax, ay, az)
    if (maxAxis <= 1e-6f || (axisAlignedOnly && ax + ay + az > maxAxis * 1.01f)) return null
    return when {
        ax >= ay && ax >= az -> if (nx > 0f) Direction.EAST else Direction.WEST
        ay >= az -> if (ny > 0f) Direction.UP else Direction.DOWN
        else -> if (nz > 0f) Direction.SOUTH else Direction.NORTH
    }
}

private fun isInsetFacingOccluder(
    region: BlockAndTintGetter,
    origin: BlockPos,
    vertices: FloatArray,
    cells: QuadCells,
    pos: BlockPos.MutableBlockPos,
    checkOpposite: Boolean,
): Boolean {
    if (!cells.flat) return false
    val quadDir = quadDominantDirection(vertices, axisAlignedOnly = true) ?: return false
    val dir = if (checkOpposite) quadDir.opposite else quadDir
    val center = when (dir.axis) {
        Direction.Axis.X -> (vertices[0] + vertices[3] + vertices[6] + vertices[9]) * 0.25f - cells.bx
        Direction.Axis.Y -> (vertices[1] + vertices[4] + vertices[7] + vertices[10]) * 0.25f - cells.by
        Direction.Axis.Z -> (vertices[2] + vertices[5] + vertices[8] + vertices[11]) * 0.25f - cells.bz
    }
    val depth = if (dir.axisDirection == Direction.AxisDirection.POSITIVE) 1f - center else center
    if (depth !in 1e-6f..INSET_SHEET_MAX_DEPTH) return false
    val nxCell = cells.bx + dir.stepX
    val nyCell = cells.by + dir.stepY
    val nzCell = cells.bz + dir.stepZ
    if (!inCaptureRegion(nxCell, nyCell, nzCell)) return false
    val neighbor = region.getBlockState(pos.set(origin.x + nxCell, origin.y + nyCell, origin.z + nzCell))
    return neighbor.canOcclude() && Block.isFaceFull(neighbor.getFaceOcclusionShape(dir.opposite), dir.opposite)
}

private fun inCaptureRegion(x: Int, y: Int, z: Int) =
    x in -1..SECTION_SIZE && y in -1..SECTION_SIZE && z in -1..SECTION_SIZE

private fun isTranslucentGlassCube(state: BlockState): Boolean {
    if (!TerrainBlockRules.isGlassCube(state)) return false
    if (state.block == Blocks.GLASS) return PbrMaterialAtlases.clearGlassTranslucent ?: true
    return true
}

private fun isReflectiveSlab(state: BlockState) = TerrainBlockRules.isGlassCube(state) || TerrainBlockRules.isGlassPane(state)

private fun directionFromStep(dx: Int, dy: Int, dz: Int): Direction? = when {
    dx == 1 && dy == 0 && dz == 0 -> Direction.EAST
    dx == -1 && dy == 0 && dz == 0 -> Direction.WEST
    dx == 0 && dy == 1 && dz == 0 -> Direction.UP
    dx == 0 && dy == -1 && dz == 0 -> Direction.DOWN
    dx == 0 && dy == 0 && dz == 1 -> Direction.SOUTH
    dx == 0 && dy == 0 && dz == -1 -> Direction.NORTH
    else -> null
}

private fun isOccupiedGlassFace(
    region: BlockAndTintGetter,
    origin: BlockPos,
    vertices: FloatArray,
    cells: QuadCells,
    pos: BlockPos.MutableBlockPos,
): Boolean {
    if (cells.flat) return false
    val bx = cells.bx
    val by = cells.by
    val bz = cells.bz
    val fx = cells.fx
    val fy = cells.fy
    val fz = cells.fz
    if (!inCaptureRegion(bx, by, bz) || !inCaptureRegion(fx, fy, fz)) return false
    val dir = directionFromStep(fx - bx, fy - by, fz - bz) ?: return false
    val own = region.getBlockState(pos.set(origin.x + bx, origin.y + by, origin.z + bz))
    val ownGlass = TerrainBlockRules.isGlassCube(own)
    val ownPane = TerrainBlockRules.isGlassPane(own)
    if (!ownGlass && !ownPane) return false
    val front = region.getBlockState(pos.set(origin.x + fx, origin.y + fy, origin.z + fz))
    if (front.canOcclude() && Block.isFaceFull(front.getFaceOcclusionShape(dir.opposite), dir.opposite)) return true
    if (ownGlass) {
        return front.block == own.block
    }
    if (isTranslucentGlassCube(front)) return true
    if (!TerrainBlockRules.isGlassPane(front) || front.block != own.block) return false
    if (dir.axis.isHorizontal) {
        val ownProp = CrossCollisionBlock.PROPERTY_BY_DIRECTION[dir] ?: return false
        val frontProp = CrossCollisionBlock.PROPERTY_BY_DIRECTION[dir.opposite] ?: return false
        return own.getValue(ownProp) && front.getValue(frontProp)
    }
    val cx = (vertices[0] + vertices[3] + vertices[6] + vertices[9]) * 0.25f - bx
    val cz = (vertices[2] + vertices[5] + vertices[8] + vertices[11]) * 0.25f - bz
    return when {
        cz < 0.4375f -> front.getValue(CrossCollisionBlock.NORTH)
        cz > 0.5625f -> front.getValue(CrossCollisionBlock.SOUTH)
        cx < 0.4375f -> front.getValue(CrossCollisionBlock.WEST)
        cx > 0.5625f -> front.getValue(CrossCollisionBlock.EAST)
        else -> true
    }
}

private fun insetWaterFacesOutward(vertices: FloatArray, cells: QuadCells, dir: Direction): Boolean = when (dir) {
    Direction.UP -> true
    Direction.DOWN -> false
    else -> {
        val center = when (dir.axis) {
            Direction.Axis.X -> (vertices[0] + vertices[3] + vertices[6] + vertices[9]) * 0.25f - cells.bx
            Direction.Axis.Z -> (vertices[2] + vertices[5] + vertices[8] + vertices[11]) * 0.25f - cells.bz
            Direction.Axis.Y -> 0.5f
        }
        if (dir.axisDirection == Direction.AxisDirection.POSITIVE) center > 0.5f else center < 0.5f
    }
}

private fun frontState(
    region: BlockAndTintGetter,
    origin: BlockPos,
    vertices: FloatArray,
    cells: QuadCells,
    water: Boolean,
    pos: BlockPos.MutableBlockPos,
): BlockState? {
    var fx = cells.fx
    var fy = cells.fy
    var fz = cells.fz
    if (water && cells.flat) {
        quadDominantDirection(vertices)?.let { dir ->
            if (insetWaterFacesOutward(vertices, cells, dir)) {
                fx += dir.stepX; fy += dir.stepY; fz += dir.stepZ
            }
        }
    }
    if (!inCaptureRegion(fx, fy, fz)) return null
    return region.getBlockState(pos.set(origin.x + fx, origin.y + fy, origin.z + fz))
}

private fun faceFlags(
    region: BlockAndTintGetter,
    origin: BlockPos,
    vertices: FloatArray,
    cells: QuadCells,
    translucent: Boolean,
    water: Boolean,
    pos: BlockPos.MutableBlockPos,
): Int {
    if (water) return TriangleRecord.FLAG_WATER
    val front = frontState(region, origin, vertices, cells, false, pos) ?: return 0
    val frontWater = TerrainBlockRules.isWater(front)
    val flags = if (frontWater) TriangleRecord.FLAG_SUBMERGED else 0
    if (!translucent) return flags
    return flags or glassFlags(region, origin, cells, front, frontWater, pos)
}

internal fun cornerRainReach(
    region: BlockAndTintGetter,
    origin: BlockPos,
    vertices: FloatArray,
    rain: RainProbe,
    pos: BlockPos.MutableBlockPos,
    cells: QuadCells = QuadCells().of(vertices),
): Int {
    if (rain === RainProbe.NEVER) return 0
    val fx = cells.fx
    val fy = cells.fy
    val fz = cells.fz
    if (!inCaptureRegion(fx, fy, fz)) return 0
    val orientation = quadOrientation(vertices, cells.flat)
    val faceAxis = orientation and ORIENTATION_AXIS_MASK
    val upwardInsideBlock = (orientation and ORIENTATION_UPWARD_INSIDE) != 0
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

private const val ORIENTATION_AXIS_MASK = 3
private const val ORIENTATION_UPWARD_INSIDE = 4

private fun quadOrientation(vertices: FloatArray, insideOwnBlock: Boolean): Int {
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
        any >= anx && any >= anz -> 1 or if (insideOwnBlock && ny > 0f) ORIENTATION_UPWARD_INSIDE else 0
        anx >= anz -> 0
        else -> 2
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
    pos.set(wx, wy, wz)
    val exposure = if (rain.lowestOpenY(wx, wz) <= wy) 1f else skyLightExposure(region.getBrightness(LightLayer.SKY, pos))
    return if (exposure > 0f && rain.rainsInBiome(pos)) exposure else 0f
}

private fun skyLightExposure(sky: Int): Float {
    if (sky >= LightEngine.MAX_LEVEL) return 0f
    val blocksFromOpenSky = LightEngine.MAX_LEVEL - sky
    return (1f - blocksFromOpenSky / RAIN_DRIFT_BLOCKS).coerceIn(0f, 1f)
}

private fun glassFlags(
    region: BlockAndTintGetter,
    origin: BlockPos,
    cells: QuadCells,
    front: BlockState,
    frontWater: Boolean,
    pos: BlockPos.MutableBlockPos,
): Int {
    var x = cells.bx
    var y = cells.by
    var z = cells.bz
    if (!inCaptureRegion(x, y, z)) return 0
    val own = region.getBlockState(pos.set(origin.x + x, origin.y + y, origin.z + z))
    if (!isReflectiveSlab(own)) return 0
    if (TerrainBlockRules.isGlassPane(own)) return TriangleRecord.FLAG_REFLECTIVE or (TriangleRecord.THICKNESS_PANE shl TriangleRecord.THICKNESS_SHIFT)
    val seam = if (isTranslucentGlassCube(front)) TriangleRecord.FLAG_GLASS_SEAM else 0
    val step = directionFromStep(cells.bx - cells.fx, cells.by - cells.fy, cells.bz - cells.fz)
        ?: return TriangleRecord.FLAG_REFLECTIVE or seam
    var run = 0
    var beyond: BlockState? = own
    while (beyond != null && beyond.block == own.block) {
        run++
        x += step.stepX; y += step.stepY; z += step.stepZ
        beyond = if (inCaptureRegion(x, y, z)) region.getBlockState(pos.set(origin.x + x, origin.y + y, origin.z + z)) else null
    }
    if (beyond == null) return TriangleRecord.FLAG_REFLECTIVE or seam
    val thickness = (minOf(run, MAX_GLASS_RUN) + 1) shl TriangleRecord.THICKNESS_SHIFT
    val mediaDiffer = if (TerrainBlockRules.isWater(beyond) != frontWater) TriangleRecord.FLAG_MEDIA_DIFFER else 0
    return TriangleRecord.FLAG_REFLECTIVE or thickness or mediaDiffer or seam
}

internal fun captureSectionMeshes(
    region: RenderSectionRegion,
    origin: BlockPos,
    results: SectionCompiler.Results,
    scratch: CaptureScratch,
    publish: (PackedTriangles) -> Unit,
) {
    if (results.renderedLayers.isEmpty()) return publish(PackedTriangles.EMPTY)
    val rain = scratch.prepareRain((region as RenderSectionRegionAccessor).`lumina$getLevel`(), origin)
    try {
        captureSectionQuads(
            region,
            origin,
            scratch,
            publish,
            rain,
            LuminaConfig.reliefMode,
            PbrMaterialAtlases.reliefSprites,
            PbrMaterialAtlases::isWater,
        ) { consumer ->
            walkMeshQuads(results, scratch) { layer, _, _, vertices, uvs, colors, emission ->
                consumer.accept(layer, vertices, uvs, colors, emission)
            }
        }
    } finally {
        scratch.finishCapture()
    }
}

internal fun walkMeshQuads(
    results: SectionCompiler.Results,
    scratch: CaptureScratch = CaptureScratch(),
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
                    emission = maxOf(
                        emission,
                        Emission.unpackVertexLight(buffer.getShort(buffer.position() + light.offset() + vertexOffset)),
                    )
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

/** Block cells just behind (`b*`) and just in front of (`f*`) a quad, from one normal evaluation. */
internal class QuadCells {
    var bx = 0
    var by = 0
    var bz = 0
    var fx = 0
    var fy = 0
    var fz = 0

    val flat: Boolean get() = bx == fx && by == fy && bz == fz

    val emitterCell: Int
        get() {
            val last = SECTION_SIZE - 1
            return bx.coerceIn(0, last) + by.coerceIn(0, last) * SECTION_SIZE +
                bz.coerceIn(0, last) * SECTION_SIZE * SECTION_SIZE
        }

    fun of(v: FloatArray): QuadCells {
        val e1x = v[3] - v[0]
        val e1y = v[4] - v[1]
        val e1z = v[5] - v[2]
        val e2x = v[6] - v[0]
        val e2y = v[7] - v[1]
        val e2z = v[8] - v[2]
        val nx = e1y * e2z - e1z * e2y
        val ny = e1z * e2x - e1x * e2z
        val nz = e1x * e2y - e1y * e2x
        val length = sqrt(nx * nx + ny * ny + nz * nz)
        val back = if (length > 0.000001f) -CELL_PROBE / length else 0f
        val front = if (length > 0.000001f) CELL_PROBE / length else 0f
        val cx = (v[0] + v[3] + v[6] + v[9]) * 0.25f
        val cy = (v[1] + v[4] + v[7] + v[10]) * 0.25f
        val cz = (v[2] + v[5] + v[8] + v[11]) * 0.25f
        bx = floor(cx + nx * back).toInt(); by = floor(cy + ny * back).toInt(); bz = floor(cz + nz * back).toInt()
        fx = floor(cx + nx * front).toInt(); fy = floor(cy + ny * front).toInt(); fz = floor(cz + nz * front).toInt()
        return this
    }

    private companion object {
        // Smaller than Minecraft's thinnest inset face (template_fire_side at 0.01/16 = 0.000625;
        // glow_lichen/sculk_vein at 0.1/16 = 0.00625) so inset quads stay inside their own cell.
        const val CELL_PROBE = 0.0005f
    }
}

private const val FULL_BLOCK_AREA = 6f
private const val REFERENCE_COVERAGE = 0.277f
private const val MAX_CELL_BOOST = 64f

class EmitterCells {
    private val level = FloatArray(4096)
    private val lightLevel = FloatArray(4096)
    private val emissiveArea = FloatArray(4096)
    private val partial = BooleanArray(4096)
    private val touched = IntArray(4096)
    private var touchedCount = 0

    internal val retainedBytes: Long
        get() = (level.size + lightLevel.size + emissiveArea.size) * Float.SIZE_BYTES.toLong() +
            partial.size + touched.size * Int.SIZE_BYTES.toLong()

    fun add(cell: Int, vanillaLevel: Float, quadArea: Float, coverage: Float, onBoundary: Boolean) {
        if (level[cell] == 0f) touched[touchedCount++] = cell
        level[cell] = maxOf(level[cell], if (vanillaLevel > 0f) vanillaLevel else 1f)
        lightLevel[cell] = maxOf(lightLevel[cell], vanillaLevel)
        emissiveArea[cell] += quadArea * coverage
        partial[cell] = partial[cell] || !onBoundary
    }

    fun emission(cell: Int): Float {
        val emitting = emissiveArea[cell]
        val boost = if (!partial[cell] || !(emitting > 0f) || lightLevel[cell] == 0f) 1f
        else (FULL_BLOCK_AREA * REFERENCE_COVERAGE / emitting).coerceIn(1f, MAX_CELL_BOOST)
        return level[cell] * boost
    }

    fun clear() {
        for (i in 0..<touchedCount) {
            val cell = touched[i]
            level[cell] = 0f; lightLevel[cell] = 0f; emissiveArea[cell] = 0f
            partial[cell] = false
        }
        touchedCount = 0
    }
}

internal fun quadArea(v: FloatArray): Float {
    val ax = v[6] - v[0]
    val ay = v[7] - v[1]
    val az = v[8] - v[2]
    val bx = v[9] - v[3]
    val by = v[10] - v[4]
    val bz = v[11] - v[5]
    val nx = ay * bz - az * by
    val ny = az * bx - ax * bz
    val nz = ax * by - ay * bx
    return 0.5f * sqrt(nx * nx + ny * ny + nz * nz)
}

internal fun quadOnCellBoundary(v: FloatArray): Boolean = (0..2).any { axis ->
    val a = v[axis]
    v[3 + axis] == a && v[6 + axis] == a && v[9 + axis] == a && abs(a - round(a)) < 1.0e-3f
}
