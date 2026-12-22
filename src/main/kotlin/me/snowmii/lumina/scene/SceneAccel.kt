package me.snowmii.lumina.scene

import it.unimi.dsi.fastutil.longs.LongArrayList
import me.snowmii.lumina.materials.Emission
import me.snowmii.lumina.scene.features.FeatureScene
import me.snowmii.lumina.scene.terrain.RequestedSectionMesher
import me.snowmii.lumina.scene.terrain.TerrainSections
import me.snowmii.lumina.textures.BindlessTextureRegistry
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.setting.ReliefMode
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.accel.maxOpacityMicromapLevel
import me.snowmii.lumina.vk.commands.barrierAfterTransfer
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.debug.FrameInstrumentation
import me.snowmii.lumina.vk.memory.UploadArenas
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.renderer.chunk.RenderRegionCache
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.client.renderer.state.level.QuadParticleRenderState
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.phys.Vec3
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SceneAccel internal constructor(
    private val context: VulkanContext,
    private val lightSink: LightSink = NoOpLightSink,
    textures: BindlessTextureRegistry,
) : AutoCloseable {
    class Bindings internal constructor(
        val tlasHandle: Long,
        val geometryTableHandle: Long,
        val proxyRequestBufferHandle: Long,
        val proxyRequestSizeBytes: Long,
        val anchorVersion: Long,
        val hasProxies: Boolean,
        private val proxy: ProxyAabbBlas,
        private val tlas: TlasRing,
    ) {
        fun clearProxyRequests(cmd: VkCommandBuffer) = proxy.clearRequests(cmd)
        fun recordProxyReadback(cmd: VkCommandBuffer) = proxy.recordReadback(cmd)
        fun markSubmitted(token: CompletionToken) {
            tlas.markSubmitted(token); proxy.markSubmitted(token)
        }
    }

    val sections = TerrainSections(lightSink)
    private val blasManager = StaticBlasManager(context)
    private val tlas = TlasRing(context)
    private val proxy = ProxyAabbBlas(context)
    private val features = FeatureScene(context, lightSink, blasManager, textures)
    private val mesher = RequestedSectionMesher()
    private val arenas = UploadArenas(context.vkDevice, context.sharedComputeQueueFamilies)
    private val ommMaxLevel = maxOpacityMicromapLevel(context.vkDevice)

    var anchorX = 0; private set
    var anchorY = 0; private set
    var anchorZ = 0; private set
    var anchorVersion = 0L; private set
    private var lastHasProxies = false
    private var meshSettings: MeshSettings? = null

    /** Settings whose effect is stored in the meshes. */
    private data class MeshSettings(val relief: ReliefMode, val emitterAreaScaling: Double)

    private class TerrainRows(val revision: Long, val count: Int, val geometries: Int, val bytes: ByteBuffer)
    private var terrainRows = TerrainRows(-1L, 0, 0, ByteBuffer.allocate(0))

    fun onChunkLoaded(level: ClientLevel, chunk: ChunkPos) {
        for (sy in level.minSectionY..level.maxSectionY) sections.remesh(SectionPos.asLong(chunk.x(), sy, chunk.z()))
        for (dz in -1..1) for (dx in -1..1) loadColumn(level, chunk.x() + dx, chunk.z() + dz)
    }

    private fun loadColumn(level: ClientLevel, cx: Int, cz: Int) {
        if (!neighbourhoodLoaded(level, cx, cz)) return
        val chunk = level.chunkSource.getChunkNow(cx, cz) ?: return
        chunk.sections.forEachIndexed { i, section ->
            sections.load(SectionPos.asLong(cx, chunk.getSectionYFromSectionIndex(i), cz), section.hasOnlyAir())
        }
    }

    fun onChunkUnload(chunk: LevelChunk) = unloadColumn(chunk.pos, chunk.minSectionY..chunk.maxSectionY)

    private fun unloadColumn(chunk: ChunkPos, sectionYs: IntRange) {
        val tok = context.lastSubmittedToken()
        sections.unloadColumn(chunk, sectionYs).forEach { blasManager.retire(tok, it) }
        features.unloadColumn(chunk, sectionYs, tok)
    }

    fun dropUnloadedColumns(level: ClientLevel) {
        sections.sections.keys.mapTo(HashSet()) { ChunkPos(SectionPos.x(it), SectionPos.z(it)) }
            .filter { level.chunkSource.getChunkNow(it.x(), it.z()) == null }
            .forEach { unloadColumn(it, level.minSectionY..level.maxSectionY) }
    }

    fun markDirty(pos: BlockPos) = sections.markDirty(pos)
    fun blockEntityUpdated(pos: BlockPos) = features.refresh(SectionPos.asLong(pos))

    fun update(
        cmd: VkCommandBuffer,
        level: ClientLevel,
        cameraPos: Vec3,
        compiler: SectionCompiler,
        renderDistanceChunks: Int,
        reliefMode: ReliefMode,
        particles: QuadParticleRenderState?,
        changedTextures: IntArray,
    ): Bindings? {
        val completed = context.completedToken()
        arenas.reclaim(completed)
        blasManager.reclaim(completed)

        val settings = MeshSettings(reliefMode, Emission.emitterAreaScaling)
        if (settings != meshSettings) {
            meshSettings = settings; sections.remeshAll()
        }

        val newAnchorX = SectionPos.blockToSectionCoord(cameraPos.x) * 16
        val newAnchorY = SectionPos.blockToSectionCoord(cameraPos.y) * 16
        val newAnchorZ = SectionPos.blockToSectionCoord(cameraPos.z) * 16
        if (newAnchorX != anchorX || newAnchorY != anchorY || newAnchorZ != anchorZ) {
            anchorX = newAnchorX; anchorY = newAnchorY; anchorZ = newAnchorZ; anchorVersion++
        }
        if (sections.sections.isEmpty()) {
            val ccx = SectionPos.blockToSectionCoord(cameraPos.x)
            val ccz = SectionPos.blockToSectionCoord(cameraPos.z)
            for (dz in -renderDistanceChunks..renderDistanceChunks) for (dx in -renderDistanceChunks..renderDistanceChunks) {
                val chunk = level.chunkSource.getChunkNow(ccx + dx, ccz + dz) ?: continue
                onChunkLoaded(level, chunk.pos)
            }
        }

        proxy.drainRequestedKeys(sections::rayHit)
        val builtBatch = ArrayList<Pair<MeshBucket, Int>>()
        val builtKeys = LongArrayList()
        val replaced = context.lastSubmittedToken()
        FrameInstrumentation.begin("mesh-install")
        for (res in mesher.drain()) {
            if (!sections.isCurrent(res)) continue
            features.install(res.key, res.blockEntities)
            val pkt = res.packet
            if (pkt == null) {
                sections.install(res.key, null, 0)?.let { blasManager.retire(replaced, it) }
                lightSink.removeTerrainSection(res.key)
            } else {
                val lightBase = lightSink.putTerrainSection(res.key, pkt.emitters)
                builtBatch += pkt.mesh to lightBase
                builtKeys.add(res.key)
            }
        }
        FrameInstrumentation.end()
        if (builtBatch.isNotEmpty()) {
            val blases = FrameInstrumentation.cpu("terrain-blas").use {
                FrameInstrumentation.gpu(cmd, "terrain-blas").use { blasManager.buildBatchStatic(cmd, arenas, builtBatch) }
            }
            for (i in blases.indices) {
                sections.install(builtKeys.getLong(i), blases[i], builtBatch[i].second)?.let { blasManager.retire(replaced, it) }
            }
        }

        val budget = maxOf(0, MAX_INFLIGHT_MESH - mesher.meshingCount - mesher.readyCount)
        if (budget > 0) {
            val cx = SectionPos.blockToSectionCoord(cameraPos.x)
            val cy = SectionPos.blockToSectionCoord(cameraPos.y)
            val cz = SectionPos.blockToSectionCoord(cameraPos.z)
            val nearest = FrameInstrumentation.cpu("mesh-select").use {
                sections.nextToMesh(cx, cy, cz, budget) { neighbourhoodLoaded(level, SectionPos.x(it), SectionPos.z(it)) }
            }
            if (nearest.isNotEmpty()) FrameInstrumentation.cpu("mesh-submit").use {
                val cache = RenderRegionCache()
                for (key in nearest) {
                    val region = cache.createRegion(level, key)
                    val req = sections.takeRequestToken(key)
                    mesher.submit(key, req, level, region, compiler, reliefMode, ommMaxLevel)
                }
            }
        }

        val dynamic = FrameInstrumentation.cpu("features").use {
            features.recordFrame(
                cmd, arenas, level, cameraPos, BlockPos(anchorX, anchorY, anchorZ), particles, changedTextures,
            )
        }

        if (blasManager.compact(cmd, completed)) sections.relocated()
        val built = FrameInstrumentation.cpu("tlas").use { buildTlas(cmd, dynamic) }
        return if (built) bindingsFor(context) else null
    }

    private fun neighbourhoodLoaded(level: ClientLevel, cx: Int, cz: Int): Boolean {
        for (dz in -1..1) for (dx in -1..1) level.chunkSource.getChunkNow(cx + dx, cz + dz) ?: return false
        return true
    }

    private fun buildTlas(cmd: VkCommandBuffer, dynamic: List<DynamicBlasHandle>): Boolean {
        if (terrainRows.revision != sections.revision) terrainRows = writeTerrainRows()
        val terrainCount = terrainRows.count
        val featureCount = features.stillCount + dynamic.size
        if (terrainCount + featureCount == 0) return false

        val terrainRowsStage = arenas.staging.allocate(maxOf(1L, terrainCount.toLong()) * TerrainLayout.SLOT_ROW_BYTES, 16L)
        val terrainRowsDst = arenas.scratch.allocate(maxOf(1L, terrainCount.toLong()) * TerrainLayout.SLOT_ROW_BYTES, 16L)
        terrainRowsStage.mapped().put(terrainRows.bytes.duplicate())
        if (terrainCount > 0) cmd.copyBuffer(
            terrainRowsStage.buffer.handle(),
            terrainRowsDst.buffer.handle(),
            terrainCount.toLong() * TerrainLayout.SLOT_ROW_BYTES,
            terrainRowsStage.offset,
            terrainRowsDst.offset,
        )

        val featureRowsStage = arenas.staging.allocate(maxOf(1L, featureCount.toLong()) * TerrainLayout.SLOT_ROW_BYTES, 16L)
        val featureRowsDst = arenas.scratch.allocate(maxOf(1L, featureCount.toLong()) * TerrainLayout.SLOT_ROW_BYTES, 16L)
        val fBuf = featureRowsStage.mapped().order(ByteOrder.LITTLE_ENDIAN)
        var fGeom = 0
        features.forEachStill { key, blas ->
            val p = SectionPos.of(key).origin()
            SlotRowWriter.writeStaticBlas(fBuf, p.x, p.y, p.z, TerrainLayout.INSTANCE_MASK_OPAQUE, fGeom, blas)
            fGeom += blas.geomCount
        }
        for (h in dynamic) {
            SlotRowWriter.writeDynamicBlas(fBuf, fGeom, h)
            fGeom += h.item.geometries.size
        }
        if (featureCount > 0) {
            cmd.copyBuffer(
                featureRowsStage.buffer.handle(),
                featureRowsDst.buffer.handle(),
                featureCount.toLong() * TerrainLayout.SLOT_ROW_BYTES,
                featureRowsStage.offset,
                featureRowsDst.offset,
            )
        }
        cmd.barrierAfterTransfer()
        return FrameInstrumentation.gpu(cmd, "tlas").use {
            tlas.build(
                cmd,
                arenas,
                TlasLayout(terrainRows.revision, anchorVersion, features.stillCount, dynamic.size),
                terrainRowsDst.address,
                terrainCount,
                terrainRows.geometries,
                featureRowsDst.address,
                featureCount,
                fGeom,
                anchorX,
                anchorY,
                anchorZ,
            )
        }
    }

    private fun writeTerrainRows(): TerrainRows {
        val proxyKeys = sections.proxyKeys()
        proxy.instanceKeys = proxyKeys
        lastHasProxies = proxyKeys.isNotEmpty()
        val count = proxyKeys.size + sections.builtKeys.size
        val bytes = ByteBuffer.allocate(count * TerrainLayout.SLOT_ROW_BYTES.toInt()).order(ByteOrder.LITTLE_ENDIAN)
        fun blockX(key: Long) = SectionPos.sectionToBlockCoord(SectionPos.x(key))
        fun blockY(key: Long) = SectionPos.sectionToBlockCoord(SectionPos.y(key))
        fun blockZ(key: Long) = SectionPos.sectionToBlockCoord(SectionPos.z(key))
        for (key in proxyKeys) SlotRowWriter.write(
            bytes, blockX(key), blockY(key), blockZ(key), TerrainLayout.INSTANCE_MASK_PROXY shl 24, proxy.deviceAddress, 0L, 0, 0, geomCount = 0,
        )
        var geometries = 0
        val built = sections.builtKeys.iterator()
        while (built.hasNext()) {
            val key = built.nextLong()
            val blas = checkNotNull(sections.sections.get(key).blas)
            SlotRowWriter.writeStaticBlas(bytes, blockX(key), blockY(key), blockZ(key), TerrainLayout.INSTANCE_MASK_OPAQUE, geometries, blas)
            geometries += blas.geomCount
        }
        return TerrainRows(sections.revision, count, geometries, bytes.flip())
    }

    fun bindingsFor(context: VulkanContext): Bindings? {
        val handle = tlas.tlasHandle
        val geom = tlas.geometryTableHandle
        if (handle == VK10.VK_NULL_HANDLE || geom == VK10.VK_NULL_HANDLE) return null
        return Bindings(
            handle,
            geom,
            proxy.requestBuffer.handle(),
            ProxyAabbBlas.REQUEST_BYTES,
            anchorVersion,
            lastHasProxies,
            proxy,
            tlas,
        )
    }

    fun sealFrame(token: CompletionToken) {
        arenas.seal(token); blasManager.seal(token); features.seal(token)
    }

    fun reset() {
        val tok = context.lastSubmittedToken()
        sections.clear().forEach { blasManager.retire(tok, it) }
        features.clear(tok)
        anchorVersion++
    }

    override fun close() {
        mesher.close()
        features.close()
        sections.clear().forEach(StaticBlas::close)
        proxy.close()
        tlas.close()
        blasManager.reclaim(context.completedToken())
        arenas.reclaim(context.completedToken())
        blasManager.close()
        arenas.close()
    }

    private companion object {
        const val MAX_INFLIGHT_MESH = 16
    }
}
