package me.snowmii.lumina.scene.features

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import me.snowmii.lumina.scene.BlasGeometry
import me.snowmii.lumina.scene.DynamicBlasHandle
import me.snowmii.lumina.scene.DynamicBlasItem
import me.snowmii.lumina.scene.LightSink
import me.snowmii.lumina.scene.MeshBucket
import me.snowmii.lumina.scene.SectionEmitters
import me.snowmii.lumina.scene.StaticBlas
import me.snowmii.lumina.scene.StaticBlasManager
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.textures.BindlessTextureRegistry
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.barrierAfterTransfer
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.debug.FrameInstrumentation
import me.snowmii.lumina.vk.memory.UploadArenas
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.renderer.state.level.QuadParticleRenderState
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.phys.Vec3
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteOrder

internal class FeatureScene(
    private val context: VulkanContext,
    private val lightSink: LightSink,
    private val blasManager: StaticBlasManager,
    textures: BindlessTextureRegistry,
) : AutoCloseable {
    private val capture = FeatureCapture(textures)
    private val dynamicStream = FeatureStream()
    private val viewerStream = FeatureStream()
    private val stillBeStream = FeatureStream()
    private val stillBes = Long2ObjectOpenHashMap<StaticBlas>()
    private val emptyStillBes = LongOpenHashSet()
    private var dynamicCount = 0
    private var dynamicGeomCount = 0

    fun invalidateBlock(pos: BlockPos, token: CompletionToken) {
        val key = pos.asLong()
        emptyStillBes.remove(key)
        stillBes.remove(key)?.let { blasManager.retire(token, it); lightSink.removeFeatureSection(key) }
    }

    fun unloadColumn(chunk: ChunkPos, token: CompletionToken) {
        val cx = chunk.x()
        val cz = chunk.z()
        val it = stillBes.long2ObjectEntrySet().fastIterator()
        while (it.hasNext()) {
            val e = it.next()
            val p = BlockPos.of(e.longKey)
            if (SectionPos.blockToSectionCoord(p.x) == cx && SectionPos.blockToSectionCoord(p.z) == cz) {
                blasManager.retire(token, e.value)
                lightSink.removeFeatureSection(e.longKey)
                it.remove()
            }
        }
        val eit = emptyStillBes.iterator()
        while (eit.hasNext()) {
            val p = BlockPos.of(eit.nextLong())
            if (SectionPos.blockToSectionCoord(p.x) == cx && SectionPos.blockToSectionCoord(p.z) == cz) eit.remove()
        }
    }

    fun recordFrame(
        cmd: VkCommandBuffer,
        arenas: UploadArenas,
        level: ClientLevel,
        cameraPos: Vec3,
        partialTick: Float,
        anchorX: Int,
        anchorY: Int,
        anchorZ: Int,
        particles: QuadParticleRenderState?,
        includeViewer: Boolean,
        outDynamicRows: ArrayList<DynamicBlasHandle>,
    ): Int {
        val mc = Minecraft.getInstance()
        val viewer: Entity? = mc.cameraEntity
        dynamicStream.clear()
        viewerStream.clear()
        lightSink.clearDynamic()

        FrameInstrumentation.begin("entities")
        for (entity in level.entitiesForRendering()) {
            val isViewer = entity === viewer
            if (isViewer && !includeViewer) continue
            capture.captureEntity(entity, anchorX, anchorY, anchorZ, partialTick, if (isViewer) viewerStream else dynamicStream)
        }
        FrameInstrumentation.end()
        if (particles != null) FrameInstrumentation.cpu("particles").use {
            capture.captureParticles(particles, anchorX, anchorY, anchorZ, cameraPos, dynamicStream)
        }

        val builtStill = ArrayList<Pair<MeshBucket, Int>>()
        val stillKeys = ArrayList<Long>()
        FrameInstrumentation.begin("block-entities")
        val radius = mc.options.effectiveRenderDistance.coerceAtMost(12)
        val camChunkX = SectionPos.blockToSectionCoord(anchorX)
        val camChunkZ = SectionPos.blockToSectionCoord(anchorZ)
        for (cz in (camChunkZ - radius)..(camChunkZ + radius)) for (cx in (camChunkX - radius)..(camChunkX + radius)) {
            val chunk = level.chunkSource.getChunkNow(cx, cz) ?: continue
            for (be: BlockEntity in chunk.blockEntities.values) {
                val ticking = be.blockState.getTicker(level, be.type) != null
                if (ticking) {
                    capture.captureBlockEntity(be, anchorX, anchorY, anchorZ, partialTick, dynamicStream)
                } else {
                    val key = be.blockPos.asLong()
                    if (stillBes.containsKey(key) || emptyStillBes.contains(key)) continue
                    stillBeStream.clear()
                    capture.captureBlockEntity(be, be.blockPos.x, be.blockPos.y, be.blockPos.z, partialTick, stillBeStream)
                    val mesh = stillBeStream.buildMesh()
                    if (mesh.triangleCount > 0) {
                        val emitters = SectionEmitters.collect(SectionPos.of(be.blockPos).asLong(), mesh)
                        val lightBase = lightSink.putFeatureSection(key, emitters)
                        builtStill += mesh to lightBase
                        stillKeys += key
                    } else {
                        emptyStillBes.add(key)
                    }
                }
            }
        }
        FrameInstrumentation.end()
        if (builtStill.isNotEmpty()) {
            val built = blasManager.buildBatchStatic(cmd, arenas, builtStill)
            for (i in built.indices) stillBes.put(stillKeys[i], built[i])
        }

        val items = ArrayList<DynamicBlasItem>(2)
        val anchorOrigin = BlockPos(anchorX, anchorY, anchorZ)
        var anyCopied = false
        fun uploadMesh(mesh: MeshBucket, mask: Int, emitterOwner: Long) {
            if (mesh.triangleCount == 0) return
            val geoms = ArrayList<BlasGeometry>(2)
            if (mesh.hasSolid) geoms += BlasGeometry(mesh.opaqueTriCount, true, mesh.opaqueQuadCount, true)
            if (mesh.hasNonOpaque) geoms += BlasGeometry(mesh.nonOpaqueTriCount, false, mesh.nonOpaqueQuadCount, true)
            val posBytes = mesh.triangleCount.toLong() * TerrainLayout.TRIANGLE_VERTEX_BYTES
            val recBytes = mesh.recordCount.toLong() * TriangleRecord.BYTES
            val posStage = arenas.staging.allocate(posBytes, 16L)
            val recStage = arenas.staging.allocate(recBytes, 32L)
            mesh.writePositions(posStage.mapped().order(ByteOrder.LITTLE_ENDIAN))
            mesh.writeRecords(recStage.mapped().order(ByteOrder.LITTLE_ENDIAN))
            val dstPos = arenas.scratch.allocate(posBytes, 16L)
            val dstRec = arenas.scratch.allocate(recBytes, 32L)
            cmd.copyBuffer(posStage.buffer.handle(), dstPos.buffer.handle(), posBytes, posStage.offset, dstPos.offset)
            cmd.copyBuffer(recStage.buffer.handle(), dstRec.buffer.handle(), recBytes, recStage.offset, dstRec.offset)
            val emitters = SectionEmitters.collect(SectionPos.of(anchorOrigin).asLong(), mesh)
            val lightBase = if (emitters.lights.isNotEmpty()) {
                lightSink.putDynamicEmitter(emitterOwner, anchorOrigin, emitters.lights.flatMap { it.quads })
            } else 0
            items += DynamicBlasItem(geoms, dstPos.address, dstRec.address, mask shl 24, anchorX, anchorY, anchorZ, lightBase)
            anyCopied = true
        }
        FrameInstrumentation.begin("feature-upload")
        uploadMesh(dynamicStream.buildMesh(), TerrainLayout.INSTANCE_MASK_OPAQUE, 0L)
        uploadMesh(viewerStream.buildMesh(), TerrainLayout.INSTANCE_MASK_VIEWER, 1L)
        if (anyCopied) cmd.barrierAfterTransfer()
        FrameInstrumentation.end()
        val handles = FrameInstrumentation.gpu(cmd, "feature-blas").use { blasManager.buildDynamicBatch(cmd, arenas, items) }
        outDynamicRows.addAll(handles)
        dynamicCount = handles.size
        dynamicGeomCount = handles.sumOf { it.item.geometries.size }
        return dynamicGeomCount
    }

    fun stillCount(): Int = stillBes.size
    fun dynamicCount(): Int = dynamicCount
    fun dynamicGeomCount(): Int = dynamicGeomCount
    fun forEachStill(action: (Long, StaticBlas) -> Unit) {
        val it = stillBes.long2ObjectEntrySet().fastIterator()
        while (it.hasNext()) {
            val e = it.next(); action(e.longKey, e.value)
        }
    }

    fun clear(token: CompletionToken? = null) {
        stillBes.values.forEach { if (token != null) blasManager.retire(token, it) else it.close() }
        stillBes.clear(); emptyStillBes.clear(); capture.clearCache()
        lightSink.clearFeatures(); lightSink.clearDynamic()
        dynamicCount = 0; dynamicGeomCount = 0
    }

    override fun close() = clear()
}
