package me.snowmii.lumina.scene.terrain

import com.mojang.blaze3d.vertex.VertexSorting
import me.snowmii.lumina.materials.AtlasAlphaMask
import me.snowmii.lumina.materials.BlockAtlasIngest
import me.snowmii.lumina.materials.Emission
import me.snowmii.lumina.materials.RELIEF_NONE
import me.snowmii.lumina.materials.ReliefSpriteTable
import me.snowmii.lumina.scene.MeshBucket
import me.snowmii.lumina.scene.MeshBucketBuilder
import me.snowmii.lumina.scene.SectionEmitters
import me.snowmii.lumina.scene.TriangleRecord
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
import net.minecraft.world.level.Level
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.levelgen.Heightmap
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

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
    val pos = BlockPos.MutableBlockPos()
}

internal object ReliefCapture {
    fun solidFlags(
        state: BlockState,
        level: BlockAndTintGetter,
        pos: BlockPos,
        uvs: FloatArray,
        relief: ReliefSpriteTable,
    ): Int {
        if (relief === ReliefSpriteTable.EMPTY || state.isAir || !state.isSolidRender) return 0
        val u0 = minOf(uvs[0], uvs[2], uvs[4], uvs[6])
        val u1 = maxOf(uvs[0], uvs[2], uvs[4], uvs[6])
        val v0 = minOf(uvs[1], uvs[3], uvs[5], uvs[7])
        val v1 = maxOf(uvs[1], uvs[3], uvs[5], uvs[7])
        val sp = relief.lookupFullSprite(u0, v0, u1, v1) ?: return 0
        if (sp.mode == RELIEF_NONE) return 0
        var open = 0
        var bit = 0
        for (dir in arrayOf(Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST)) {
            if (!Block.shouldRenderFace(state, level.getBlockState(pos.relative(dir)), dir)) {
                bit++; continue
            }
            open = open or (1 shl bit++)
        }
        return (sp.mode shl TriangleRecord.RELIEF_MODE_SHIFT) or (open shl TriangleRecord.RELIEF_OPEN_SHIFT)
    }
}

internal object SectionCapture {
    private val LAYERS = arrayOf(ChunkSectionLayer.SOLID, ChunkSectionLayer.CUTOUT, ChunkSectionLayer.TRANSLUCENT)

    fun capture(
        key: Long,
        request: Long,
        level: ClientLevel,
        results: SectionCompiler.Results,
        opacityRegistry: AtlasOpacityRegistry?,
        reliefEnabled: Boolean,
        scratch: CaptureScratch,
    ): SectionBuildPacket {
        val builder = scratch.builder
        builder.clear()
        val origin = SectionPos.of(key).origin()
        val relief = if (reliefEnabled) BlockAtlasIngest.reliefSprites else ReliefSpriteTable.EMPTY
        val pos = scratch.pos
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
            val triLayer = when (layer) {
                ChunkSectionLayer.TRANSLUCENT -> TriangleRecord.LAYER_TRANSLUCENT
                ChunkSectionLayer.CUTOUT -> TriangleRecord.LAYER_CUTOUT
                else -> TriangleRecord.LAYER_SOLID
            }
            var v = 0
            while (v + 3 < vertsCount) {
                var cx = 0f
                var cy = 0f
                var cz = 0f
                var r = 1f
                var g = 1f
                var b = 1f
                var packedLight = 0
                var meshEm = 0
                for (c in 0..<4) {
                    val base = (v + c) * stride
                    val px = buf.getFloat(base + posOff)
                    val py = buf.getFloat(base + posOff + 4)
                    val pz = buf.getFloat(base + posOff + 8)
                    scratch.verts[c * 3] = px; scratch.verts[c * 3 + 1] = py; scratch.verts[c * 3 + 2] = pz
                    cx += px; cy += py; cz += pz
                    if (c == 0) {
                        r = (buf.get(base + colOff).toInt() and 0xFF) / 255f
                        g = (buf.get(base + colOff + 1).toInt() and 0xFF) / 255f
                        b = (buf.get(base + colOff + 2).toInt() and 0xFF) / 255f
                    }
                    if (lightOff >= 0) {
                        val lv = buf.getShort(base + lightOff).toInt() and 0xFFFF
                        if (c == 0) packedLight = lv
                        meshEm = maxOf(meshEm, Emission.unpackVertexLight(lv.toShort()))
                    }
                    scratch.uvs[c * 2] = buf.getFloat(base + uvOff)
                    scratch.uvs[c * 2 + 1] = buf.getFloat(base + uvOff + 4)
                }
                cx *= 0.25f; cy *= 0.25f; cz *= 0.25f
                pos.set(origin.x + cx.toInt(), origin.y + cy.toInt(), origin.z + cz.toInt())
                val state = level.getBlockState(pos)
                val isWater = TerrainBlockRules.isWater(state)
                val thin = TerrainBlockRules.isThinSheet(state)
                val submerged = !isWater && !state.fluidState.isEmpty
                var faceFlags = if (submerged) TriangleRecord.FLAG_SUBMERGED else 0
                if (isWater && triLayer == TriangleRecord.LAYER_TRANSLUCENT) faceFlags = faceFlags or TriangleRecord.FLAG_WATER
                if (triLayer == TriangleRecord.LAYER_TRANSLUCENT && TerrainBlockRules.isGlassPane(state)) {
                    faceFlags = faceFlags or (TriangleRecord.THICKNESS_PANE shl TriangleRecord.THICKNESS_SHIFT)
                }
                if (triLayer == TriangleRecord.LAYER_SOLID && reliefEnabled) {
                    faceFlags = faceFlags or ReliefCapture.solidFlags(state, level, pos, scratch.uvs, relief)
                }
                val emRad = if (Emission.quadEmits(scratch.uvs, meshEm)) Emission.terrainQuadRadiance(
                    scratch.uvs,
                    meshEm,
                    state,
                ) else 0f
                val rain = if (rainsAbove(level, pos)) 15 else 0
                val sky = (packedLight ushr 4) and 0xF
                val lightLevel = sky or ((packedLight and 0xF) shl 4)
                builder.addQuad(scratch.verts, scratch.uvs, triLayer, emRad, r, g, b, thin, faceFlags, rain, lightLevel)
                v += 4
            }
        }
        val bucket = builder.build(opacityRegistry)
        val emitters = SectionEmitters.collect(key, bucket)
        return SectionBuildPacket(key, request, bucket, emitters)
    }

    private fun rainsAbove(level: Level, pos: BlockPos): Boolean {
        val topY = level.getHeight(Heightmap.Types.MOTION_BLOCKING, pos.x, pos.z)
        return pos.y >= topY - 1 && level.getBiome(pos).value()
            .getPrecipitationAt(pos, level.seaLevel) == Biome.Precipitation.RAIN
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
    private val pool: ExecutorService =
        Executors.newFixedThreadPool(maxOf(1, Runtime.getRuntime().availableProcessors() / 2)) { r ->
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
        reliefEnabled: Boolean,
        ommMaxLevel: Int,
    ) {
        inFlight.incrementAndGet()
        val omm = if (ommMaxLevel > 0) AtlasOpacityRegistry.forMask(AtlasAlphaMask.current, ommMaxLevel) else null
        pool.execute {
            try {
                val pack = packLocal.get()
                val results = compiler.compile(SectionPos.of(key), region, VertexSorting.ORTHOGRAPHIC_Z, pack)
                val packet = SectionCapture.capture(key, request, level, results, omm, reliefEnabled, scratchLocal.get())
                results.release(); pack.clearAll()
                ready.add(MeshResult(key, request, if (packet.mesh.triangleCount > 0) packet else null))
            } catch (_: Throwable) {
                ready.add(MeshResult(key, request, null))
            } finally {
                inFlight.decrementAndGet()
            }
        }
    }

    fun drain(): List<MeshResult> {
        val out = ArrayList<MeshResult>()
        while (true) out += ready.poll() ?: break
        return out
    }

    override fun close() {
        pool.shutdownNow()
        synchronized(packs) { packs.forEach(SectionBufferBuilderPack::close); packs.clear() }
    }
}
