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
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal class CaptureScratch {
    val quadVertices = FloatArray(12)
    val quadUvs = FloatArray(8)
    val quadColors = FloatArray(12)
    val builder = PackedTrianglesBuilder()
    val pos = BlockPos.MutableBlockPos()
    val cells = QuadCells()
    val packScratch = SectionPackScratch()
    private val rain = CachedRainProbe()

    @Volatile var retainedBytes = primitiveBytes()
        private set

    fun prepareRain(level: Level, origin: BlockPos): RainProbe = rain.apply { reset(level, origin) }
    fun finishCapture() { rain.releaseLevel(); retainedBytes = primitiveBytes() }

    private fun primitiveBytes(): Long = (quadVertices.size + quadUvs.size + quadColors.size) * Float.SIZE_BYTES.toLong() +
        builder.retainedBytes + rain.retainedBytes + packScratch.retainedBytes
}

private val TARGET_LAYERS = arrayOf(ChunkSectionLayer.SOLID, ChunkSectionLayer.CUTOUT, ChunkSectionLayer.TRANSLUCENT)
private const val RAIN_DRIFT_BLOCKS = 8f
private const val RAIN_CORNER_MAX = (1 shl PackedTriangles.CORNER_REACH_BITS) - 1
private const val HEIGHT_CACHE_SPAN = SECTION_SIZE + 3
private const val MAX_GLASS_RUN = 14
private const val INSET_SHEET_MAX_DEPTH = 1f / 16f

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

private class CachedRainProbe : RainProbe {
    private var level: Level? = null
    private var minX = 0; private var minY = 0; private var minZ = 0
    private val heights = IntArray(HEIGHT_CACHE_SPAN * HEIGHT_CACHE_SPAN)
    private val rains = ByteArray(HEIGHT_CACHE_SPAN * HEIGHT_CACHE_SPAN * HEIGHT_CACHE_SPAN)
    val retainedBytes: Long get() = heights.size * Int.SIZE_BYTES.toLong() + rains.size

    fun reset(level: Level, origin: BlockPos) {
        this.level = level; minX = origin.x - 1; minY = origin.y - 1; minZ = origin.z - 1
        heights.fill(Int.MIN_VALUE); rains.fill(0)
    }
    fun releaseLevel() { level = null }

    override fun rainsInBiome(pos: BlockPos): Boolean {
        val cx = pos.x - minX; val cy = pos.y - minY; val cz = pos.z - minZ
        if (cx !in 0..<HEIGHT_CACHE_SPAN || cy !in 0..<HEIGHT_CACHE_SPAN || cz !in 0..<HEIGHT_CACHE_SPAN) return queryRain(pos)
        val idx = (cy * HEIGHT_CACHE_SPAN + cz) * HEIGHT_CACHE_SPAN + cx
        if (rains[idx] == 0.toByte()) rains[idx] = if (queryRain(pos)) 2 else 1
        return rains[idx] == 2.toByte()
    }

    private fun queryRain(pos: BlockPos): Boolean {
        val cur = checkNotNull(level)
        return cur.getBiome(pos).value().getPrecipitationAt(pos, cur.seaLevel) == Biome.Precipitation.RAIN
    }

    override fun lowestOpenY(x: Int, z: Int): Int {
        val cx = x - minX; val cz = z - minZ
        if (cx !in 0..<HEIGHT_CACHE_SPAN || cz !in 0..<HEIGHT_CACHE_SPAN) {
            return checkNotNull(level).getHeight(Heightmap.Types.MOTION_BLOCKING, x, z)
        }
        val idx = cz * HEIGHT_CACHE_SPAN + cx
        if (heights[idx] == Int.MIN_VALUE) heights[idx] = checkNotNull(level).getHeight(Heightmap.Types.MOTION_BLOCKING, x, z)
        return heights[idx]
    }
}

fun interface SectionQuadConsumer {
    fun accept(layer: ChunkSectionLayer, vertices: FloatArray, uvs: FloatArray, colors: FloatArray, emission: Int)
}

fun captureSectionQuads(
    region: BlockAndTintGetter, origin: BlockPos, publish: (PackedTriangles) -> Unit,
    rain: RainProbe = RainProbe.NEVER, reliefMode: ReliefMode = LuminaConfig.reliefMode,
    reliefSprites: ReliefSpriteTable = PbrMaterialAtlases.reliefSprites,
    isWaterUv: (Float, Float) -> Boolean = PbrMaterialAtlases::isWater,
    walkQuads: (SectionQuadConsumer) -> Unit,
) = captureSectionQuads(region, origin, CaptureScratch(), publish, rain, reliefMode, reliefSprites, isWaterUv, walkQuads)

private fun captureSectionQuads(
    region: BlockAndTintGetter, origin: BlockPos, scratch: CaptureScratch, publish: (PackedTriangles) -> Unit,
    rain: RainProbe, reliefMode: ReliefMode, reliefSprites: ReliefSpriteTable,
    isWaterUv: (Float, Float) -> Boolean, walkQuads: (SectionQuadConsumer) -> Unit,
) {
    val builder = scratch.builder.also { it.clear() }
    walkQuads(SectionQuadConsumer { layer, vertices, uvs, colors, meshEmission ->
        val opaque = layer == ChunkSectionLayer.SOLID
        val translucent = layer == ChunkSectionLayer.TRANSLUCENT
        val cells = scratch.cells.of(vertices)
        val cell = cells.emitterCell
        val emits = Emission.quadEmits(uvs, meshEmission)
        val water = translucent && (isWaterUv(uvs[0], uvs[1]) || isWaterUv(uvs[4], uvs[5]))
        if (translucent && !water && isOccupiedGlassFace(region, origin, vertices, cells, scratch.pos)) return@SectionQuadConsumer
        if (water) {
            val front = frontState(region, origin, vertices, cells, true, scratch.pos)
            if (front != null && (TerrainBlockRules.isGlassCube(front) || TerrainBlockRules.isWater(front))) return@SectionQuadConsumer
            colors.fill(1f)
        }
        val cutout = layer == ChunkSectionLayer.CUTOUT
        if (cutout && isInsetFacingOccluder(region, origin, vertices, cells, scratch.pos, checkOpposite = false)) return@SectionQuadConsumer
        val quadState = if (inCaptureRegion(cells.bx, cells.by, cells.bz)) {
            region.getBlockState(scratch.pos.set(origin.x + cells.bx, origin.y + cells.by, origin.z + cells.bz))
        } else null
        val thin = quadState != null && TerrainBlockRules.isThinSheet(quadState)
        val relief = if (opaque && !thin) reliefFaceFlags(region, origin, vertices, uvs, cells, quadState, reliefMode, reliefSprites, scratch.pos) else 0
        val faceFlags = faceFlags(region, origin, vertices, cells, translucent, water, scratch.pos) or relief
        val rainReach = cornerRainReach(region, origin, vertices, rain, scratch.pos, cells)
        val allowTwin = cutout && !emits && allowCutoutBackFaceTwin(region, origin, vertices, cells, quadState, scratch.pos)
        val radiance = if (emits) Emission.terrainQuadRadiance(uvs, meshEmission, quadState) else 0f
        builder.appendQuad(
            vertices, uvs, colors, opaque, translucent, radiance, cell, cutout, thin, faceFlags, rainReach,
            allowBackFaceTwin = allowTwin, inwardSubmerged = allowTwin && quadState != null && TerrainBlockRules.isWater(quadState),
        )
    })
    builder.duplicateSingleSidedCutouts()
    builder.offsetCoplanarOverlays()
    publish(builder.borrowHw())
}

private fun allowCutoutBackFaceTwin(
    region: BlockAndTintGetter, origin: BlockPos, vertices: FloatArray, cells: QuadCells,
    quadState: BlockState?, pos: BlockPos.MutableBlockPos,
): Boolean {
    if (quadState != null && quadState.canOcclude()) return false
    if (isInsetFacingOccluder(region, origin, vertices, cells, pos, checkOpposite = true)) return false
    if (!cells.flat && !(cells.fx in 0..<SECTION_SIZE && cells.fy in 0..<SECTION_SIZE && cells.fz in 0..<SECTION_SIZE) &&
        inCaptureRegion(cells.fx, cells.fy, cells.fz)
    ) {
        val front = region.getBlockState(pos.set(origin.x + cells.fx, origin.y + cells.fy, origin.z + cells.fz))
        if (front.canOcclude() || front.block == quadState?.block || (quadState?.block is LeavesBlock && front.block is LeavesBlock) ||
            TerrainBlockRules.isGlassCube(front) || TerrainBlockRules.isWater(front)
        ) return false
    }
    return true
}

private fun quadDominantDirection(cells: QuadCells, axisAlignedOnly: Boolean = false): Direction? {
    val ax = abs(cells.nx); val ay = abs(cells.ny); val az = abs(cells.nz)
    val maxAxis = maxOf(ax, ay, az)
    if (maxAxis <= 1e-6f || (axisAlignedOnly && ax + ay + az > maxAxis * 1.01f)) return null
    return when {
        ax >= ay && ax >= az -> if (cells.nx > 0f) Direction.EAST else Direction.WEST
        ay >= az -> if (cells.ny > 0f) Direction.UP else Direction.DOWN
        else -> if (cells.nz > 0f) Direction.SOUTH else Direction.NORTH
    }
}

private fun isInsetFacingOccluder(
    region: BlockAndTintGetter, origin: BlockPos, vertices: FloatArray, cells: QuadCells,
    pos: BlockPos.MutableBlockPos, checkOpposite: Boolean,
): Boolean {
    if (!cells.flat) return false
    val quadDir = quadDominantDirection(cells, axisAlignedOnly = true) ?: return false
    val dir = if (checkOpposite) quadDir.opposite else quadDir
    val center = when (dir.axis) {
        Direction.Axis.X -> (vertices[0] + vertices[3] + vertices[6] + vertices[9]) * 0.25f - cells.bx
        Direction.Axis.Y -> (vertices[1] + vertices[4] + vertices[7] + vertices[10]) * 0.25f - cells.by
        Direction.Axis.Z -> (vertices[2] + vertices[5] + vertices[8] + vertices[11]) * 0.25f - cells.bz
    }
    val depth = if (dir.axisDirection == Direction.AxisDirection.POSITIVE) 1f - center else center
    if (depth !in 1e-6f..INSET_SHEET_MAX_DEPTH) return false
    val nx = cells.bx + dir.stepX; val ny = cells.by + dir.stepY; val nz = cells.bz + dir.stepZ
    if (!inCaptureRegion(nx, ny, nz)) return false
    val neighbor = region.getBlockState(pos.set(origin.x + nx, origin.y + ny, origin.z + nz))
    return neighbor.canOcclude() && Block.isFaceFull(neighbor.getFaceOcclusionShape(dir.opposite), dir.opposite)
}

private fun inCaptureRegion(x: Int, y: Int, z: Int) = x in -1..SECTION_SIZE && y in -1..SECTION_SIZE && z in -1..SECTION_SIZE

private fun isTranslucentGlassCube(state: BlockState): Boolean =
    TerrainBlockRules.isGlassCube(state) && (state.block != Blocks.GLASS || (PbrMaterialAtlases.clearGlassTranslucent ?: true))

private fun directionFromStep(dx: Int, dy: Int, dz: Int): Direction? = when {
    dx == 1 && dy == 0 && dz == 0 -> Direction.EAST; dx == -1 && dy == 0 && dz == 0 -> Direction.WEST
    dx == 0 && dy == 1 && dz == 0 -> Direction.UP; dx == 0 && dy == -1 && dz == 0 -> Direction.DOWN
    dx == 0 && dy == 0 && dz == 1 -> Direction.SOUTH; dx == 0 && dy == 0 && dz == -1 -> Direction.NORTH
    else -> null
}

private fun isOccupiedGlassFace(
    region: BlockAndTintGetter, origin: BlockPos, vertices: FloatArray, cells: QuadCells, pos: BlockPos.MutableBlockPos,
): Boolean {
    if (cells.flat || !inCaptureRegion(cells.bx, cells.by, cells.bz) || !inCaptureRegion(cells.fx, cells.fy, cells.fz)) return false
    val dir = directionFromStep(cells.fx - cells.bx, cells.fy - cells.by, cells.fz - cells.bz) ?: return false
    val own = region.getBlockState(pos.set(origin.x + cells.bx, origin.y + cells.by, origin.z + cells.bz))
    val ownGlass = TerrainBlockRules.isGlassCube(own)
    if (!ownGlass && !TerrainBlockRules.isGlassPane(own)) return false
    val front = region.getBlockState(pos.set(origin.x + cells.fx, origin.y + cells.fy, origin.z + cells.fz))
    if (front.canOcclude() && Block.isFaceFull(front.getFaceOcclusionShape(dir.opposite), dir.opposite)) return true
    if (ownGlass) return front.block == own.block
    if (isTranslucentGlassCube(front)) return true
    if (!TerrainBlockRules.isGlassPane(front) || front.block != own.block) return false
    if (dir.axis.isHorizontal) {
        val ownProp = CrossCollisionBlock.PROPERTY_BY_DIRECTION[dir] ?: return false
        val frontProp = CrossCollisionBlock.PROPERTY_BY_DIRECTION[dir.opposite] ?: return false
        return own.getValue(ownProp) && front.getValue(frontProp)
    }
    val cx = (vertices[0] + vertices[3] + vertices[6] + vertices[9]) * 0.25f - cells.bx
    val cz = (vertices[2] + vertices[5] + vertices[8] + vertices[11]) * 0.25f - cells.bz
    return when {
        cz < 0.4375f -> front.getValue(CrossCollisionBlock.NORTH); cz > 0.5625f -> front.getValue(CrossCollisionBlock.SOUTH)
        cx < 0.4375f -> front.getValue(CrossCollisionBlock.WEST); cx > 0.5625f -> front.getValue(CrossCollisionBlock.EAST)
        else -> true
    }
}

private fun frontState(
    region: BlockAndTintGetter, origin: BlockPos, vertices: FloatArray, cells: QuadCells, water: Boolean, pos: BlockPos.MutableBlockPos,
): BlockState? {
    var fx = cells.fx; var fy = cells.fy; var fz = cells.fz
    if (water && cells.flat) {
        quadDominantDirection(cells)?.let { dir ->
            val outward = when (dir) {
                Direction.UP -> true; Direction.DOWN -> false
                else -> {
                    val center = if (dir.axis == Direction.Axis.X) (vertices[0] + vertices[3] + vertices[6] + vertices[9]) * 0.25f - cells.bx
                    else (vertices[2] + vertices[5] + vertices[8] + vertices[11]) * 0.25f - cells.bz
                    if (dir.axisDirection == Direction.AxisDirection.POSITIVE) center > 0.5f else center < 0.5f
                }
            }
            if (outward) { fx += dir.stepX; fy += dir.stepY; fz += dir.stepZ }
        }
    }
    return if (inCaptureRegion(fx, fy, fz)) region.getBlockState(pos.set(origin.x + fx, origin.y + fy, origin.z + fz)) else null
}

private fun faceFlags(
    region: BlockAndTintGetter, origin: BlockPos, vertices: FloatArray, cells: QuadCells,
    translucent: Boolean, water: Boolean, pos: BlockPos.MutableBlockPos,
): Int {
    if (water) return TriangleRecord.FLAG_WATER
    val front = frontState(region, origin, vertices, cells, false, pos) ?: return 0
    val flags = if (TerrainBlockRules.isWater(front)) TriangleRecord.FLAG_SUBMERGED else 0
    if (!translucent || !inCaptureRegion(cells.bx, cells.by, cells.bz)) return flags
    val own = region.getBlockState(pos.set(origin.x + cells.bx, origin.y + cells.by, origin.z + cells.bz))
    if (TerrainBlockRules.isGlassPane(own)) return flags or (TriangleRecord.THICKNESS_PANE shl TriangleRecord.THICKNESS_SHIFT)
    if (!TerrainBlockRules.isGlassCube(own)) return flags
    val seam = if (isTranslucentGlassCube(front)) TriangleRecord.FLAG_GLASS_SEAM else 0
    val step = directionFromStep(cells.bx - cells.fx, cells.by - cells.fy, cells.bz - cells.fz) ?: return flags or seam
    var x = cells.bx; var y = cells.by; var z = cells.bz; var run = 0; var beyond: BlockState? = own
    while (beyond != null && beyond.block == own.block) {
        run++; x += step.stepX; y += step.stepY; z += step.stepZ
        beyond = if (inCaptureRegion(x, y, z)) region.getBlockState(pos.set(origin.x + x, origin.y + y, origin.z + z)) else null
    }
    return flags or seam or if (beyond != null) (minOf(run, MAX_GLASS_RUN) + 1) shl TriangleRecord.THICKNESS_SHIFT else 0
}

internal fun cornerRainReach(
    region: BlockAndTintGetter, origin: BlockPos, vertices: FloatArray, rain: RainProbe,
    pos: BlockPos.MutableBlockPos, cells: QuadCells = QuadCells().of(vertices),
): Int {
    if (rain === RainProbe.NEVER || !inCaptureRegion(cells.fx, cells.fy, cells.fz)) return 0
    val anx = abs(cells.nx); val any = abs(cells.ny); val anz = abs(cells.nz)
    val faceAxis = when { any >= anx && any >= anz -> 1; anx >= anz -> 0; else -> 2 }
    val upwardInside = faceAxis == 1 && cells.flat && cells.ny > 0f
    val a1 = if (faceAxis == 0) 1 else 0; val a2 = if (faceAxis == 2) 1 else 2
    val frontLocal = when (faceAxis) { 0 -> cells.fx; 1 -> if (upwardInside) cells.fy + 1 else cells.fy; else -> cells.fz }
    fun exposure(wx: Int, wy: Int, wz: Int): Float {
        pos.set(wx, wy, wz)
        val exp = if (rain.lowestOpenY(wx, wz) <= wy) 1f else {
            val sky = region.getBrightness(LightLayer.SKY, pos)
            if (sky >= LightEngine.MAX_LEVEL) 0f else (1f - (LightEngine.MAX_LEVEL - sky) / RAIN_DRIFT_BLOCKS).coerceIn(0f, 1f)
        }
        return if (exp > 0f && rain.rainsInBiome(pos)) exp else 0f
    }
    var reach = 0
    for (corner in 0..3) {
        val v1 = vertices[corner * 3 + a1]; val v2 = vertices[corner * 3 + a2]
        var sum = 0f; var samples = 0
        for (c1 in floor(v1 - 0.05f).toInt()..floor(v1 + 0.05f).toInt()) for (c2 in floor(v2 - 0.05f).toInt()..floor(v2 + 0.05f).toInt()) {
            val lx = if (faceAxis == 0) frontLocal else c1
            val ly = if (faceAxis == 1) frontLocal else if (faceAxis == 0) c1 else c2
            val lz = if (faceAxis == 2) frontLocal else c2
            if (!inCaptureRegion(lx, ly, lz)) continue
            val wx = origin.x + lx; val wy = origin.y + ly; val wz = origin.z + lz
            if (region.getBlockState(pos.set(wx, wy, wz)).canOcclude()) continue
            sum += exposure(wx, wy, wz); samples++
        }
        val avg = if (samples > 0) sum / samples else exposure(origin.x + cells.fx, origin.y + if (upwardInside && cells.fy < SECTION_SIZE) cells.fy + 1 else cells.fy, origin.z + cells.fz)
        reach = reach or ((avg * RAIN_CORNER_MAX).roundToInt().coerceIn(0, RAIN_CORNER_MAX) shl (corner * PackedTriangles.CORNER_REACH_BITS))
    }
    return reach
}

internal fun captureSectionMeshes(
    region: RenderSectionRegion, origin: BlockPos, results: SectionCompiler.Results, scratch: CaptureScratch, publish: (PackedTriangles) -> Unit,
) {
    if (results.renderedLayers.isEmpty()) return publish(PackedTriangles.EMPTY)
    val rain = scratch.prepareRain((region as RenderSectionRegionAccessor).`lumina$getLevel`(), origin)
    try {
        captureSectionQuads(region, origin, scratch, publish, rain, LuminaConfig.reliefMode, PbrMaterialAtlases.reliefSprites, PbrMaterialAtlases::isWater) { consumer ->
            walkMeshQuads(results, scratch) { layer, _, _, vertices, uvs, colors, emission -> consumer.accept(layer, vertices, uvs, colors, emission) }
        }
    } finally {
        scratch.finishCapture()
    }
}

internal fun walkMeshQuads(
    results: SectionCompiler.Results, scratch: CaptureScratch = CaptureScratch(),
    block: (ChunkSectionLayer, Boolean, Boolean, FloatArray, FloatArray, FloatArray, Int) -> Unit,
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
        val v = scratch.quadVertices; val u = scratch.quadUvs; val c = scratch.quadColors
        for (quad in 0..<draw.vertexCount() / 4) {
            var emission = 0
            for (vertex in 0..<4) {
                val vo = (quad * 4 + vertex) * stride
                if (light != null) emission = maxOf(emission, Emission.unpackVertexLight(buffer.getShort(buffer.position() + light.offset() + vo)))
                val po = buffer.position() + position.offset() + vo
                v[vertex * 3] = buffer.getFloat(po); v[vertex * 3 + 1] = buffer.getFloat(po + 4); v[vertex * 3 + 2] = buffer.getFloat(po + 8)
                val uo = buffer.position() + uv.offset() + vo
                u[vertex * 2] = buffer.getFloat(uo); u[vertex * 2 + 1] = buffer.getFloat(uo + 4)
                val co = buffer.position() + color.offset() + vo
                c[vertex * 3] = (buffer.get(co).toInt() and 0xFF) / 255f
                c[vertex * 3 + 1] = (buffer.get(co + 1).toInt() and 0xFF) / 255f
                c[vertex * 3 + 2] = (buffer.get(co + 2).toInt() and 0xFF) / 255f
            }
            block(layer, layer == ChunkSectionLayer.SOLID, layer == ChunkSectionLayer.TRANSLUCENT, v, u, c, emission)
        }
    }
}

internal class QuadCells {
    var bx = 0; var by = 0; var bz = 0
    var fx = 0; var fy = 0; var fz = 0
    var nx = 0f; var ny = 0f; var nz = 0f
    val flat: Boolean get() = bx == fx && by == fy && bz == fz
    val emitterCell: Int
        get() = bx.coerceIn(0, SECTION_SIZE - 1) + by.coerceIn(0, SECTION_SIZE - 1) * SECTION_SIZE +
            bz.coerceIn(0, SECTION_SIZE - 1) * SECTION_SIZE * SECTION_SIZE

    fun of(v: FloatArray): QuadCells {
        nx = (v[4] - v[1]) * (v[8] - v[2]) - (v[5] - v[2]) * (v[7] - v[1])
        ny = (v[5] - v[2]) * (v[6] - v[0]) - (v[3] - v[0]) * (v[8] - v[2])
        nz = (v[3] - v[0]) * (v[7] - v[1]) - (v[4] - v[1]) * (v[6] - v[0])
        val len = sqrt(nx * nx + ny * ny + nz * nz)
        val probe = if (len > 1e-6f) 0.0005f / len else 0f
        val cx = (v[0] + v[3] + v[6] + v[9]) * 0.25f
        val cy = (v[1] + v[4] + v[7] + v[10]) * 0.25f
        val cz = (v[2] + v[5] + v[8] + v[11]) * 0.25f
        bx = floor(cx - nx * probe).toInt(); by = floor(cy - ny * probe).toInt(); bz = floor(cz - nz * probe).toInt()
        fx = floor(cx + nx * probe).toInt(); fy = floor(cy + ny * probe).toInt(); fz = floor(cz + nz * probe).toInt()
        return this
    }
}

