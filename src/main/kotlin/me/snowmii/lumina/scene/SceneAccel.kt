package me.snowmii.lumina.scene

import it.unimi.dsi.fastutil.longs.LongArrayList
import me.snowmii.lumina.scene.features.FeatureScene
import me.snowmii.lumina.scene.terrain.RequestedSectionMesher
import me.snowmii.lumina.scene.terrain.TerrainSections
import me.snowmii.lumina.scene.terrain.selectNearestRequests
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
    private val arenas = UploadArenas(context.vkDevice, VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
    private val ommMaxLevel = maxOpacityMicromapLevel(context.vkDevice)

    var anchorX = 0; private set
    var anchorY = 0; private set
    var anchorZ = 0; private set
    var anchorVersion = 0L; private set
    private var lastHasProxies = false
    private val dynamicHandles = ArrayList<DynamicBlasHandle>()

    fun onChunkLoaded(level: ClientLevel, chunk: ChunkPos) {
        val cx = chunk.x()
        val cz = chunk.z()
        for (sy in level.minSectionY..level.maxSectionY) sections.request(SectionPos.asLong(cx, sy, cz))
    }

    fun onChunkUnload(chunk: LevelChunk) {
        val tok = context.lastSubmittedToken()
        val sectionYs = chunk.minSectionY..chunk.maxSectionY
        sections.unloadColumn(chunk.pos, sectionYs).forEach { blasManager.retire(tok, it) }
        for (pos in chunk.blockEntities.keys) features.invalidateBlock(pos, tok)
    }

    fun markDirty(pos: BlockPos) {
        sections.markDirty(pos)
        features.invalidateBlock(pos, context.lastSubmittedToken())
    }

    fun update(
        cmd: VkCommandBuffer,
        level: ClientLevel,
        cameraPos: Vec3,
        partialTick: Float,
        compiler: SectionCompiler,
        renderDistanceChunks: Int,
        reliefMode: ReliefMode,
        particles: QuadParticleRenderState?,
        includeViewer: Boolean,
    ): Bindings? {
        val completed = context.completedToken()
        arenas.reclaim(completed)
        blasManager.reclaim(completed)

        val newAnchorX = SectionPos.blockToSectionCoord(cameraPos.x) * 16
        val newAnchorY = SectionPos.blockToSectionCoord(cameraPos.y) * 16
        val newAnchorZ = SectionPos.blockToSectionCoord(cameraPos.z) * 16
        if (newAnchorX != anchorX || newAnchorY != anchorY || newAnchorZ != anchorZ) {
            anchorX = newAnchorX; anchorY = newAnchorY; anchorZ = newAnchorZ; anchorVersion++
        }
        if (sections.sections.isEmpty() && sections.pendingRequests.isEmpty()) {
            val ccx = SectionPos.blockToSectionCoord(cameraPos.x)
            val ccz = SectionPos.blockToSectionCoord(cameraPos.z)
            for (dz in -renderDistanceChunks..renderDistanceChunks) for (dx in -renderDistanceChunks..renderDistanceChunks) {
                val chunk = level.chunkSource.getChunkNow(ccx + dx, ccz + dz) ?: continue
                onChunkLoaded(level, chunk.pos)
            }
        }

        for (key in proxy.drainRequestedKeys()) sections.request(key)
        val builtBatch = ArrayList<Pair<MeshBucket, Int>>()
        val builtKeys = LongArrayList()
        val replaced = context.lastSubmittedToken()
        FrameInstrumentation.begin("mesh-install")
        for (res in mesher.drain()) {
            if (!sections.isCurrent(res)) continue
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
        if (budget > 0 && !sections.pendingRequests.isEmpty()) {
            val cx = SectionPos.blockToSectionCoord(cameraPos.x)
            val cy = SectionPos.blockToSectionCoord(cameraPos.y)
            val cz = SectionPos.blockToSectionCoord(cameraPos.z)
            val nearest = FrameInstrumentation.cpu("mesh-select").use {
                selectNearestRequests(sections.pendingRequests.iterator(), cx, cy, cz, budget) { key -> neighbourhoodLoaded(level, key) }
            }
            FrameInstrumentation.cpu("mesh-submit").use {
                val cache = RenderRegionCache()
                for (key in nearest) {
                    val region = cache.createRegion(level, key)
                    val req = sections.takeRequestToken(key)
                    mesher.submit(key, req, level, region, compiler, reliefMode, ommMaxLevel)
                }
            }
        }

        dynamicHandles.clear()
        FrameInstrumentation.cpu("features").use {
            features.recordFrame(
                cmd,
                arenas,
                level,
                cameraPos,
                partialTick,
                anchorX,
                anchorY,
                anchorZ,
                particles,
                includeViewer,
                dynamicHandles,
            )
        }

        val built = FrameInstrumentation.cpu("tlas").use { buildTlas(cmd, cameraPos, renderDistanceChunks) }
        return if (built) bindingsFor(context) else null
    }

    private fun neighbourhoodLoaded(level: ClientLevel, key: Long): Boolean {
        for (dz in -1..1) for (dx in -1..1) {
            level.chunkSource.getChunkNow(SectionPos.x(key) + dx, SectionPos.z(key) + dz) ?: return false
        }
        return true
    }

    private fun buildTlas(cmd: VkCommandBuffer, cameraPos: Vec3, renderDistanceChunks: Int): Boolean {
        val camSec = SectionPos.asLong(
            SectionPos.blockToSectionCoord(cameraPos.x),
            SectionPos.blockToSectionCoord(cameraPos.y),
            SectionPos.blockToSectionCoord(cameraPos.z),
        )
        val proxyKeys = sections.proxyKeys(camSec, renderDistanceChunks)
        val terrainCount = sections.builtKeys.size + proxyKeys.size
        val featureCount = features.stillCount() + dynamicHandles.size
        if (terrainCount + featureCount == 0) return false

        val terrainRowsStage = arenas.staging.allocate(maxOf(1L, terrainCount.toLong()) * TerrainLayout.SLOT_ROW_BYTES, 16L)
        val terrainRowsDst = arenas.scratch.allocate(maxOf(1L, terrainCount.toLong()) * TerrainLayout.SLOT_ROW_BYTES, 16L)
        val tBuf = terrainRowsStage.mapped().order(ByteOrder.LITTLE_ENDIAN)
        var tGeom = 0
        val bit = sections.builtKeys.iterator()
        while (bit.hasNext()) {
            val key = bit.nextLong()
            val sec = sections.sections.get(key) ?: continue
            val blas = sec.blas ?: continue
            val o = SectionPos.of(key).origin()
            SlotRowWriter.writeStaticBlas(tBuf, o.x, o.y, o.z, TerrainLayout.INSTANCE_MASK_OPAQUE, tGeom, blas)
            tGeom += blas.geomCount
        }
        for (key in proxyKeys) {
            val o = SectionPos.of(key).origin()
            SlotRowWriter.write(
                tBuf,
                o.x,
                o.y,
                o.z,
                (tGeom and TerrainLayout.CUSTOM_INDEX_GEOM_MASK) or (TerrainLayout.INSTANCE_MASK_PROXY shl 24),
                proxy.deviceAddress,
                0L,
                0,
                0,
                geomCount = 0,
            )
        }
        lastHasProxies = proxyKeys.isNotEmpty()
        cmd.copyBuffer(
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
            val p = BlockPos.of(key)
            SlotRowWriter.writeStaticBlas(fBuf, p.x, p.y, p.z, TerrainLayout.INSTANCE_MASK_OPAQUE, fGeom, blas)
            fGeom += blas.geomCount
        }
        for (h in dynamicHandles) {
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
                terrainRowsDst.address,
                terrainCount,
                tGeom,
                featureRowsDst.address,
                featureCount,
                fGeom,
                anchorX,
                anchorY,
                anchorZ,
            )
        }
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
        arenas.seal(token); blasManager.seal(token)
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
        blasManager.close()
        arenas.close()
    }

    private companion object {
        const val MAX_INFLIGHT_MESH = 16
    }
}
