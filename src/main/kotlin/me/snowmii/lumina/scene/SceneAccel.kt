package me.snowmii.lumina.scene

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap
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
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.debug.FrameInstrumentation
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.UploadArenas
import me.snowmii.lumina.vk.memory.VulkanMemory
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.renderer.chunk.RenderRegionCache
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.client.renderer.state.level.QuadParticleRenderState
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.phys.Vec3
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferCopy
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
    private var meshSettings: MeshSettings? = null
    private var columnTopologyRevision = 0L
    private var exhaustedPendingRev = -1L
    private var exhaustedTopologyRev = -1L
    private val columnReady = Long2ByteOpenHashMap()

    private data class MeshSettings(val relief: ReliefMode, val emitterAreaScaling: Double)

    private var terrainRowsBuffer: DeviceBuffer? = null
    private var terrainRowsCapacity = 0
    private var terrainRowsUploadedCount = 0
    private val retiredTerrainBuffers = ArrayList<DeviceBuffer>()

    private var stillRowsBytes = ByteBuffer.allocate(0).order(ByteOrder.LITTLE_ENDIAN)
    private var stillRowsRevision = -1L
    private var stillRowsGeoms = 0
    private var stillCompacted = false

    fun onChunkLoaded(level: ClientLevel, chunk: ChunkPos) {
        columnTopologyRevision++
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
        columnTopologyRevision++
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
            meshSettings = settings; sections.remeshAll(); features.refreshAllStill()
        }

        anchorX = SectionPos.blockToSectionCoord(cameraPos.x) * 16
        anchorY = SectionPos.blockToSectionCoord(cameraPos.y) * 16
        anchorZ = SectionPos.blockToSectionCoord(cameraPos.z) * 16
        if (sections.sections.isEmpty()) {
            val ccx = SectionPos.blockToSectionCoord(cameraPos.x)
            val ccz = SectionPos.blockToSectionCoord(cameraPos.z)
            for (dz in -renderDistanceChunks..renderDistanceChunks) for (dx in -renderDistanceChunks..renderDistanceChunks) {
                val chunk = level.chunkSource.getChunkNow(ccx + dx, ccz + dz) ?: continue
                onChunkLoaded(level, chunk.pos)
            }
        }

        proxy.drainRequestedSlots(sections::rayHitSlot)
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
        if (budget > 0 && sections.hasPending &&
            (sections.pendingRevision != exhaustedPendingRev || columnTopologyRevision != exhaustedTopologyRev)
        ) {
            val cx = SectionPos.blockToSectionCoord(cameraPos.x)
            val cy = SectionPos.blockToSectionCoord(cameraPos.y)
            val cz = SectionPos.blockToSectionCoord(cameraPos.z)
            val nearest = FrameInstrumentation.cpu("mesh-select").use {
                columnReady.clear()
                sections.nextToMesh(cx, cy, cz, budget) { key ->
                    val sx = SectionPos.x(key)
                    val sz = SectionPos.z(key)
                    val col = ChunkPos.pack(sx, sz)
                    var ready = columnReady.get(col)
                    if (ready == 0.toByte()) {
                        ready = if (neighbourhoodLoaded(level, sx, sz)) 1.toByte() else (-1).toByte()
                        columnReady.put(col, ready)
                    }
                    ready > 0
                }
            }
            if (nearest.isEmpty()) {
                exhaustedPendingRev = sections.pendingRevision
                exhaustedTopologyRev = columnTopologyRevision
            } else FrameInstrumentation.cpu("mesh-submit").use {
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

        FrameInstrumentation.gpu(cmd, "compact").use {
            blasManager.compact(cmd, completed) { blas ->
                if (blas.feature) stillCompacted = true else sections.onBlasCompacted(blas.ownerKey, blas)
            }
        }
        val built = FrameInstrumentation.cpu("tlas").use { buildTlas(cmd, dynamic) }
        return if (built) bindings() else null
    }

    private fun neighbourhoodLoaded(level: ClientLevel, cx: Int, cz: Int): Boolean {
        for (dz in -1..1) for (dx in -1..1) level.chunkSource.getChunkNow(cx + dx, cz + dz) ?: return false
        return true
    }

    private fun buildTlas(cmd: VkCommandBuffer, dynamic: List<DynamicBlasHandle>): Boolean {
        val terrainCount = sections.slotCount
        val stillCount = features.stillCount
        val featureCount = stillCount + dynamic.size
        if (terrainCount + featureCount == 0) {
            sections.clearDirtySlots()
            stillCompacted = false
            tlas.clearActive()
            return false
        }

        val layout = TlasLayout(
            sections.topologyRevision, terrainCount, anchorX, anchorY, anchorZ, features.stillRevision, stillCount, dynamic.size,
        )
        val stillDirty = stillCompacted || stillRowsRevision != features.stillRevision
        if (!sections.hasDirtySlots && !stillDirty && dynamic.isEmpty() && tlas.holds(layout)) return true

        val terrainRowsAddr = if (terrainCount > 0) syncTerrainRows(cmd, terrainCount) else 0L
        val terrainGeoms = terrainCount * TerrainSections.GEOMETRIES_PER_TERRAIN_SLOT

        if (stillDirty) rebuildStillRows(stillCount)
        val featureGeoms = stillRowsGeoms + dynamic.sumOf { it.item.geometries.size }
        val featureRowsDst = if (featureCount > 0) {
            val totalFeatureBytes = featureCount.toLong() * TerrainLayout.SLOT_ROW_BYTES
            val stage = arenas.staging.allocate(totalFeatureBytes, 16L)
            val dst = arenas.scratch.allocate(totalFeatureBytes, 16L)
            val fBuf = stage.mapped().order(ByteOrder.LITTLE_ENDIAN)
            if (stillCount > 0) {
                val stillView = stillRowsBytes.duplicate().order(ByteOrder.LITTLE_ENDIAN)
                stillView.position(0).limit(stillCount * TerrainLayout.SLOT_ROW_BYTES)
                fBuf.put(stillView)
            }
            var fGeom = stillRowsGeoms
            for (h in dynamic) {
                SlotRowWriter.writeDynamicBlas(fBuf, fGeom, h)
                fGeom += h.item.geometries.size
            }
            cmd.copyBuffer(stage.buffer.handle(), dst.buffer.handle(), totalFeatureBytes, stage.offset, dst.offset)
            dst
        } else null

        cmd.barrierAfterTransfer()
        return FrameInstrumentation.gpu(cmd, "tlas").use {
            tlas.build(
                cmd,
                arenas,
                layout,
                terrainRowsAddr,
                terrainCount,
                terrainGeoms,
                featureRowsDst?.address ?: 0L,
                featureCount,
                featureGeoms,
            )
        }
    }

    private fun syncTerrainRows(cmd: VkCommandBuffer, terrainCount: Int): Long {
        var dst = terrainRowsBuffer
        val neededCap = VulkanMemory.nextPowerOfTwo(maxOf(terrainCount, MIN_TERRAIN_SLOTS).toLong()).toInt()
        var barrierIssued = false
        if (dst == null || terrainRowsCapacity < neededCap) {
            val next = DeviceBuffer.createDeviceLocal(
                context.vkDevice,
                neededCap.toLong() * TerrainLayout.SLOT_ROW_BYTES,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT or VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
                deviceAddress = true,
                sharedQueueFamilies = context.sharedComputeQueueFamilies,
            )
            if (dst != null && terrainRowsUploadedCount > 0) {
                cmd.memoryBarrier(
                    VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    0,
                    VK10.VK_ACCESS_TRANSFER_READ_BIT or VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                )
                barrierIssued = true
                cmd.copyBuffer(dst.handle(), next.handle(), terrainRowsUploadedCount.toLong() * TerrainLayout.SLOT_ROW_BYTES)
                cmd.memoryBarrier(
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                )
            }
            dst?.let(retiredTerrainBuffers::add)
            terrainRowsBuffer = next
            terrainRowsCapacity = neededCap
            dst = next
        }

        val dirtyCount = sections.dirtySlotCount()
        if (dirtyCount > 0) {
            if (!barrierIssued) {
                cmd.memoryBarrier(
                    VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    0,
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT,
                )
            }
            val stage = arenas.staging.allocate(dirtyCount.toLong() * TerrainLayout.SLOT_ROW_BYTES, 16L)
            val out = stage.mapped().order(ByteOrder.LITTLE_ENDIAN)
            val proxyAddr = proxy.deviceAddress
            MemoryStack.stackPush().use { stack ->
                val regions = VkBufferCopy.calloc(COPY_REGION_BATCH, stack)
                var regionIdx = 0
                var stagedRows = 0L
                fun flush() {
                    if (regionIdx == 0) return
                    regions.limit(regionIdx)
                    VK10.vkCmdCopyBuffer(cmd, stage.buffer.handle(), dst.handle(), regions)
                    regions.limit(COPY_REGION_BATCH)
                    regionIdx = 0
                }
                sections.forEachDirtyRun { firstSlot, count ->
                    for (s in firstSlot..<(firstSlot + count)) sections.writeSlotRow(s, proxyAddr, out)
                    if (regionIdx == COPY_REGION_BATCH) flush()
                    val bytes = count.toLong() * TerrainLayout.SLOT_ROW_BYTES
                    regions[regionIdx++]
                        .srcOffset(stage.offset + stagedRows * TerrainLayout.SLOT_ROW_BYTES)
                        .dstOffset(firstSlot.toLong() * TerrainLayout.SLOT_ROW_BYTES)
                        .size(bytes)
                    stagedRows += count
                }
                flush()
            }
        }
        sections.clearDirtySlots()
        terrainRowsUploadedCount = maxOf(terrainRowsUploadedCount, terrainCount)
        return dst.deviceAddress(context.vkDevice)
    }

    private fun rebuildStillRows(stillCount: Int) {
        val neededBytes = stillCount * TerrainLayout.SLOT_ROW_BYTES
        if (stillRowsBytes.capacity() < neededBytes) {
            val cap = VulkanMemory.nextPowerOfTwo(maxOf(neededBytes, 64 * TerrainLayout.SLOT_ROW_BYTES).toLong()).toInt()
            stillRowsBytes = ByteBuffer.allocate(cap).order(ByteOrder.LITTLE_ENDIAN)
        }
        stillRowsBytes.clear()
        var geom = 0
        features.forEachStill { key, blas ->
            SlotRowWriter.writeStaticBlas(
                stillRowsBytes,
                SectionPos.sectionToBlockCoord(SectionPos.x(key)),
                SectionPos.sectionToBlockCoord(SectionPos.y(key)),
                SectionPos.sectionToBlockCoord(SectionPos.z(key)),
                TerrainLayout.INSTANCE_MASK_OPAQUE,
                geom,
                blas,
            )
            geom += blas.geomCount
        }
        stillRowsGeoms = geom
        stillRowsRevision = features.stillRevision
        stillCompacted = false
    }

    fun bindings(): Bindings? {
        val handle = tlas.tlasHandle
        val geom = tlas.geometryTableHandle
        if (handle == VK10.VK_NULL_HANDLE || geom == VK10.VK_NULL_HANDLE) return null
        return Bindings(
            handle,
            geom,
            proxy.requestBuffer.handle(),
            ProxyAabbBlas.REQUEST_BYTES,
            sections.hasProxies,
            proxy,
            tlas,
        )
    }

    fun sealFrame(token: CompletionToken) {
        arenas.seal(token); blasManager.seal(token); features.seal(token)
        if (retiredTerrainBuffers.isNotEmpty()) {
            retiredTerrainBuffers.forEach { buf -> context.retire(token, buf::close) }
            retiredTerrainBuffers.clear()
        }
    }

    fun reset() {
        val tok = context.lastSubmittedToken()
        sections.clear().forEach { blasManager.retire(tok, it) }
        features.clear(tok)
        terrainRowsUploadedCount = 0
        stillRowsRevision = -1L; stillRowsGeoms = 0; stillCompacted = false
        tlas.clearActive()
        columnTopologyRevision++; exhaustedPendingRev = -1L; exhaustedTopologyRev = -1L
    }

    override fun close() {
        mesher.close()
        features.close()
        sections.clear().forEach(StaticBlas::close)
        retiredTerrainBuffers.forEach(DeviceBuffer::close); retiredTerrainBuffers.clear()
        terrainRowsBuffer?.close(); terrainRowsBuffer = null
        proxy.close()
        tlas.close()
        blasManager.reclaim(context.completedToken())
        arenas.reclaim(context.completedToken())
        blasManager.close()
        arenas.close()
    }

    private companion object {
        const val MAX_INFLIGHT_MESH = 16
        const val MIN_TERRAIN_SLOTS = 256
        const val COPY_REGION_BATCH = 256
    }
}
