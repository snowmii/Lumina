package me.snowmii.lumina.scene.features

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap
import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import it.unimi.dsi.fastutil.ints.IntOpenHashSet
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import me.snowmii.lumina.scene.BlasGeometry
import me.snowmii.lumina.scene.DynamicBlasHandle
import me.snowmii.lumina.scene.DynamicBlasItem
import me.snowmii.lumina.scene.EmitterCollector
import me.snowmii.lumina.scene.LightSink
import me.snowmii.lumina.scene.MeshBucket
import me.snowmii.lumina.scene.MeshBucketBuilder
import me.snowmii.lumina.scene.SectionEmitters
import me.snowmii.lumina.scene.StaticBlas
import me.snowmii.lumina.scene.StaticBlasManager
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.setting.FloatingTextMode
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
import net.minecraft.world.entity.Display
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.decoration.ArmorStand
import net.minecraft.world.entity.decoration.ItemFrame
import net.minecraft.world.entity.decoration.painting.Painting
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.phys.Vec3
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteOrder

/** Everything that is not terrain: still block entities and static entities merged per section, plus one fresh batch of what moves. */
internal class FeatureScene(
    private val context: VulkanContext,
    private val lightSink: LightSink,
    private val blasManager: StaticBlasManager,
    private val textures: BindlessTextureRegistry,
) : AutoCloseable {
    private open class StillSlot {
        var still: StaticBlas? = null
        var textures: IntOpenHashSet = EMPTY_INT_SET
        var awaited: List<Any> = emptyList()
    }

    private class Section(val animated: List<BlockEntity>) : StillSlot()
    private class EntitySection : StillSlot() {
        val entities = Int2ObjectOpenHashMap<CachedEntity>()
    }

    private class CachedEntity(var entity: Entity, var key: Any, var seenFrame: Int, var checkedTick: Int)
    private data class ItemKey(val item: Any, val count: Int, val patch: Any)
    private data class EntityStateKey(
        val x: Double, val y: Double, val z: Double, val yRot: Float, val xRot: Float,
        val flags: Int, val a: Any?, val b: Any? = null, val c: Any? = null,
    )

    private val shapes = FeatureShapes()
    private val capture = FeatureCapture(textures, shapes)
    private val poser = FeaturePoser(context)
    private val dynamicStream = FeatureStream(posesOnGpu = true)
    private val viewerStream = FeatureStream(posesOnGpu = true)
    private val stillStream = FeatureStream(posesOnGpu = false)
    private val emitterCollector = EmitterCollector()
    private val frameItems = ArrayList<DynamicBlasItem>(4)
    private val owners = Long2ObjectOpenHashMap<List<BlockEntity>>()
    private val sections = Long2ObjectOpenHashMap<Section>()
    private val staticEntities = Long2ObjectOpenHashMap<EntitySection>()
    private val entitySectionById = Int2LongOpenHashMap().apply { defaultReturnValue(NO_SECTION) }
    private val dirtyEntitySections = LongOpenHashSet()
    private val stillTextureRefs = Int2IntOpenHashMap()
    private val stale = LongOpenHashSet()
    private var entityFrame = 0
    private var lastFloatingTextMode = LuminaConfig.floatingTextMode
    var stillCount = 0; private set
    var stillRevision = 0L; private set

    fun install(section: Long, blockEntities: List<BlockEntity>) {
        if (blockEntities.isEmpty()) owners.remove(section) else owners.put(section, blockEntities)
        refresh(section)
    }

    fun refresh(section: Long) {
        stale.add(section)
    }

    fun refreshAllStill() {
        stale.addAll(sections.keys)
        dirtyEntitySections.addAll(staticEntities.keys)
    }

    fun unloadColumn(chunk: ChunkPos, sectionYs: IntRange, token: CompletionToken) {
        for (y in sectionYs) {
            val key = SectionPos.asLong(chunk.x(), y, chunk.z())
            stale.remove(key); owners.remove(key)
            sections.remove(key)?.let { dropSlot(it, token) { lightSink.removeFeatureSection(key) } }
        }
    }

    private fun dropSlot(slot: StillSlot, token: CompletionToken, removeLights: () -> Unit) {
        if (slot.textures.isNotEmpty()) {
            val it = slot.textures.iterator()
            while (it.hasNext()) {
                val idx = it.nextInt()
                if (stillTextureRefs.addTo(idx, -1) <= 1) stillTextureRefs.remove(idx)
            }
            slot.textures = EMPTY_INT_SET
        }
        slot.awaited = emptyList()
        slot.still?.let {
            blasManager.retire(token, it); removeLights(); slot.still = null; stillCount--; stillRevision++
        }
    }

    private fun finishSlot(
        slot: StillSlot, key: Long, origin: BlockPos, mesh: MeshBucket,
        putLights: (Long, SectionEmitters) -> Int,
        built: MutableList<Pair<MeshBucket, Int>>, builtSlots: MutableList<StillSlot>,
    ) {
        val used = if (mesh.recordCount == 0) EMPTY_INT_SET else IntOpenHashSet().also { set ->
            for (r in 0..<mesh.recordCount) set.add(TriangleRecord.featureTextureIndex(TriangleRecord.flags(mesh.records, r * TriangleRecord.INTS)))
            val it = set.iterator(); while (it.hasNext()) stillTextureRefs.addTo(it.nextInt(), 1)
        }
        slot.textures = used; slot.awaited = textures.takeCompositeMisses()
        if (mesh.triangleCount == 0) return
        val emitters = emitterCollector.collect(origin) { add(mesh, feature = true, stillStream::ownerAt) }
        built += mesh to putLights(key, emitters)
        builtSlots += slot
    }

    private fun buildStillBatch(cmd: VkCommandBuffer, arenas: UploadArenas, built: List<Pair<MeshBucket, Int>>, slots: List<StillSlot>) {
        if (built.isEmpty()) return
        FrameInstrumentation.gpu(cmd, "still-blas").use {
            blasManager.buildBatchStatic(cmd, arenas, built, feature = true)
        }.forEachIndexed { i, blas -> slots[i].still = blas }
        stillCount += built.size; stillRevision++
    }

    fun recordFrame(
        cmd: VkCommandBuffer, arenas: UploadArenas, level: ClientLevel, cameraPos: Vec3, anchor: BlockPos,
        particles: QuadParticleRenderState?, changedTextures: IntArray,
    ): List<DynamicBlasHandle> {
        capture.beginFrame()
        val retired = textures.retireUnusedComposites { index -> stillTextureRefs.get(index) > 0 }
        refreshTextures(if (retired.isEmpty()) changedTextures else changedTextures + retired)
        FrameInstrumentation.cpu("still-features").use { rebuildStale(cmd, arenas, level) }

        dynamicStream.clear(); viewerStream.clear()
        FrameInstrumentation.cpu("entities").use { captureEntities(cmd, arenas, level, cameraPos, anchor) }
        FrameInstrumentation.cpu("block-entities").use { captureAnimated(level, cameraPos, anchor) }
        if (particles != null) FrameInstrumentation.cpu("particles").use {
            capture.particles(particles, anchor.x, anchor.y, anchor.z, dynamicStream)
        }
        return upload(cmd, arenas, anchor)
    }

    private fun refreshTextures(changed: IntArray) {
        if (changed.isNotEmpty()) capture.forgetMaterials()
        fun check(map: Long2ObjectOpenHashMap<out StillSlot>, dirty: LongOpenHashSet) {
            for (e in map.long2ObjectEntrySet()) {
                val s = e.value
                if (changed.any { it in s.textures } || s.awaited.any(textures::isCompositeReady)) dirty.add(e.longKey)
            }
        }
        check(sections, stale); check(staticEntities, dirtyEntitySections)
    }

    private fun rebuildStale(cmd: VkCommandBuffer, arenas: UploadArenas, level: ClientLevel) {
        if (stale.isEmpty()) return
        val token = context.lastSubmittedToken()
        val built = ArrayList<Pair<MeshBucket, Int>>()
        val builtSlots = ArrayList<StillSlot>()
        val keys = stale.toLongArray(); stale.clear()
        for (key in keys) {
            sections.remove(key)?.let { dropSlot(it, token) { lightSink.removeFeatureSection(key) } }
            val (animated, still) = (owners.get(key) ?: continue).filter { capture.rendererOf(it) != null }.partition { isAnimated(level, it) }
            textures.takeCompositeMisses()
            val origin = SectionPos.of(key).origin()
            val section = Section(animated).also { sections.put(key, it) }
            finishSlot(section, key, origin, captureStill(still, origin), lightSink::putFeatureSection, built, builtSlots)
        }
        buildStillBatch(cmd, arenas, built, builtSlots)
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

    private fun itemKey(stack: ItemStack) = if (stack.isEmpty) null else ItemKey(stack.item, stack.count, stack.componentsPatch)

    private fun staticKey(entity: Entity, level: ClientLevel, partialTick: Float, textMode: FloatingTextMode): Any? {
        if (entity.isPassenger || entity.x != entity.xo || entity.y != entity.yo || entity.z != entity.zo) return null
        val fire = if (entity.isOnFire) 1 else 0
        return when (entity) {
            is Display -> {
                if (entity.billboardConstraints != Display.BillboardConstraints.FIXED ||
                    entity.yRot != entity.yRotO || entity.xRot != entity.xRotO ||
                    entity.calculateInterpolationProgress(partialTick) < 1f
                ) return null
                val rs = entity.renderState() ?: return null
                val sub: Any = when (entity) {
                    is Display.BlockDisplay -> entity.blockRenderState() ?: return null
                    is Display.TextDisplay -> entity.textRenderState() ?: return null
                    is Display.ItemDisplay -> entity.itemRenderState()?.let { it.itemTransform() to itemKey(it.itemStack()) } ?: return null
                    else -> return null
                }
                EntityStateKey(entity.x, entity.y, entity.z, entity.yRot, entity.xRot, fire or (if (entity.isCurrentlyGlowing) 2 else 0), rs, sub)
            }
            is ItemFrame -> if (entity.hasCustomName() && textMode == FloatingTextMode.RAYTRACED) null
            else EntityStateKey(entity.x, entity.y, entity.z, 0f, 0f, fire or (if (entity.isInvisible) 2 else 0) or (entity.rotation shl 2), entity.direction, itemKey(entity.item))
            is Painting -> EntityStateKey(entity.x, entity.y, entity.z, 0f, 0f, fire, entity.direction, entity.variant)
            is ArmorStand -> {
                if (entity.yBodyRot != entity.yBodyRotO || entity.yHeadRot != entity.yHeadRotO ||
                    entity.hurtTime != 0 || (level.gameTime - entity.lastHit) <= ArmorStand.WOBBLE_TIME ||
                    (entity.isCustomNameVisible && entity.hasCustomName() && textMode == FloatingTextMode.RAYTRACED)
                ) return null
                val flags = fire or (if (entity.isSmall) 2 else 0) or (if (entity.showArms()) 4 else 0) or
                    (if (entity.showBasePlate()) 8 else 0) or (if (entity.isInvisible) 16 else 0) or (if (entity.isMarker) 32 else 0)
                val poses = listOf(entity.headPose, entity.bodyPose, entity.leftArmPose, entity.rightArmPose, entity.leftLegPose, entity.rightLegPose)
                val equip = EQUIPMENT_SLOTS.map { itemKey(entity.getItemBySlot(it)) }
                EntityStateKey(entity.x, entity.y, entity.z, entity.yBodyRot, entity.yHeadRot, flags, poses, equip)
            }
            else -> null
        }
    }

    private fun restingEntity(entity: Entity): CachedEntity? {
        val section = entitySectionById.get(entity.id)
        return if (section == NO_SECTION) null else staticEntities.get(section)?.entities?.get(entity.id)
    }

    private fun captureEntities(cmd: VkCommandBuffer, arenas: UploadArenas, level: ClientLevel, cameraPos: Vec3, anchor: BlockPos) {
        val mc = Minecraft.getInstance()
        val camera = mc.gameRenderer.mainCamera()
        val viewer = camera.entity().takeUnless { camera.isDetached }
        val textMode = LuminaConfig.floatingTextMode
        if (textMode != lastFloatingTextMode) {
            lastFloatingTextMode = textMode; dirtyEntitySections.addAll(staticEntities.keys)
        }
        val frame = ++entityFrame
        val tick = mc.gui.hud.guiTicks
        for (entity in level.entitiesForRendering()) {
            val isViewer = entity === viewer
            if (isViewer && LuminaConfig.selfMode == SelfMode.HIDDEN || entity is LocalPlayer && entity !== camera.entity()) continue
            if (!isViewer && !entity.shouldRender(cameraPos.x, cameraPos.y, cameraPos.z)) continue
            if (entity is Display.TextDisplay && textMode == FloatingTextMode.RASTERIZED) continue
            val partialTick = mc.deltaTracker.getGameTimeDeltaPartialTick(!level.tickRateManager().isEntityFrozen(entity))
            val resting = restingEntity(entity)
            if (!isViewer && resting?.checkedTick == tick && resting.entity === entity) {
                resting.seenFrame = frame
                continue
            }
            val key = if (isViewer) null else staticKey(entity, level, partialTick, textMode)
            if (key != null) {
                val id = entity.id
                val secKey = SectionPos.asLong(entity.blockPosition())
                val prevSecKey = entitySectionById.get(id)
                val existing = if (prevSecKey == secKey) staticEntities.get(secKey)?.entities?.get(id)
                else if (prevSecKey != NO_SECTION) {
                    dirtyEntitySections.add(prevSecKey); staticEntities.get(prevSecKey)?.entities?.remove(id)
                } else null
                if (existing?.key == key) {
                    existing.entity = entity; existing.seenFrame = frame; existing.checkedTick = tick
                } else {
                    val sec = staticEntities.get(secKey) ?: EntitySection().also { staticEntities.put(secKey, it) }
                    sec.entities.put(id, CachedEntity(entity, key, frame, tick))
                    entitySectionById.put(id, secKey); dirtyEntitySections.add(secKey)
                }
                continue
            }
            val prevSecKey = entitySectionById.remove(entity.id)
            if (prevSecKey != NO_SECTION) {
                staticEntities.get(prevSecKey)?.entities?.remove(entity.id); dirtyEntitySections.add(prevSecKey)
            }
            capture.entity(entity, anchor.x, anchor.y, anchor.z, partialTick, if (isViewer) viewerStream else dynamicStream, isViewer)
        }
        if (!entitySectionById.isEmpty()) {
            val it = entitySectionById.int2LongEntrySet().fastIterator()
            while (it.hasNext()) {
                val e = it.next()
                val sec = staticEntities.get(e.longValue)
                if (sec?.entities?.get(e.intKey)?.seenFrame != frame) {
                    sec?.entities?.remove(e.intKey); it.remove(); dirtyEntitySections.add(e.longValue)
                }
            }
        }
        if (dirtyEntitySections.isEmpty()) return
        val token = context.lastSubmittedToken()
        val built = ArrayList<Pair<MeshBucket, Int>>()
        val builtSlots = ArrayList<StillSlot>()
        val keys = dirtyEntitySections.toLongArray(); dirtyEntitySections.clear()
        for (key in keys) {
            val section = staticEntities.get(key) ?: continue
            dropSlot(section, token) { lightSink.removeEntitySection(key) }
            if (section.entities.isEmpty()) {
                staticEntities.remove(key); continue
            }
            textures.takeCompositeMisses()
            val origin = SectionPos.of(key).origin()
            stillStream.clear()
            for (c in section.entities.values) capture.entity(c.entity, origin.x, origin.y, origin.z, 0f, stillStream, viewer = false)
            finishSlot(section, key, origin, stillStream.builder.build(), lightSink::putEntitySection, built, builtSlots)
        }
        buildStillBatch(cmd, arenas, built, builtSlots)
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
            val emitters = emitterCollector.collect(anchor) {
                dynamicStream.builder.collectEmitters(this, feature = true, dynamicStream::ownerAt)
                dynamicStream.blocks.collectEmitters(this, feature = false, dynamicStream::ownerAt)
                viewerStream.builder.collectEmitters(this, feature = true, viewerStream::ownerAt)
                viewerStream.blocks.collectEmitters(this, feature = false, viewerStream::ownerAt)
            }
            val lightBase = lightSink.putMoving(emitters)
            val viewerMask = if (LuminaConfig.selfMode == SelfMode.FULL) TerrainLayout.INSTANCE_MASK_OPAQUE else TerrainLayout.INSTANCE_MASK_VIEWER
            frameItems.clear()
            uploadMesh(cmd, arenas, dynamicStream.builder, dynamicStream, lightBase, TerrainLayout.INSTANCE_MASK_OPAQUE, anchor)?.let(frameItems::add)
            uploadMesh(cmd, arenas, dynamicStream.blocks, null, lightBase, TerrainLayout.INSTANCE_MASK_OPAQUE, anchor)?.let(frameItems::add)
            uploadMesh(cmd, arenas, viewerStream.builder, viewerStream, lightBase, viewerMask, anchor)?.let(frameItems::add)
            uploadMesh(cmd, arenas, viewerStream.blocks, null, lightBase, viewerMask, anchor)?.let(frameItems::add)
            frameItems
        }
        if (items.isEmpty()) return emptyList()
        cmd.barrierAfterTransfer()
        FrameInstrumentation.gpu(cmd, "feature-pose").use { poser.flush(cmd, arenas) }
        return FrameInstrumentation.gpu(cmd, "feature-blas").use { blasManager.buildDynamicBatch(cmd, arenas, items) }
    }

    /** Per geometry: captured quads, posed quads, particles, then loose triangles; the shared records need quads first. */
    private fun uploadMesh(
        cmd: VkCommandBuffer, arenas: UploadArenas, mesh: MeshBucketBuilder, posed: FeatureStream?, lightBase: Int, mask: Int, anchor: BlockPos,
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
        val geoms = if (solid.triangleCount > 0 && other.triangleCount > 0) listOf(solid, other)
        else if (solid.triangleCount > 0) listOf(solid) else listOf(other)
        return DynamicBlasItem(geoms, positions.address, records.address, lightBase, mask, anchor.x, anchor.y, anchor.z)
    }

    fun forEachStill(action: (Long, StaticBlas) -> Unit) {
        for (e in sections.long2ObjectEntrySet()) e.value.still?.let { action(e.longKey, it) }
        for (e in staticEntities.long2ObjectEntrySet()) e.value.still?.let { action(e.longKey, it) }
    }

    fun seal(token: CompletionToken) = poser.seal(token)

    fun clear(token: CompletionToken) {
        sections.values.forEach { s -> s.still?.let { blasManager.retire(token, it) } }
        staticEntities.values.forEach { s -> s.still?.let { blasManager.retire(token, it) } }
        sections.clear(); staticEntities.clear(); entitySectionById.clear(); dirtyEntitySections.clear()
        stillTextureRefs.clear(); owners.clear(); stale.clear(); stillCount = 0; stillRevision++
        capture.forgetMaterials(); shapes.clear(); poser.forgetShapes()
        lightSink.clearFeatures()
    }

    override fun close() {
        sections.values.forEach { it.still?.close() }
        staticEntities.values.forEach { it.still?.close() }
        sections.clear(); staticEntities.clear(); entitySectionById.clear(); dirtyEntitySections.clear()
        stillTextureRefs.clear()
        poser.close()
    }

    private companion object {
        const val NO_SECTION = Long.MIN_VALUE
        val EMPTY_INT_SET = IntOpenHashSet(0)
        val EQUIPMENT_SLOTS = EquipmentSlot.entries.toTypedArray()
    }
}
