package me.snowmii.lumina.scene.features

import it.unimi.dsi.fastutil.ints.IntOpenHashSet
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
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.setting.SelfMode
import me.snowmii.lumina.textures.BindlessTextureRegistry
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.barrierAfterTransfer
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.debug.FrameInstrumentation
import me.snowmii.lumina.vk.memory.UploadArenas
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.player.LocalPlayer
import net.minecraft.client.renderer.state.level.QuadParticleRenderState
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.phys.Vec3
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteOrder

/** Everything that is not terrain: still block entities merged per section, and one fresh batch of what moves. */
internal class FeatureScene(
    private val context: VulkanContext,
    private val lightSink: LightSink,
    private val blasManager: StaticBlasManager,
    private val textures: BindlessTextureRegistry,
) : AutoCloseable {
    private class Section(val animated: List<BlockEntity>, val textures: IntOpenHashSet, val awaited: List<Any>) {
        var still: StaticBlas? = null
    }

    private val shapes = FeatureShapes()
    private val capture = FeatureCapture(textures, shapes)
    private val poser = FeaturePoser(context)
    private val dynamicStream = FeatureStream(posesOnGpu = true)
    private val viewerStream = FeatureStream(posesOnGpu = true)
    private val stillStream = FeatureStream(posesOnGpu = false)
    private val owners = Long2ObjectOpenHashMap<List<BlockEntity>>()
    private val sections = Long2ObjectOpenHashMap<Section>()
    private val stale = LongOpenHashSet()
    var stillCount = 0; private set

    /** Draws the block entities a terrain mesh was built with until the next mesh, even once the game has retired them. */
    fun install(section: Long, blockEntities: List<BlockEntity>) {
        if (blockEntities.isEmpty()) owners.remove(section) else owners.put(section, blockEntities)
        refresh(section)
    }

    /** Captures a section's block entities again after the server changed one of them. */
    fun refresh(section: Long) {
        stale.add(section)
    }

    fun unloadColumn(chunk: ChunkPos, sectionYs: IntRange, token: CompletionToken) {
        for (y in sectionYs) {
            val key = SectionPos.asLong(chunk.x(), y, chunk.z())
            stale.remove(key); owners.remove(key)
            drop(key, token)
        }
    }

    private fun drop(key: Long, token: CompletionToken) {
        sections.remove(key)?.still?.let {
            blasManager.retire(token, it); lightSink.removeFeatureSection(key); stillCount--
        }
    }

    fun recordFrame(
        cmd: VkCommandBuffer, arenas: UploadArenas, level: ClientLevel, cameraPos: Vec3, anchor: BlockPos,
        particles: QuadParticleRenderState?, changedTextures: IntArray,
    ): List<DynamicBlasHandle> {
        capture.beginFrame()
        val retired = textures.retireUnusedComposites { index -> sections.values.any { index in it.textures } }
        refreshTextures(changedTextures + retired)
        FrameInstrumentation.cpu("still-features").use { rebuildStale(cmd, arenas, level) }

        dynamicStream.clear(); viewerStream.clear()
        FrameInstrumentation.cpu("entities").use { captureEntities(level, cameraPos, anchor) }
        FrameInstrumentation.cpu("block-entities").use { captureAnimated(level, cameraPos, anchor) }
        if (particles != null) FrameInstrumentation.cpu("particles").use {
            capture.particles(particles, anchor.x, anchor.y, anchor.z, dynamicStream)
        }
        return upload(cmd, arenas, anchor)
    }

    private fun refreshTextures(changed: IntArray) {
        if (changed.isNotEmpty()) capture.forgetMaterials()
        for (e in sections.long2ObjectEntrySet()) {
            val section = e.value
            if (changed.any { it in section.textures } || section.awaited.any(textures::isCompositeReady)) stale.add(e.longKey)
        }
    }

    private fun rebuildStale(cmd: VkCommandBuffer, arenas: UploadArenas, level: ClientLevel) {
        if (stale.isEmpty()) return
        val token = context.lastSubmittedToken()
        val built = ArrayList<Pair<MeshBucket, Int>>()
        val builtSections = ArrayList<Section>()
        val keys = stale.toLongArray()
        stale.clear()
        for (key in keys) {
            drop(key, token)
            val (animated, still) = (owners.get(key) ?: continue).filter { capture.rendererOf(it) != null }.partition { isAnimated(level, it) }
            textures.takeCompositeMisses()
            val origin = SectionPos.of(key).origin()
            val mesh = captureStill(still, origin)
            val used = IntOpenHashSet()
            for (r in 0..<mesh.recordCount) used.add(TriangleRecord.featureTextureIndex(TriangleRecord.flags(mesh.records, r * TriangleRecord.INTS)))
            val section = Section(animated, used, textures.takeCompositeMisses())
            sections.put(key, section)
            if (mesh.triangleCount == 0) continue
            built += mesh to lightSink.putFeatureSection(key, SectionEmitters.collect(origin) { add(mesh, feature = true, stillStream.owners) })
            builtSections += section
        }
        blasManager.buildBatchStatic(cmd, arenas, built, feature = true).forEachIndexed { i, blas -> builtSections[i].still = blas }
        stillCount += built.size
    }

    /** Vanilla ticks it, it moves a block, or it looks different half a tick later. */
    private fun isAnimated(level: ClientLevel, be: BlockEntity): Boolean {
        if (be.blockState.getTicker(level, be.type) != null) return true
        val now = captureStill(listOf(be), be.blockPos, 0f)
        if (!stillStream.blocks.isEmpty) return true
        val later = captureStill(listOf(be), be.blockPos, 0.5f)
        return !now.vertices.contentEquals(later.vertices) || !now.records.contentEquals(later.records)
    }

    private fun captureStill(owners: List<BlockEntity>, origin: BlockPos, partialTick: Float = 0f): MeshBucket {
        stillStream.clear()
        for (be in owners) capture.blockEntity(be, origin.x, origin.y, origin.z, partialTick, stillStream)
        return stillStream.builder.build()
    }

    private fun captureEntities(level: ClientLevel, cameraPos: Vec3, anchor: BlockPos) {
        val mc = Minecraft.getInstance()
        val camera = mc.gameRenderer.mainCamera()
        val viewer = camera.entity().takeUnless { camera.isDetached }
        for (entity in level.entitiesForRendering()) {
            val isViewer = entity === viewer
            if (isViewer && LuminaConfig.selfMode == SelfMode.HIDDEN || entity is LocalPlayer && entity !== camera.entity()) continue
            if (!isViewer && !entity.shouldRender(cameraPos.x, cameraPos.y, cameraPos.z)) continue
            val partialTick = mc.deltaTracker.getGameTimeDeltaPartialTick(!level.tickRateManager().isEntityFrozen(entity))
            capture.entity(entity, anchor.x, anchor.y, anchor.z, partialTick, if (isViewer) viewerStream else dynamicStream, isViewer)
        }
    }

    private fun captureAnimated(level: ClientLevel, cameraPos: Vec3, anchor: BlockPos) {
        val partialTick = Minecraft.getInstance().deltaTracker.getGameTimeDeltaPartialTick(level.tickRateManager().runsNormally())
        for (section in sections.values) for (be in section.animated) {
            if (capture.rendererOf(be)?.shouldRender(be, cameraPos) == true) {
                capture.blockEntity(be, anchor.x, anchor.y, anchor.z, partialTick, dynamicStream)
            }
        }
    }

    private fun upload(cmd: VkCommandBuffer, arenas: UploadArenas, anchor: BlockPos): List<DynamicBlasHandle> {
        val items = FrameInstrumentation.cpu("feature-upload").use {
            val streams = listOf(
                dynamicStream to TerrainLayout.INSTANCE_MASK_OPAQUE,
                viewerStream to if (LuminaConfig.selfMode == SelfMode.FULL) TerrainLayout.INSTANCE_MASK_OPAQUE else TerrainLayout.INSTANCE_MASK_VIEWER,
            )
            val features = streams.map { (stream) -> stream.builder.build() }
            val blocks = streams.map { (stream) -> stream.blocks.build() }
            val lightBase = lightSink.putMoving(
                SectionEmitters.collect(anchor) {
                    streams.forEachIndexed { i, (stream) ->
                        add(features[i], feature = true, stream.owners); add(blocks[i], feature = false, stream.owners)
                    }
                },
            )
            streams.flatMapIndexed { i, (stream, mask) ->
                listOfNotNull(
                    uploadMesh(cmd, arenas, features[i], stream, lightBase, mask, anchor),
                    uploadMesh(cmd, arenas, blocks[i], null, lightBase, mask, anchor),
                )
            }
        }
        if (items.isEmpty()) return emptyList()
        cmd.barrierAfterTransfer()
        FrameInstrumentation.gpu(cmd, "feature-pose").use { poser.flush(cmd, arenas) }
        return FrameInstrumentation.gpu(cmd, "feature-blas").use { blasManager.buildDynamicBatch(cmd, arenas, items) }
    }

    /** Per geometry: captured quads, posed quads, particles, then loose triangles; the shared records need quads first. */
    private fun uploadMesh(
        cmd: VkCommandBuffer, arenas: UploadArenas, mesh: MeshBucket, posed: FeatureStream?, lightBase: Int, mask: Int, anchor: BlockPos,
    ): DynamicBlasItem? {
        val feature = posed != null
        val solidGpuQuads = posed?.opaque?.faces ?: 0
        val otherGpuQuads = posed?.let { it.nonOpaque.faces + it.particleCount } ?: 0
        val solid = BlasGeometry(mesh.opaqueTriCount + solidGpuQuads * 2, true, mesh.opaqueQuadCount + solidGpuQuads, feature)
        val other = BlasGeometry(mesh.nonOpaqueTriCount + otherGpuQuads * 2, false, mesh.nonOpaqueQuadCount + otherGpuQuads, feature)
        val triangles = solid.triangleCount + other.triangleCount
        if (triangles == 0) return null
        val positions = arenas.scratch.allocate(triangles * TerrainLayout.TRIANGLE_VERTEX_BYTES, 16L)
        val records = arenas.scratch.allocate((triangles - solid.quadCount - other.quadCount) * TriangleRecord.BYTES.toLong(), 32L)

        if (mesh.triangleCount > 0) {
            val positionStage = arenas.staging.allocate(mesh.triangleCount * TerrainLayout.TRIANGLE_VERTEX_BYTES, 16L)
            val recordStage = arenas.staging.allocate(mesh.recordCount * TriangleRecord.BYTES.toLong(), 32L)
            mesh.writePositions(positionStage.mapped().order(ByteOrder.LITTLE_ENDIAN))
            mesh.writeRecords(recordStage.mapped().order(ByteOrder.LITTLE_ENDIAN))
            fun copy(fromTriangle: Int, fromRecord: Int, toTriangle: Int, toRecord: Int, triangleCount: Int, recordCount: Int) {
                if (triangleCount == 0) return
                cmd.copyBuffer(
                    positionStage.buffer.handle(), positions.buffer.handle(), triangleCount * TerrainLayout.TRIANGLE_VERTEX_BYTES,
                    positionStage.offset + fromTriangle * TerrainLayout.TRIANGLE_VERTEX_BYTES,
                    positions.offset + toTriangle * TerrainLayout.TRIANGLE_VERTEX_BYTES,
                )
                cmd.copyBuffer(
                    recordStage.buffer.handle(), records.buffer.handle(), recordCount * TriangleRecord.BYTES.toLong(),
                    recordStage.offset + fromRecord * TriangleRecord.BYTES, records.offset + toRecord * TriangleRecord.BYTES,
                )
            }
            fun copyGeometry(fromTriangle: Int, toTriangle: Int, fromRecord: Int, toRecord: Int, quads: Int, all: Int, gpuQuads: Int) {
                copy(fromTriangle, fromRecord, toTriangle, toRecord, quads * 2, quads)
                val loose = all - quads * 2
                copy(fromTriangle + quads * 2, fromRecord + quads, toTriangle + (quads + gpuQuads) * 2, toRecord + quads + gpuQuads, loose, loose)
            }
            copyGeometry(0, 0, 0, 0, mesh.opaqueQuadCount, mesh.opaqueTriCount, solidGpuQuads)
            copyGeometry(
                mesh.opaqueTriCount, solid.triangleCount, mesh.opaqueTriCount - mesh.opaqueQuadCount, solid.triangleCount - solid.quadCount,
                mesh.nonOpaqueQuadCount, mesh.nonOpaqueTriCount, otherGpuQuads,
            )
        }
        if (posed != null) {
            fun positionAt(triangle: Int) = positions.address + triangle * TerrainLayout.TRIANGLE_VERTEX_BYTES
            fun recordAt(record: Int) = records.address + record * TriangleRecord.BYTES.toLong()
            poser.queue(cmd, arenas, posed.opaque, positionAt(mesh.opaqueQuadCount * 2), recordAt(mesh.opaqueQuadCount))
            val otherRecords = solid.triangleCount - solid.quadCount + mesh.nonOpaqueQuadCount
            val otherTriangles = solid.triangleCount + mesh.nonOpaqueQuadCount * 2
            poser.queue(cmd, arenas, posed.nonOpaque, positionAt(otherTriangles), recordAt(otherRecords))
            poser.queueParticles(
                cmd, arenas, posed, positionAt(otherTriangles + posed.nonOpaque.faces * 2), recordAt(otherRecords + posed.nonOpaque.faces),
            )
        }
        return DynamicBlasItem(
            listOf(solid, other).filter { it.triangleCount > 0 }, positions.address, records.address, lightBase, mask, anchor.x, anchor.y, anchor.z,
        )
    }

    fun forEachStill(action: (Long, StaticBlas) -> Unit) {
        for (e in sections.long2ObjectEntrySet()) e.value.still?.let { action(e.longKey, it) }
    }

    fun seal(token: CompletionToken) = poser.seal(token)

    fun clear(token: CompletionToken) {
        sections.values.forEach { section -> section.still?.let { blasManager.retire(token, it) } }
        sections.clear(); owners.clear(); stale.clear(); stillCount = 0
        capture.forgetMaterials(); shapes.clear(); poser.forgetShapes()
        lightSink.clearFeatures()
    }

    override fun close() {
        sections.values.forEach { it.still?.close() }
        sections.clear()
        poser.close()
    }
}
