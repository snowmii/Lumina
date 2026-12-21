package me.snowmii.lumina.scene.features

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import me.snowmii.lumina.debug.FrameInstrumentation
import me.snowmii.lumina.scene.BlockFaces
import me.snowmii.lumina.scene.EmissiveQuads
import me.snowmii.lumina.scene.EmitterFace
import me.snowmii.lumina.scene.LightSink
import me.snowmii.lumina.scene.SectionEmitters
import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.scene.emitterCutout
import me.snowmii.lumina.scene.featureEmitterTexInfo
import me.snowmii.lumina.scene.glowsEmitter
import me.snowmii.lumina.scene.terrain.TerrainSections
import me.snowmii.lumina.setting.FloatingTextMode
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.setting.SelfMode
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientChunkCache
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.player.LocalPlayer
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos
import net.minecraft.util.Mth
import net.minecraft.world.entity.Display
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.entity.BannerBlockEntity
import net.minecraft.world.level.block.entity.BeaconBeamOwner
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.chunk.EmptyLevelChunk
import net.minecraft.world.phys.Vec3

private const val ENTITY_KEY_TAG = 0x800L

internal class StaticFeatureSection(val key: Long) {
    var slot = -1
    var lightBase = 0
    var textureIndices: IntArray = EMPTY_INTS
    var placed = false

    companion object { val EMPTY_INTS = IntArray(0) }
}

internal class FeatureScene(private val lightSink: LightSink) {
    private val sections = Long2ObjectOpenHashMap<StaticFeatureSection>()
    private val staticBySection = Long2ObjectOpenHashMap<LongOpenHashSet>()
    private val dynamicBySection = Long2ObjectOpenHashMap<LongOpenHashSet>()
    private val columnSections = Long2ObjectOpenHashMap<LongOpenHashSet>()
    private val dirtyColumns = LongOpenHashSet()
    private val dirtyStaticSections = LongOpenHashSet()
    private val compositeWaits = HashMap<Any, LongOpenHashSet>()
    private val pinnedTextures = Int2IntOpenHashMap()
    private val staticStream = DirectFeatureStream()
    private val dynamicStream = DirectFeatureStream()
    private val viewerStream = DirectFeatureStream()
    private var dynamicTextures = StaticFeatureSection.EMPTY_INTS
    private var viewerTextures = StaticFeatureSection.EMPTY_INTS
    private var dynamicEmitterKeys = LongOpenHashSet()
    private var viewerOwnerKey = Long.MIN_VALUE
    private val dynamicEntities = ArrayList<Entity>()
    private val scratchPos = BlockPos.MutableBlockPos()
    private var hasParticles = false
    private var level: ClientLevel? = null
    private var seededColumns = false
    private var lastNeeEnabled = LuminaConfig.neeAt
    private var lastFloatingTextMode = LuminaConfig.floatingTextMode

    internal val removed = ArrayList<StaticFeatureSection>()
    var textureRevision = 0L; private set
    private var closedTextures = IntArray(0)
    var textureSize: (Int) -> Int = { 0 }; private set

    val isEmpty: Boolean
        get() = sections.isEmpty() && dynamicBySection.isEmpty() && dynamicEntities.isEmpty() &&
            dirtyColumns.isEmpty() && dirtyStaticSections.isEmpty() && removed.isEmpty()

    fun onColumnLoad(cx: Int, cz: Int) { dirtyColumns.add(ChunkPos.pack(cx, cz)) }
    fun onColumnUnload(cx: Int, cz: Int) { val c = ChunkPos.pack(cx, cz); dirtyColumns.remove(c); dropColumn(c) }

    fun onBlockChanged(pos: BlockPos, hasBlockEntity: Boolean) {
        if (hasBlockEntity) dirtyColumns.add(ChunkPos.pack(pos))
        markStaticDirtyNear(pos.asLong())
    }

    fun onBlockEntityData(pos: BlockPos) {
        val posLong = pos.asLong()
        if (!markStaticDirty(posLong) && !isTrackedDynamic(posLong)) dirtyColumns.add(ChunkPos.pack(pos))
    }

    fun onBlockEvent(pos: BlockPos) {
        val posLong = pos.asLong()
        if (!markStaticDirty(posLong) && !isTrackedDynamic(posLong)) dirtyColumns.add(ChunkPos.pack(pos))
        for (dir in Direction.entries) if (dir.axis.isHorizontal) markStaticDirty(BlockPos.offset(posLong, dir))
    }

    private fun isTrackedDynamic(posLong: Long): Boolean =
        dynamicBySection[blockSectionKey(posLong)]?.contains(posLong) == true

    fun wakeSection(sectionKey: Long) {
        if (staticBySection.containsKey(sectionKey) && !sections.containsKey(sectionKey)) {
            dirtyStaticSections.add(sectionKey)
        }
    }

    fun onLevelChange(newLevel: ClientLevel?) {
        level = newLevel
        clear()
        dirtyColumns.clear()
        seededColumns = false
    }

    fun clear() {
        for (section in sections.values) unplace(section)
        sections.clear()
        staticBySection.clear()
        dynamicBySection.clear()
        columnSections.clear()
        dirtyStaticSections.clear()
        dynamicEntities.clear()
        compositeWaits.clear()
        dynamicEmitterKeys.clear()
        dynamicTextures = setTextures(dynamicTextures, StaticFeatureSection.EMPTY_INTS)
        viewerTextures = setTextures(viewerTextures, StaticFeatureSection.EMPTY_INTS)
        viewerOwnerKey = Long.MIN_VALUE
        pinnedTextures.clear()
        lightSink.clearFeatures()
        lightSink.clearDynamic()
    }

    fun invalidateAll() {
        for (section in sections.values) {
            section.placed = false
            dirtyStaticSections.add(section.key)
        }
        val iter = staticBySection.keys.longIterator()
        while (iter.hasNext()) dirtyStaticSections.add(iter.nextLong())
        compositeWaits.clear()
        seededColumns = false
    }

    fun onDropUnloadedColumns(current: ClientLevel) {
        fun dropped(col: Long) = current.chunkSource.getChunk(ChunkPos.getX(col), ChunkPos.getZ(col), false).let {
            it == null || it is EmptyLevelChunk
        }
        dirtyColumns.removeIf(::dropped)
        for (col in columnSections.keys.toLongArray()) if (dropped(col)) dropColumn(col)
    }

    fun retireTextures(closedIndices: IntArray) {
        if (closedIndices.isEmpty()) return
        textureRevision++
        closedTextures = if (closedTextures.isEmpty()) closedIndices else closedTextures + closedIndices
        for (section in sections.values) {
            if (section.textureIndices.any { it in closedIndices }) dirtyStaticSections.add(section.key)
        }
    }

    fun drainClosedTextures(): IntArray = closedTextures.also { closedTextures = StaticFeatureSection.EMPTY_INTS }

    fun prepare(
        capture: FeatureCapture?,
        camera: Vec3,
        terrainSections: TerrainSections,
        hasDynamicBlas: Boolean,
        hasViewerBlas: Boolean,
    ): Boolean {
        val newlySeen = terrainSections.newlySeen.longIterator()
        while (newlySeen.hasNext()) wakeSection(newlySeen.nextLong())
        terrainSections.newlySeen.clear()
        val current = level
        if (current == null || capture == null) {
            if (current == null) clear()
            return removed.isNotEmpty() || hasDynamicBlas || hasViewerBlas
        }
        if (LuminaConfig.neeAt != lastNeeEnabled || LuminaConfig.floatingTextMode != lastFloatingTextMode) {
            lastNeeEnabled = LuminaConfig.neeAt
            lastFloatingTextMode = LuminaConfig.floatingTextMode
            invalidateAll()
        }
        FrameInstrumentation.cpu(FrameInstrumentation.Zone.BLOCK_ENTITY_CAPTURE).use {
            if (!seededColumns) { seededColumns = true; seedLoadedColumns(current, camera) }
            refreshDirtyColumns(current, capture)
            pollCompositeWaits(capture)
            syncGlobalBlockEntities(current)
        }
        FrameInstrumentation.cpu(FrameInstrumentation.Zone.ENTITY_CAPTURE).use {
            collectWorldEntities(current, camera, terrainSections)
        }
        hasParticles = Minecraft.getInstance().gameRenderer.gameRenderState().levelRenderState
            .particlesRenderState.particles.isNotEmpty()
        return removed.isNotEmpty() || dirtyStaticSections.isNotEmpty() || dynamicBySection.isNotEmpty() ||
            dynamicEntities.isNotEmpty() || hasParticles || hasDynamicBlas || activeViewer() != null || hasViewerBlas
    }

    fun collectFrame(capture: FeatureCapture, origin: Long, terrainSections: TerrainSections, blases: FeatureBlases) {
        val current = level ?: return
        textureSize = capture::textureSize
        val chunkSource = current.chunkSource
        val nee = LuminaConfig.neeAt
        rebuildDirtyStaticSections(capture, chunkSource, nee, blases)
        collectDynamic(current, capture, chunkSource, origin, nee, terrainSections, blases)
        collectViewer(current, capture, origin, nee, blases)
        retireTextures(capture.retireUnusedComposites(pinnedTextures::containsKey))
    }

    private fun rebuildDirtyStaticSections(
        capture: FeatureCapture, chunkSource: ClientChunkCache, nee: Boolean, blases: FeatureBlases,
    ) {
        if (dirtyStaticSections.isEmpty()) return
        FrameInstrumentation.cpu(FrameInstrumentation.Zone.BLOCK_ENTITY_CAPTURE).use {
            for (sectionKey in dirtyStaticSections.toLongArray()) {
                dirtyStaticSections.remove(sectionKey)
                val staticSet = staticBySection[sectionKey]
                if (staticSet == null || staticSet.isEmpty()) {
                    sections.remove(sectionKey)?.let(::unplace)
                    continue
                }
                val sx = SectionPos.x(sectionKey); val sy = SectionPos.y(sectionKey); val sz = SectionPos.z(sectionKey)
                val chunk = chunkSource.getChunk(sx, sz, false)?.takeUnless { it is EmptyLevelChunk }
                val originX = SectionPos.sectionToBlockCoord(sx)
                val originY = SectionPos.sectionToBlockCoord(sy)
                val originZ = SectionPos.sectionToBlockCoord(sz)
                staticStream.clear()
                capture.takeCompositeMisses()
                capture.beginWorld(staticStream)
                try {
                    val iter = staticSet.longIterator()
                    while (iter.hasNext()) {
                        val posLong = iter.nextLong()
                        val be = chunk?.getBlockEntity(scratchPos.set(BlockPos.getX(posLong), BlockPos.getY(posLong), BlockPos.getZ(posLong)))
                        if (be == null || be.isRemoved) { iter.remove(); continue }
                        capture.captureBlockEntity(be, BlockPos.getX(posLong) - originX, BlockPos.getY(posLong) - originY, BlockPos.getZ(posLong) - originZ)
                    }
                    if (staticSet.isEmpty()) staticBySection.remove(sectionKey)
                } finally {
                    capture.endWorld()
                }
                val misses = capture.takeCompositeMisses()
                if (misses.isNotEmpty()) {
                    for (miss in misses) compositeWaits.getOrPut(miss, ::LongOpenHashSet).add(sectionKey)
                }
                if (staticStream.triangleCount == 0) {
                    sections.remove(sectionKey)?.let(::unplace)
                    continue
                }
                val emitters = if (nee && staticStream.hasEmission) collectEmitters(sectionKey, staticStream) else SectionEmitters.EMPTY
                val existing = sections[sectionKey]
                val section = existing ?: StaticFeatureSection(sectionKey)
                if (blases.place(section, staticStream)) {
                    if (existing == null) sections.put(sectionKey, section)
                    section.lightBase = lightSink.putFeatureSection(sectionKey, emitters)
                    section.placed = true
                    section.textureIndices = setTextures(section.textureIndices, textureArray(staticStream))
                } else {
                    dirtyStaticSections.add(sectionKey)
                }
            }
        }
    }

    private fun collectDynamic(
        current: ClientLevel, capture: FeatureCapture, chunkSource: ClientChunkCache,
        origin: Long, nee: Boolean, terrainSections: TerrainSections, blases: FeatureBlases,
    ) {
        dynamicStream.clear()
        val prevEmitters = dynamicEmitterKeys
        val nextEmitters = LongOpenHashSet()
        val originX = SectionPos.sectionToBlockCoord(SectionPos.x(origin))
        val originY = SectionPos.sectionToBlockCoord(SectionPos.y(origin))
        val originZ = SectionPos.sectionToBlockCoord(SectionPos.z(origin))
        if (dynamicBySection.isNotEmpty() || dynamicEntities.isNotEmpty() || hasParticles) {
            val deltaTracker = Minecraft.getInstance().deltaTracker
            val tickRates = current.tickRateManager()
            capture.beginWorld(dynamicStream)
            try {
                if (dynamicBySection.isNotEmpty()) {
                    FrameInstrumentation.cpu(FrameInstrumentation.Zone.BLOCK_ENTITY_CAPTURE).use {
                        val secIter = dynamicBySection.long2ObjectEntrySet().fastIterator()
                        while (secIter.hasNext()) {
                            val entry = secIter.next()
                            val sectionKey = entry.longKey
                            val reachable = !terrainSections.hasLoadedColumns || terrainSections.isSectionReachable(sectionKey)
                            val chunk = chunkSource.getChunk(SectionPos.x(sectionKey), SectionPos.z(sectionKey), false)
                                ?.takeUnless { it is EmptyLevelChunk }
                            val posIter = entry.value.longIterator()
                            while (posIter.hasNext()) {
                                val posLong = posIter.nextLong()
                                val bx = BlockPos.getX(posLong); val by = BlockPos.getY(posLong); val bz = BlockPos.getZ(posLong)
                                val be = chunk?.getBlockEntity(scratchPos.set(bx, by, bz))
                                if (be == null || be.isRemoved) { posIter.remove(); continue }
                                if (be !is BeaconBeamOwner && !reachable) continue
                                dynamicStream.beginSlice()
                                capture.captureBlockEntity(be, bx - originX, by - originY, bz - originZ)
                                if (nee && dynamicStream.sliceEmitted &&
                                    publishDynamicSlice(posLong, dynamicStream, originX, originY, originZ, bx, by, bz)
                                ) nextEmitters.add(posLong)
                            }
                            if (entry.value.isEmpty()) secIter.remove()
                        }
                    }
                }
                if (dynamicEntities.isNotEmpty()) {
                    FrameInstrumentation.cpu(FrameInstrumentation.Zone.ENTITY_CAPTURE).use {
                        for (entity in dynamicEntities) {
                            if (entity.isRemoved) continue
                            val partial = deltaTracker.getGameTimeDeltaPartialTick(!tickRates.isEntityFrozen(entity))
                            dynamicStream.beginSlice()
                            capture.captureEntity(entity, partial, originX, originY, originZ)
                            val ownerKey = entityOwnerKey(entity.id)
                            if (nee && dynamicStream.sliceEmitted &&
                                publishDynamicSlice(ownerKey, dynamicStream, originX, originY, originZ,
                                    Mth.floor(entity.x), Mth.floor(entity.y), Mth.floor(entity.z))
                            ) nextEmitters.add(ownerKey)
                        }
                    }
                }
                if (hasParticles) FrameInstrumentation.cpu(FrameInstrumentation.Zone.PARTICLE_CAPTURE).use {
                    dynamicStream.beginSlice()
                    capture.captureParticles(originX, originY, originZ)
                }
            } finally {
                capture.endWorld()
            }
        }
        val stale = prevEmitters.longIterator()
        while (stale.hasNext()) {
            val key = stale.nextLong()
            if (!nextEmitters.contains(key)) lightSink.removeDynamicEmitter(key)
        }
        dynamicEmitterKeys = nextEmitters
        if (dynamicStream.triangleCount > 0) {
            if (blases.placeDynamic(dynamicStream)) dynamicTextures = setTextures(dynamicTextures, textureArray(dynamicStream))
        } else {
            blases.clearDynamic()
            dynamicTextures = setTextures(dynamicTextures, StaticFeatureSection.EMPTY_INTS)
        }
    }

    private fun collectViewer(
        current: ClientLevel, capture: FeatureCapture, origin: Long, nee: Boolean, blases: FeatureBlases,
    ) {
        val viewer = activeViewer()
        if (viewer == null || viewer.isRemoved) {
            if (viewerOwnerKey != Long.MIN_VALUE) { lightSink.removeDynamicEmitter(viewerOwnerKey); viewerOwnerKey = Long.MIN_VALUE }
            blases.clearViewer()
            viewerTextures = setTextures(viewerTextures, StaticFeatureSection.EMPTY_INTS)
            return
        }
        val ownerKey = entityOwnerKey(viewer.id)
        if (viewerOwnerKey != Long.MIN_VALUE && viewerOwnerKey != ownerKey) lightSink.removeDynamicEmitter(viewerOwnerKey)
        viewerOwnerKey = ownerKey
        val originX = SectionPos.sectionToBlockCoord(SectionPos.x(origin))
        val originY = SectionPos.sectionToBlockCoord(SectionPos.y(origin))
        val originZ = SectionPos.sectionToBlockCoord(SectionPos.z(origin))
        val partial = Minecraft.getInstance().deltaTracker.getGameTimeDeltaPartialTick(!current.tickRateManager().isEntityFrozen(viewer))
        viewerStream.clear()
        FrameInstrumentation.cpu(FrameInstrumentation.Zone.ENTITY_CAPTURE).use {
            capture.beginWorld(viewerStream)
            try { capture.captureEntity(viewer, partial, originX, originY, originZ, viewer = true) }
            finally { capture.takeCompositeMisses(); capture.endWorld() }
        }
        if (!nee || !viewerStream.sliceEmitted ||
            !publishDynamicSlice(ownerKey, viewerStream, originX, originY, originZ,
                Mth.floor(viewer.x), Mth.floor(viewer.y), Mth.floor(viewer.z))
        ) lightSink.removeDynamicEmitter(ownerKey)
        if (viewerStream.triangleCount > 0) {
            if (blases.placeViewer(viewerStream)) viewerTextures = setTextures(viewerTextures, textureArray(viewerStream))
        } else {
            blases.clearViewer()
            viewerTextures = setTextures(viewerTextures, StaticFeatureSection.EMPTY_INTS)
        }
    }

    private fun collectWorldEntities(current: ClientLevel, camera: Vec3, terrainSections: TerrainSections) {
        dynamicEntities.clear()
        val mcCamera = Minecraft.getInstance().gameRenderer.mainCamera()
        val viewer = mcCamera.takeUnless { it.isDetached }?.entity()
        val floatingMode = LuminaConfig.floatingTextMode
        for (entity in current.entitiesForRendering()) {
            if (entity === viewer || (entity is LocalPlayer && entity !== mcCamera.entity())) continue
            if (floatingMode == FloatingTextMode.RASTERIZED && entity is Display.TextDisplay) continue
            if (!entity.shouldRender(camera.x, camera.y, camera.z)) continue
            val sectionKey = SectionPos.asLong(
                SectionPos.blockToSectionCoord(entity.blockX),
                SectionPos.blockToSectionCoord(entity.blockY),
                SectionPos.blockToSectionCoord(entity.blockZ),
            )
            if (!terrainSections.hasLoadedColumns || terrainSections.isSectionReachable(sectionKey)) dynamicEntities.add(entity)
        }
    }

    private fun activeViewer(): Entity? {
        if (LuminaConfig.selfMode == SelfMode.HIDDEN) return null
        val mcCamera = Minecraft.getInstance().gameRenderer.mainCamera()
        return mcCamera.takeUnless { it.isDetached }?.entity()
    }

    private fun textureArray(stream: DirectFeatureStream): IntArray =
        if (stream.textureIndices.isEmpty()) StaticFeatureSection.EMPTY_INTS else stream.textureIndices.toIntArray()

    private fun setTextures(old: IntArray, next: IntArray): IntArray {
        for (index in old) if (pinnedTextures.addTo(index, -1) == 1) pinnedTextures.remove(index)
        for (index in next) pinnedTextures.addTo(index, 1)
        return next
    }

    private fun unplace(section: StaticFeatureSection) {
        lightSink.removeFeatureSection(section.key)
        section.lightBase = 0
        section.placed = false
        if (section.textureIndices.isNotEmpty()) section.textureIndices = setTextures(section.textureIndices, StaticFeatureSection.EMPTY_INTS)
        if (section.slot >= 0) removed += section
    }

    private fun seedLoadedColumns(current: ClientLevel, camera: Vec3) {
        val camCx = SectionPos.blockToSectionCoord(Mth.floor(camera.x))
        val camCz = SectionPos.blockToSectionCoord(Mth.floor(camera.z))
        val r = Minecraft.getInstance().options.effectiveRenderDistance + 1
        for (cx in camCx - r..camCx + r) for (cz in camCz - r..camCz + r) {
            val chunk = current.chunkSource.getChunk(cx, cz, false)
            if (chunk != null && chunk !is EmptyLevelChunk && chunk.blockEntities.isNotEmpty()) dirtyColumns.add(ChunkPos.pack(cx, cz))
        }
    }

    private fun refreshDirtyColumns(current: ClientLevel, capture: FeatureCapture) {
        if (dirtyColumns.isEmpty()) return
        val iter = dirtyColumns.longIterator()
        while (iter.hasNext()) {
            val col = iter.nextLong()
            val chunk = current.chunkSource.getChunk(ChunkPos.getX(col), ChunkPos.getZ(col), false)
            if (chunk == null || chunk is EmptyLevelChunk || chunk.blockEntities.isEmpty()) { dropColumn(col); continue }
            val nextStatic = Long2ObjectOpenHashMap<LongOpenHashSet>()
            val nextDynamic = Long2ObjectOpenHashMap<LongOpenHashSet>()
            for (be in chunk.blockEntities.values) {
                if (be.isRemoved || !capture.hasBlockEntityRenderer(be)) continue
                val target = if (isDynamicBlockEntity(current, be)) nextDynamic else nextStatic
                target.computeIfAbsent(SectionPos.asLong(be.blockPos)) { LongOpenHashSet() }.add(be.blockPos.asLong())
            }
            val nextKeys = LongOpenHashSet().apply { addAll(nextStatic.keys); addAll(nextDynamic.keys) }
            columnSections[col]?.let { oldSections ->
                val prev = oldSections.longIterator()
                while (prev.hasNext()) {
                    val oldKey = prev.nextLong()
                    if (!nextKeys.contains(oldKey)) { prev.remove(); dropSection(oldKey) }
                }
            }
            val colSet = columnSections.computeIfAbsent(col) { LongOpenHashSet() }
            colSet.addAll(nextKeys)
            val keyIter = nextKeys.longIterator()
            while (keyIter.hasNext()) {
                val sectionKey = keyIter.nextLong()
                val newStatic = nextStatic[sectionKey]
                val oldStatic = if (newStatic != null) staticBySection.put(sectionKey, newStatic) else staticBySection.remove(sectionKey)
                if (oldStatic != newStatic) dirtyStaticSections.add(sectionKey)
                val newDynamic = nextDynamic[sectionKey]
                if (newDynamic != null) dynamicBySection.put(sectionKey, newDynamic) else dynamicBySection.remove(sectionKey)
            }
        }
        dirtyColumns.clear()
    }

    private fun syncGlobalBlockEntities(current: ClientLevel) {
        if (current.globallyRenderedBlockEntities.isEmpty()) return
        val globals = current.globallyRenderedBlockEntities.iterator()
        while (globals.hasNext()) {
            val be = globals.next()
            if (be.isRemoved) { globals.remove(); continue }
            if (be is BeaconBeamOwner) {
                val sectionKey = SectionPos.asLong(be.blockPos)
                dynamicBySection.computeIfAbsent(sectionKey) { LongOpenHashSet() }.add(be.blockPos.asLong())
                columnSections.computeIfAbsent(ChunkPos.pack(be.blockPos)) { LongOpenHashSet() }.add(sectionKey)
            }
        }
    }

    private fun pollCompositeWaits(capture: FeatureCapture) {
        if (compositeWaits.isEmpty()) return
        val waits = compositeWaits.entries.iterator()
        while (waits.hasNext()) {
            val (key, sectionKeys) = waits.next()
            if (!capture.isCompositeReady(key)) continue
            val iter = sectionKeys.longIterator()
            while (iter.hasNext()) dirtyStaticSections.add(iter.nextLong())
            waits.remove()
        }
    }

    private fun markStaticDirtyNear(posLong: Long) {
        markStaticDirty(posLong)
        for (dir in Direction.entries) markStaticDirty(BlockPos.offset(posLong, dir))
    }

    private fun markStaticDirty(posLong: Long): Boolean {
        val sectionKey = blockSectionKey(posLong)
        if (staticBySection[sectionKey]?.contains(posLong) != true) return false
        dirtyStaticSections.add(sectionKey)
        return true
    }

    private fun dropSection(sectionKey: Long) {
        staticBySection.remove(sectionKey)
        dynamicBySection.remove(sectionKey)?.let { dyn ->
            val iter = dyn.longIterator()
            while (iter.hasNext()) lightSink.removeDynamicEmitter(iter.nextLong())
        }
        dirtyStaticSections.remove(sectionKey)
        sections.remove(sectionKey)?.let(::unplace)
    }

    private fun dropColumn(col: Long) {
        val inCol = columnSections.remove(col) ?: return
        val iter = inCol.longIterator()
        while (iter.hasNext()) dropSection(iter.nextLong())
    }

    private fun publishDynamicSlice(
        ownerKey: Long, stream: DirectFeatureStream,
        originX: Int, originY: Int, originZ: Int,
        bx: Int, by: Int, bz: Int,
    ): Boolean {
        val faces = ArrayList<EmitterFace>()
        val dx = (originX - bx).toFloat(); val dy = (originY - by).toFloat(); val dz = (originZ - bz).toFloat()
        val quads = EmissiveQuads()
        fun add(bucket: DirectMaterialBucket) = visitEmitters(bucket, dx, dy, dz, quads, bucket.sliceQuadStart, bucket.sliceTailStart) {
            if (quads.faces.isNotEmpty()) { faces += quads.faces; quads.clear() }
        }
        add(stream.opaque)
        add(stream.nonOpaque)
        if (faces.isEmpty()) { lightSink.removeDynamicEmitter(ownerKey); return false }
        val id = lightSink.putDynamicEmitter(ownerKey, BlockPos(bx, by, bz), faces)
        stampOrdinals(stream.opaque, bucketStartQ = stream.opaque.sliceQuadStart, bucketStartT = stream.opaque.sliceTailStart, id)
        stampOrdinals(stream.nonOpaque, bucketStartQ = stream.nonOpaque.sliceQuadStart, bucketStartT = stream.nonOpaque.sliceTailStart, id)
        return true
    }

    private companion object {
        fun isDynamicBlockEntity(level: ClientLevel, be: BlockEntity): Boolean =
            be is BeaconBeamOwner || be is BannerBlockEntity || be.blockState.getTicker(level, be.type) != null

        fun entityOwnerKey(id: Int): Long = (id.toLong() shl 12) or ENTITY_KEY_TAG

        fun blockSectionKey(posLong: Long): Long = SectionPos.asLong(
            SectionPos.blockToSectionCoord(BlockPos.getX(posLong)),
            SectionPos.blockToSectionCoord(BlockPos.getY(posLong)),
            SectionPos.blockToSectionCoord(BlockPos.getZ(posLong)),
        )

        fun collectEmitters(sectionKey: Long, stream: DirectFeatureStream): SectionEmitters {
            if (!stream.hasEmission) return SectionEmitters.EMPTY
            val blocks = BlockFaces(SectionPos.of(sectionKey).origin())
            val quads = EmissiveQuads()
            fun add(bucket: DirectMaterialBucket) = visitEmitters(bucket, 0f, 0f, 0f, quads) { stamp ->
                if (quads.faces.isNotEmpty()) blocks.add(quads.faces, stamp)
            }
            add(stream.opaque)
            add(stream.nonOpaque)
            return blocks.emitters()
        }

        fun visitEmitters(
            bucket: DirectMaterialBucket, dx: Float, dy: Float, dz: Float, quads: EmissiveQuads,
            quadStart: Int = 0, tailStart: Int = 0, visit: ((Int) -> Unit) -> Unit,
        ) {
            if (bucket.isEmpty) return
            val qr = bucket.quadRecords; val qv = bucket.quadVertices
            for (q in quadStart until bucket.quadCount) {
                val rb = q * TriangleRecord.UINTS
                val level = TriangleRecord.emission(qr, rb)
                if (!glowsEmitter(level) || bucket.isDirectRadianceQuad(q)) continue
                val vb = q * DirectMaterialBucket.FLOATS_PER_QUAD
                for (c in 0..5) quads.recordCorner(c, qv, vb + c * 3, TriangleRecord.packedUv(qr, rb, c % 3, c >= 3), dx, dy, dz)
                quads.clear()
                quads.pair(level, TriangleRecord.tint(qr, rb), featureEmitterTexInfo(qr[rb + TriangleRecord.FLAGS_WORD]), emitterCutout(qr, rb))
                visit { TriangleRecord.setEmitterOrdinal(qr, rb, it) }
            }
            val tr = bucket.tailRecords; val tv = bucket.tailVertices
            for (t in tailStart until bucket.tailCount) {
                val rb = t * TriangleRecord.UINTS
                val level = TriangleRecord.emission(tr, rb)
                if (!glowsEmitter(level) || bucket.isDirectRadianceTail(t)) continue
                val vb = t * DirectMaterialBucket.FLOATS_PER_TRIANGLE
                for (c in 0..2) quads.recordCorner(c, tv, vb + c * 3, TriangleRecord.packedUv(tr, rb, c, false), dx, dy, dz)
                quads.clear()
                quads.lone(level, TriangleRecord.tint(tr, rb), featureEmitterTexInfo(tr[rb + TriangleRecord.FLAGS_WORD]), emitterCutout(tr, rb))
                visit { TriangleRecord.setEmitterOrdinal(tr, rb, it) }
            }
        }

        fun stampOrdinals(bucket: DirectMaterialBucket, bucketStartQ: Int, bucketStartT: Int, id: Int) {
            val qr = bucket.quadRecords
            for (q in bucketStartQ until bucket.quadCount) {
                val rb = q * TriangleRecord.UINTS
                if (glowsEmitter(TriangleRecord.emission(qr, rb)) && !bucket.isDirectRadianceQuad(q)) {
                    TriangleRecord.setEmitterOrdinal(qr, rb, id)
                }
            }
            val tr = bucket.tailRecords
            for (t in bucketStartT until bucket.tailCount) {
                val rb = t * TriangleRecord.UINTS
                if (glowsEmitter(TriangleRecord.emission(tr, rb)) && !bucket.isDirectRadianceTail(t)) {
                    TriangleRecord.setEmitterOrdinal(tr, rb, id)
                }
            }
        }
    }
}
