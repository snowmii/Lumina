package me.snowmii.lumina.scene.terrain

import com.mojang.blaze3d.vertex.VertexSorting
import me.snowmii.lumina.materials.AtlasAlphaMask
import me.snowmii.lumina.materials.BlockAtlasIngest
import me.snowmii.lumina.materials.Emission
import me.snowmii.lumina.materials.EmissiveSprites
import me.snowmii.lumina.materials.RELIEF_NONE
import me.snowmii.lumina.materials.RELIEF_SHARP
import me.snowmii.lumina.materials.RELIEF_SMOOTH
import me.snowmii.lumina.materials.ReliefSpriteTable
import me.snowmii.lumina.scene.EmitterCollector
import me.snowmii.lumina.scene.MeshBucket
import me.snowmii.lumina.scene.MeshBucketBuilder
import me.snowmii.lumina.scene.SectionEmitters
import me.snowmii.lumina.scene.SurfaceLight
import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.scene.UnseenLamp
import me.snowmii.lumina.setting.ReliefMode
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.renderer.SectionBufferBuilderPack
import net.minecraft.client.renderer.block.BlockAndTintGetter
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.RenderSectionRegion
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos
import net.minecraft.util.LightCoordsUtil
import net.minecraft.world.level.BlockGetter
import net.minecraft.world.level.Level
import net.minecraft.world.level.LightLayer
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.levelgen.Heightmap
import net.minecraft.world.level.lighting.LightEngine
import org.joml.Matrix4fc
import org.joml.Vector3f
import org.slf4j.LoggerFactory
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

internal class SectionBuildPacket(
    val key: Long,
    val request: Long,
    val mesh: MeshBucket,
    val emitters: SectionEmitters,
)

internal class CaptureScratch {
    val verts = FloatArray(12)
    val uvs = FloatArray(8)
    val builder = MeshBucketBuilder()
    val emitterCollector = EmitterCollector()
    val localVerts = FloatArray(12)
    val normal = FloatArray(3)
    val owner = BlockPos.MutableBlockPos()
    val front = BlockPos.MutableBlockPos()
    val corner = Vector3f()
}

internal object ReliefCapture {
    private const val EPS = 1e-3f
    private const val UV_EPS = 1e-5f

    fun flags(
        region: BlockGetter, owner: BlockPos, face: Direction, localVerts: FloatArray, uvs: FloatArray,
        mode: ReliefMode, sprites: ReliefSpriteTable,
    ): Int {
        if (mode == ReliefMode.OFF || !region.getBlockState(owner).isSolidRender) return 0
        val sprite = sprites.lookupFullSprite(
            minOf(uvs[0], uvs[2], uvs[4], uvs[6]), minOf(uvs[1], uvs[3], uvs[5], uvs[7]),
            maxOf(uvs[0], uvs[2], uvs[4], uvs[6]), maxOf(uvs[1], uvs[3], uvs[5], uvs[7]),
        ) ?: return 0
        if (sprite.width != sprite.height) return 0
        val marchMode = when (mode) {
            ReliefMode.SHARP -> RELIEF_SHARP
            ReliefMode.SMOOTH -> RELIEF_SMOOTH
            else -> sprite.mode
        }
        if (marchMode == RELIEF_NONE || !coversWholeFace(localVerts, face)) return 0

        var open = 0
        for (a in 0..<4) {
            val outward = Direction.getNearest(
                fromCentre(localVerts, 3, 0, a).roundToInt(),
                fromCentre(localVerts, 3, 1, a).roundToInt(),
                fromCentre(localVerts, 3, 2, a).roundToInt(),
                null,
            ) ?: return 0
            val du = fromCentre(uvs, 2, 0, a)
            val dv = fromCentre(uvs, 2, 1, a)
            if ((abs(du) > UV_EPS) == (abs(dv) > UV_EPS)) return 0
            val side = owner.relative(outward)
            if (occludes(region, side) || occludes(region, side.relative(face))) continue
            open = open or (1 shl if (du < -UV_EPS) 0 else if (du > UV_EPS) 1 else if (dv < 0f) 2 else 3)
        }
        return (marchMode shl TriangleRecord.RELIEF_MODE_SHIFT) or (open shl TriangleRecord.RELIEF_OPEN_SHIFT)
    }

    private fun coversWholeFace(localVerts: FloatArray, face: Direction): Boolean {
        val plane = if (face.axisDirection == Direction.AxisDirection.POSITIVE) 1f else 0f
        for (i in localVerts.indices) {
            val c = localVerts[i]
            if (i % 3 == face.axis.ordinal) {
                if (abs(c - plane) > EPS) return false
            } else if (abs(c) > EPS && abs(c - 1f) > EPS) return false
        }
        return true
    }

    /** Twice the offset from the quad's centre to the middle of the edge that leaves corner [a]. */
    private fun fromCentre(corners: FloatArray, stride: Int, component: Int, a: Int): Float {
        fun at(corner: Int) = corners[corner % 4 * stride + component]
        return (at(a) + at(a + 1) - at(a + 2) - at(a + 3)) * 0.5f
    }

    private fun occludes(region: BlockGetter, pos: BlockPos): Boolean =
        region.getBlockState(pos).let { it.canOcclude() && !it.occlusionShape.isEmpty }
}

/** Where rain falls, asked from mesher threads. */
internal interface RainProbe {
    fun rainsAt(pos: BlockPos): Boolean
    fun lowestOpenY(x: Int, z: Int): Int
}

internal class LevelRain(private val level: Level) : RainProbe {
    override fun rainsAt(pos: BlockPos): Boolean =
        level.getBiome(pos).value().getPrecipitationAt(pos, level.seaLevel) == Biome.Precipitation.RAIN

    override fun lowestOpenY(x: Int, z: Int): Int = level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z)
}

internal object SectionCapture {
    private const val FACE_PROBE = 1f / 32f
    /** Reaches past the rounding of a corner, but not across the gap between lichen and the block it grows on. */
    private val OWNER_PROBE = 16 * Math.ulp(SectionPos.SECTION_SIZE.toFloat())
    private const val RAIN_DRIFT_BLOCKS = 8f
    private const val FULL_REACH = 15
    private const val REACH_BITS = 4
    private val LAYERS = arrayOf(ChunkSectionLayer.SOLID, ChunkSectionLayer.CUTOUT, ChunkSectionLayer.TRANSLUCENT)

    fun capture(
        key: Long,
        request: Long,
        region: BlockAndTintGetter,
        rain: RainProbe,
        results: SectionCompiler.Results,
        opacityRegistry: AtlasOpacityRegistry?,
        reliefMode: ReliefMode,
        scratch: CaptureScratch,
    ): SectionBuildPacket {
        val builder = scratch.builder
        builder.clear()
        val origin = SectionPos.of(key).origin()
        for (layer in LAYERS) {
            val mesh = results.renderedLayers[layer] ?: continue
            val buf = mesh.vertexBuffer().duplicate().order(ByteOrder.nativeOrder())
            val format = mesh.drawState().format()
            val stride = format.vertexSize
            val posOff = format.getElement("Position")?.offset() ?: continue
            val colOff = format.getElement("Color")?.offset() ?: continue
            val uvOff = format.getElement("UV0")?.offset() ?: continue
            val lightOff = format.getElement("UV2")?.offset() ?: -1
            val vertsCount = mesh.drawState().vertexCount()
            var v = 0
            while (v + 3 < vertsCount) {
                var r = 1f
                var g = 1f
                var b = 1f
                var packedLight = 0
                var meshEm = 0
                for (c in 0..<4) {
                    val base = (v + c) * stride
                    for (i in 0..2) scratch.verts[c * 3 + i] = buf.getFloat(base + posOff + i * Float.SIZE_BYTES)
                    if (c == 0) {
                        r = (buf.get(base + colOff).toInt() and 0xFF) / 255f
                        g = (buf.get(base + colOff + 1).toInt() and 0xFF) / 255f
                        b = (buf.get(base + colOff + 2).toInt() and 0xFF) / 255f
                    }
                    if (lightOff >= 0) {
                        val light = buf.getInt(base + lightOff)
                        if (c == 0) packedLight = light
                        meshEm = maxOf(meshEm, Emission.unpackVertexLight(light.toShort()))
                    }
                    scratch.uvs[c * 2] = buf.getFloat(base + uvOff)
                    scratch.uvs[c * 2 + 1] = buf.getFloat(base + uvOff + 4)
                }
                addQuad(builder, scratch, region, rain, origin, reliefMode, layer, r, g, b, packedLight, meshEm)
                v += 4
            }
        }
        val bucket = builder.build(opacityRegistry)
        val emitters = scratch.emitterCollector.collect(origin) { add(bucket, feature = false) }
        val unseen = unseenLamps(region, origin, results.blockEntities)
        return SectionBuildPacket(key, request, bucket, if (unseen.isEmpty()) emitters else SectionEmitters(emitters.lights + unseen))
    }

    /** What a block entity in [drawn] shows of its light is up to its own model. */
    private fun unseenLamps(region: BlockGetter, origin: BlockPos, drawn: List<BlockEntity>): List<SurfaceLight> {
        val lamps = ArrayList<SurfaceLight>(0)
        val far = SectionPos.SECTION_SIZE - 1
        for (pos in BlockPos.betweenClosed(origin, origin.offset(far, far, far))) {
            val state = region.getBlockState(pos)
            if (state.lightEmission > 0 && !EmissiveSprites.showsLight(state) && drawn.none { it.blockPos == pos }) {
                lamps += UnseenLamp.at(pos, state.lightEmission)
            }
        }
        return lamps
    }

    /** Takes the quad in [scratch], its corners relative to [origin]. A [pose] moves it after its surroundings are read. */
    fun addQuad(
        builder: MeshBucketBuilder, scratch: CaptureScratch, region: BlockAndTintGetter, rain: RainProbe, origin: BlockPos,
        reliefMode: ReliefMode, layer: ChunkSectionLayer, r: Float, g: Float, b: Float, packedLight: Int, glow: Int, pose: Matrix4fc? = null,
    ) {
        val verts = scratch.verts
        val normal = scratch.normal
        val owner = scratch.owner
        val front = scratch.front
        val cx = (verts[0] + verts[3] + verts[6] + verts[9]) * 0.25f
        val cy = (verts[1] + verts[4] + verts[7] + verts[10]) * 0.25f
        val cz = (verts[2] + verts[5] + verts[8] + verts[11]) * 0.25f
        TriangleRecord.geometricNormal(
            verts[0], verts[1], verts[2], verts[3], verts[4], verts[5], verts[6], verts[7], verts[8], normal,
        )
        fun BlockPos.MutableBlockPos.setAlongNormal(distance: Float) = set(
            origin.x + floor(cx + normal[0] * distance).toInt(),
            origin.y + floor(cy + normal[1] * distance).toInt(),
            origin.z + floor(cz + normal[2] * distance).toInt(),
        )
        owner.setAlongNormal(-OWNER_PROBE)
        front.setAlongNormal(FACE_PROBE)
        val state = region.getBlockState(owner)
        val triLayer = when (layer) {
            ChunkSectionLayer.TRANSLUCENT ->
                if (TerrainBlockRules.blendsGlow(state)) TriangleRecord.LAYER_BLENDED else TriangleRecord.LAYER_TRANSLUCENT
            ChunkSectionLayer.CUTOUT -> TriangleRecord.LAYER_CUTOUT
            else -> TriangleRecord.LAYER_SOLID
        }
        val face = Direction.getApproximateNearest(normal[0], normal[1], normal[2])
        val translucent = triLayer == TriangleRecord.LAYER_TRANSLUCENT
        val isWater = translucent && TerrainBlockRules.isWater(state)
        if (isWater && face == Direction.UP) front.setWithOffset(owner, face)
        val frontState = region.getBlockState(front)
        if (translucent && isInnerInterface(state, isWater, frontState, front != owner)) return
        val thin = TerrainBlockRules.isThinSheet(state)
        var faceFlags = when {
            isWater -> TriangleRecord.FLAG_WATER
            TerrainBlockRules.isWater(frontState) -> TriangleRecord.FLAG_SUBMERGED
            else -> 0
        }
        if (translucent && !isWater) faceFlags = faceFlags or glassFlags(region, origin, state, frontState, owner, face)
        if (triLayer == TriangleRecord.LAYER_SOLID && reliefMode != ReliefMode.OFF) {
            for (i in verts.indices) scratch.localVerts[i] = verts[i] - when (i % 3) {
                0 -> owner.x - origin.x
                1 -> owner.y - origin.y
                else -> owner.z - origin.z
            }
            faceFlags = faceFlags or ReliefCapture.flags(
                region, owner, face, scratch.localVerts, scratch.uvs, reliefMode, BlockAtlasIngest.reliefSprites,
            )
        }
        val emission = Emission.terrainQuadRadiance(scratch.uvs, glow, state)
        val decal = triLayer == TriangleRecord.LAYER_CUTOUT && front != owner && state.isSolidRender
        val lightLevel = LightCoordsUtil.sky(packedLight) or (LightCoordsUtil.block(packedLight) shl 4)
        val rainReach = cornerRainReach(region, rain, origin, verts, face, front)
        if (pose != null) for (c in 0..<4) scratch.corner.set(verts, c * 3).mulPosition(pose).get(verts, c * 3)
        builder.addQuad(
            verts, scratch.uvs, triLayer, emission, r, g, b, thin, faceFlags, rainReach, lightLevel, decal,
        )
    }

    /** Light crosses one surface where two see-through blocks touch, so only one of the two faces is kept. */
    private fun isInnerInterface(own: BlockState, ownWater: Boolean, front: BlockState, acrossCells: Boolean): Boolean = when {
        !acrossCells -> false
        ownWater -> TerrainBlockRules.isWater(front) || TerrainBlockRules.isGlassInterface(front)
        else -> TerrainBlockRules.isGlassPane(own) && TerrainBlockRules.isGlassInterface(front)
    }

    private fun glassFlags(
        region: BlockGetter, origin: BlockPos, own: BlockState, front: BlockState, owner: BlockPos, face: Direction,
    ): Int {
        if (TerrainBlockRules.isGlassPane(own)) return TriangleRecord.THICKNESS_PANE shl TriangleRecord.THICKNESS_SHIFT
        if (!TerrainBlockRules.isGlassCube(own)) return 0
        val seam = if (TerrainBlockRules.isGlassInterface(front)) TriangleRecord.FLAG_GLASS_SEAM else 0
        val pos = owner.mutable()
        var blocks = 0
        do {
            blocks++
            pos.move(face, -1)
            if (!remeshedWith(origin, pos)) return seam
        } while (region.getBlockState(pos).`is`(own.block))
        return seam or (minOf(blocks, TriangleRecord.MAX_THICKNESS_BLOCKS) + 1 shl TriangleRecord.THICKNESS_SHIFT)
    }

    /** An edit re-meshes the sections touching it, so a mesh may only depend on blocks up to one outside its own section. */
    private fun remeshedWith(origin: BlockPos, pos: BlockPos): Boolean =
        pos.x - origin.x in -1..SectionPos.SECTION_SIZE && pos.y - origin.y in -1..SectionPos.SECTION_SIZE &&
            pos.z - origin.z in -1..SectionPos.SECTION_SIZE

    /** How much rain reaches each corner: the mean over the open cells that meet there, in front of the face. */
    private fun cornerRainReach(
        region: BlockAndTintGetter, rain: RainProbe, origin: BlockPos, verts: FloatArray, face: Direction, front: BlockPos,
    ): Int {
        if (!rain.rainsAt(front)) return 0
        val cell = BlockPos.MutableBlockPos()
        fun cells(axis: Direction.Axis, corner: Int): IntRange {
            if (axis == face.axis) return front.get(axis)..front.get(axis)
            val at = verts[corner * 3 + axis.ordinal]
            return origin.get(axis) + floor(at - FACE_PROBE).toInt()..origin.get(axis) + floor(at + FACE_PROBE).toInt()
        }
        var reach = 0
        for (corner in 0..<4) {
            var sum = 0f
            var open = 0
            for (x in cells(Direction.Axis.X, corner)) for (y in cells(Direction.Axis.Y, corner)) for (z in cells(Direction.Axis.Z, corner)) {
                if (region.getBlockState(cell.set(x, y, z)).canOcclude()) continue
                sum += rainAt(region, rain, cell)
                open++
            }
            val mean = if (open > 0) sum / open else rainAt(region, rain, front)
            reach = reach or ((mean * FULL_REACH).roundToInt() shl corner * REACH_BITS)
        }
        return reach
    }

    private fun rainAt(region: BlockAndTintGetter, rain: RainProbe, pos: BlockPos): Float {
        if (rain.lowestOpenY(pos.x, pos.z) <= pos.y) return 1f
        val shade = LightEngine.MAX_LEVEL - region.getBrightness(LightLayer.SKY, pos)
        return if (shade <= 0) 0f else (1f - shade / RAIN_DRIFT_BLOCKS).coerceAtLeast(0f)
    }
}

class RayOnlySectionCompiler(
    mc: Minecraft,
    private val wrapRayBuild: (() -> Results) -> Results,
) : SectionCompiler(
    false,
    mc.options.cutoutLeaves().get(),
    mc.modelManager.blockStateModelSet,
    mc.modelManager.fluidStateModelSet,
    mc.blockColors,
) {
    override fun compile(
        pos: SectionPos,
        region: RenderSectionRegion,
        sorting: VertexSorting,
        pack: SectionBufferBuilderPack,
    ): Results =
        wrapRayBuild { super.compile(pos, region, sorting, pack) }
}

internal class RequestedSectionMesher : AutoCloseable {
    private val logger = LoggerFactory.getLogger("lumina-mesher")
    val workerCount = maxOf(1, Runtime.getRuntime().availableProcessors() / 2)
    private val pool: ExecutorService =
        Executors.newFixedThreadPool(workerCount) { r ->
            Thread(r, "lumina-mesher").apply { isDaemon = true }
        }
    private val ready = ConcurrentLinkedQueue<MeshResult>()
    private val inFlight = AtomicInteger()
    private val scratchLocal = ThreadLocal.withInitial(::CaptureScratch)
    private val packs = ArrayList<SectionBufferBuilderPack>()
    private val packLocal = ThreadLocal.withInitial {
        SectionBufferBuilderPack().also { synchronized(packs) { packs += it } }
    }

    val meshingCount: Int get() = inFlight.get()
    val readyCount: Int get() = ready.size

    fun submit(
        key: Long,
        request: Long,
        level: ClientLevel,
        region: RenderSectionRegion,
        compiler: SectionCompiler,
        reliefMode: ReliefMode,
        ommMaxLevel: Int,
    ) {
        inFlight.incrementAndGet()
        val omm = if (ommMaxLevel > 0) AtlasOpacityRegistry.forMask(AtlasAlphaMask.current, ommMaxLevel) else null
        pool.execute {
            try {
                val pack = packLocal.get()
                val results = compiler.compile(SectionPos.of(key), region, VertexSorting.ORTHOGRAPHIC_Z, pack)
                val packet = SectionCapture.capture(key, request, region, LevelRain(level), results, omm, reliefMode, scratchLocal.get())
                results.release(); pack.clearAll()
                ready.add(MeshResult(key, request, packet, results.blockEntities))
            } catch (failure: Exception) {
                if (!pool.isShutdown) logger.warn("Section {} left empty: meshing failed", SectionPos.of(key), failure)
                ready.add(MeshResult(key, request, null, emptyList()))
            } finally {
                inFlight.decrementAndGet()
            }
        }
    }

    fun drain(maxNonEmpty: Int = Int.MAX_VALUE): List<MeshResult> {
        val out = ArrayList<MeshResult>()
        var nonEmpty = 0
        while (nonEmpty < maxNonEmpty) {
            val res = ready.poll() ?: break
            out += res
            if (res.mesh != null) nonEmpty++
        }
        return out
    }

    override fun close() {
        pool.shutdownNow()
        synchronized(packs) { packs.forEach(SectionBufferBuilderPack::close); packs.clear() }
    }
}
