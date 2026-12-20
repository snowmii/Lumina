package me.snowmii.lumina.engine.accel.features

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap
import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap
import it.unimi.dsi.fastutil.ints.IntOpenHashSet
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongArrayList
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.accel.terrain.TerrainSections
import me.snowmii.lumina.engine.gi.DynamicEmitters
import me.snowmii.lumina.engine.gi.StaticLightIds
import me.snowmii.lumina.engine.gi.SectionLights
import me.snowmii.lumina.engine.gi.StaticLightArena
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
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.decoration.ItemFrame
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.entity.BeaconBeamOwner
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.entity.SpawnerBlockEntity
import net.minecraft.world.level.block.entity.TrialSpawnerBlockEntity
import net.minecraft.world.level.chunk.EmptyLevelChunk
import net.minecraft.world.phys.Vec3

private const val MIN_SETTLE_TICKS = 2
private const val ENTITY_SETTLE_FLOOR_TICKS = 10
private const val MAX_ENTITY_SETTLE_TICKS = 160
private const val SPAWNER_ACTIVATION_RANGE = 16
private const val ENTITY_KEY_TAG = 0x800L
private const val ENTITY_KEY_MASK = 0xFFFL
private const val MIX = -0x61c8864680b583ebL
private const val HASH_SEED = 0x517C_C1B7_2722_0A95L

internal class StaticFeatureSection(val key: Long) {
    var slot = -1
    var lightBase = 0
    var textureIndices: IntArray = EMPTY_INTS
    var placed = false

    companion object { val EMPTY_INTS = IntArray(0) }
}

internal class TrackedOwner(var sectionKey: Long) {
    var lastHash = 0L
    var lastObservedTick = Long.MIN_VALUE
    var unchangedTicks = 0
    var pendingComposite = false

    fun reset() {
        lastHash = 0L
        lastObservedTick = Long.MIN_VALUE
        unchangedTicks = 0
        pendingComposite = false
    }

    fun observe(
        hash: Long,
        gameTime: Long,
        blocked: Boolean,
        settledInSection: Int,
        floor: Int = MIN_SETTLE_TICKS,
    ): Boolean {
        if (hash != lastHash || blocked || pendingComposite) {
            lastHash = hash
            lastObservedTick = gameTime
            unchangedTicks = 0
            return false
        }
        if (gameTime == lastObservedTick) return false
        lastObservedTick = gameTime
        unchangedTicks++
        return unchangedTicks >= maxOf(floor, settledInSection)
    }
}

private class TailStream {
    val stream = DirectFeatureStream()
    var textureIndices = StaticFeatureSection.EMPTY_INTS
    var lastHash = 0L
    var hasHash = false
}

internal class FeatureScene(lightIds: StaticLightIds) {
    val lightArena = StaticLightArena(lightIds)
    val dynamicEmitters = DynamicEmitters()
    private val sections = Long2ObjectOpenHashMap<StaticFeatureSection>()
    private val sectionBlockEntities = Long2ObjectOpenHashMap<LongOpenHashSet>()
    private val settledBySection = Long2ObjectOpenHashMap<LongOpenHashSet>()
    private val settledEmpty = LongOpenHashSet()
    private val active = Long2ObjectOpenHashMap<TrackedOwner>()
    private val compositeWaits = HashMap<Any, LongOpenHashSet>()
    private val proximityRange = Long2IntOpenHashMap()
    private val columnSections = Long2ObjectOpenHashMap<LongOpenHashSet>()
    private val dirtyColumns = LongOpenHashSet()
    private val dirtyStaticSections = LongOpenHashSet()
    private val settledEntitySection = Int2LongOpenHashMap().apply { defaultReturnValue(Long.MIN_VALUE) }
    private val settledEntityHashes = Int2LongOpenHashMap()
    private val settledEntityTick = Int2LongOpenHashMap()
    private val entitySettleFloor = Int2IntOpenHashMap().apply { defaultReturnValue(ENTITY_SETTLE_FLOOR_TICKS) }
    private val pendingEntityRecheck = IntOpenHashSet()
    private val pendingMapIds = IntOpenHashSet()
    private val seenEntities = IntOpenHashSet()
    private val reachabilityCache = Long2ByteOpenHashMap()
    private val pinnedTextures = Int2IntOpenHashMap()
    private val staticStream = DirectFeatureStream()
    private val dynamicTail = TailStream()
    private val viewerTail = TailStream()
    private var viewerOwnerKey = Long.MIN_VALUE
    internal val removed = ArrayList<StaticFeatureSection>()

    private var level: ClientLevel? = null
    private var seededColumns = false
    private var lastNeeEnabled = LuminaConfig.neeAt
    private var lastFloatingTextMode = LuminaConfig.floatingTextMode
    private var lastPlayerX = Int.MIN_VALUE; private var lastPlayerY = Int.MIN_VALUE; private var lastPlayerZ = Int.MIN_VALUE

    var textureRevision = 0L; private set
    private var closedTextures = IntArray(0)
    var textureSize: (Int) -> Int = { 0 }; private set

    val isEmpty: Boolean
        get() = sections.isEmpty() && active.isEmpty() && dirtyColumns.isEmpty() &&
            dirtyStaticSections.isEmpty() && removed.isEmpty()

    fun onColumnLoad(cx: Int, cz: Int) { dirtyColumns.add(ChunkPos.pack(cx, cz)) }
    fun onColumnUnload(cx: Int, cz: Int) { val c = ChunkPos.pack(cx, cz); dirtyColumns.remove(c); dropColumn(c) }
    fun onMapDataChanged(mapId: Int) { pendingMapIds.add(mapId) }

    fun onBlockChanged(pos: BlockPos, hasBlockEntity: Boolean) {
        if (hasBlockEntity) dirtyColumns.add(ChunkPos.pack(pos))
        val posLong = pos.asLong()
        wakeBlockEntity(posLong)
        for (dir in Direction.entries) wakeBlockEntity(BlockPos.offset(posLong, dir))
    }

    fun onBlockEntityData(pos: BlockPos) {
        if (!wakeBlockEntity(pos.asLong())) dirtyColumns.add(ChunkPos.pack(pos))
    }

    fun onBlockEvent(pos: BlockPos) {
        val posLong = pos.asLong()
        if (!wakeBlockEntity(posLong)) dirtyColumns.add(ChunkPos.pack(pos))
        wakeBlockEntity(BlockPos.offset(posLong, Direction.NORTH))
        wakeBlockEntity(BlockPos.offset(posLong, Direction.SOUTH))
        wakeBlockEntity(BlockPos.offset(posLong, Direction.EAST))
        wakeBlockEntity(BlockPos.offset(posLong, Direction.WEST))
    }

    fun onEntityWake(id: Int) {
        val key = entityOwnerKey(id)
        active[key]?.let { it.reset(); dynamicTail.hasHash = false; return }
        if (settledEntitySection.containsKey(id) || settledEmpty.contains(key)) pendingEntityRecheck.add(id)
    }

    fun wakeSection(sectionKey: Long) {
        val all = sectionBlockEntities[sectionKey] ?: return
        val settled = settledBySection[sectionKey]
        val iter = all.longIterator()
        while (iter.hasNext()) {
            val posLong = iter.nextLong()
            if (settled?.contains(posLong) == true || settledEmpty.contains(posLong) || active.containsKey(posLong)) continue
            addActive(posLong, sectionKey)
        }
    }

    fun onLevelChange(newLevel: ClientLevel?) {
        level = newLevel
        clear()
        dirtyColumns.clear()
        seededColumns = false
        lastPlayerX = Int.MIN_VALUE; lastPlayerY = Int.MIN_VALUE; lastPlayerZ = Int.MIN_VALUE
    }

    fun clear() {
        for (section in sections.values) unplace(section)
        sections.clear()
        sectionBlockEntities.clear()
        settledBySection.clear()
        settledEmpty.clear()
        active.clear()
        compositeWaits.clear()
        proximityRange.clear()
        columnSections.clear()
        dirtyStaticSections.clear()
        settledEntitySection.clear()
        settledEntityHashes.clear()
        settledEntityTick.clear()
        entitySettleFloor.clear()
        pendingEntityRecheck.clear()
        pendingMapIds.clear()
        seenEntities.clear()
        reachabilityCache.clear()
        setTailTextures(dynamicTail, StaticFeatureSection.EMPTY_INTS)
        setTailTextures(viewerTail, StaticFeatureSection.EMPTY_INTS)
        dynamicTail.hasHash = false
        viewerTail.hasHash = false
        viewerOwnerKey = Long.MIN_VALUE
        pinnedTextures.clear()
        lightArena.clear()
        dynamicEmitters.clear()
    }

    fun invalidateAll() {
        for (section in sections.values) {
            section.placed = false
            dirtyStaticSections.add(section.key)
        }
        settledEmpty.clear()
        settledEntityHashes.clear()
        pendingEntityRecheck.clear()
        pendingMapIds.clear()
        val beIter = sectionBlockEntities.long2ObjectEntrySet().fastIterator()
        while (beIter.hasNext()) {
            val entry = beIter.next()
            val sectionKey = entry.longKey
            val settled = settledBySection[sectionKey]
            val posIter = entry.value.longIterator()
            while (posIter.hasNext()) {
                val posLong = posIter.nextLong()
                if (settled?.contains(posLong) != true) addActive(posLong, sectionKey)
            }
        }
        for (obj in active.values) obj.reset()
        compositeWaits.clear()
        dynamicTail.hasHash = false
        viewerTail.hasHash = false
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
        if (dynamicTail.textureIndices.any { it in closedIndices }) {
            for (obj in active.values) obj.reset()
            dynamicTail.hasHash = false
        }
        if (viewerTail.textureIndices.any { it in closedIndices }) viewerTail.hasHash = false
    }

    private var hasParticles = false
    private val scratchPos = BlockPos.MutableBlockPos()
    private val activeBeKeys = LongArrayList()
    private val activeEntityKeys = LongArrayList()

    fun drainClosedTextures(): IntArray = closedTextures.also { closedTextures = StaticFeatureSection.EMPTY_INTS }

    fun prepare(
        capture: FeatureCapture?,
        camera: Vec3,
        terrainSections: TerrainSections,
        hasDynamicBlas: Boolean,
        hasViewerBlas: Boolean,
    ): Boolean {
        reachabilityCache.clear()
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
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.BLOCK_ENTITY_CAPTURE).use {
            if (!seededColumns) { seededColumns = true; seedLoadedColumns(current, camera) }
            refreshDirtyColumns(current, capture, terrainSections)
            pollCompositeWaits(capture)
            wakeProximityBlockEntities(camera)
            syncGlobalBlockEntities(current)
        }
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ENTITY_CAPTURE).use {
            syncWorldEntities(current, camera, terrainSections)
        }
        hasParticles = Minecraft.getInstance().gameRenderer.gameRenderState().levelRenderState
            .particlesRenderState.particles.isNotEmpty()
        return removed.isNotEmpty() || dirtyStaticSections.isNotEmpty() || pendingEntityRecheck.isNotEmpty() ||
            active.isNotEmpty() || hasParticles || hasDynamicBlas || activeViewer() != null || hasViewerBlas
    }

    fun collectFrame(capture: FeatureCapture, origin: Long, terrainSections: TerrainSections, blases: FeatureBlases) {
        val current = level ?: return
        textureSize = capture::textureSize
        val chunkSource = current.chunkSource
        val gameTime = current.gameTime
        val nee = LuminaConfig.neeAt

        if (pendingEntityRecheck.isNotEmpty()) LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ENTITY_CAPTURE).use {
            recheckWokenEntities(current, capture, gameTime)
        }
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.BLOCK_ENTITY_CAPTURE).use {
            rebuildDirtyStaticSections(current, capture, chunkSource, nee, scratchPos, blases)
        }
        collectActive(current, capture, chunkSource, origin, gameTime, nee, terrainSections, scratchPos, blases)
        collectViewer(current, capture, origin, nee, blases)
        retireTextures(capture.retireUnusedComposites(pinnedTextures::containsKey))
    }

    private fun recheckWokenEntities(current: ClientLevel, capture: FeatureCapture, gameTime: Long) {
        val deltaTracker = Minecraft.getInstance().deltaTracker
        val tickRates = current.tickRateManager()
        val ids = pendingEntityRecheck.toIntArray()
        pendingEntityRecheck.clear()
        staticStream.clear()
        capture.beginWorld(staticStream)
        try {
            for (id in ids) {
                val key = entityOwnerKey(id)
                if (active.containsKey(key)) continue
                val entity = current.getEntity(id)
                if (settledEmpty.contains(key)) {
                    if (entity == null || entity.isRemoved) { settledEmpty.remove(key); continue }
                    val partial = deltaTracker.getGameTimeDeltaPartialTick(!tickRates.isEntityFrozen(entity))
                    capture.takeCompositeMisses()
                    capture.captureEntity(entity, partial, entity.blockX, entity.blockY, entity.blockZ)
                    val misses = capture.takeCompositeMisses()
                    val hash = hashSlice(staticStream)
                    staticStream.clear()
                    if (hash == 0L && misses.isEmpty()) continue
                    settledEmpty.remove(key)
                    val state = addActive(key, entitySectionKey(entity))
                    recordCompositeMisses(key, state, misses)
                    dynamicTail.hasHash = false
                    continue
                }
                val settledSec = settledEntitySection.get(id)
                if (settledSec == Long.MIN_VALUE) continue
                if (entity == null || entity.isRemoved) {
                    evictSettledEntity(id, settledSec, gameTime, wakeIntoActive = false)
                    continue
                }
                val partial = deltaTracker.getGameTimeDeltaPartialTick(!tickRates.isEntityFrozen(entity))
                capture.takeCompositeMisses()
                capture.captureEntity(
                    entity, partial,
                    SectionPos.sectionToBlockCoord(SectionPos.x(settledSec)),
                    SectionPos.sectionToBlockCoord(SectionPos.y(settledSec)),
                    SectionPos.sectionToBlockCoord(SectionPos.z(settledSec)),
                )
                val misses = capture.takeCompositeMisses()
                val hash = hashSlice(staticStream)
                staticStream.clear()
                if (misses.isEmpty() && settledEntityHashes.containsKey(id) && hash == settledEntityHashes.get(id)) continue
                evictSettledEntity(id, settledSec, gameTime, wakeIntoActive = true, nextSectionKey = entitySectionKey(entity))
                    ?.let { recordCompositeMisses(key, it, misses) }
            }
        } finally {
            capture.endWorld()
            staticStream.clear()
        }
    }

    private fun rebuildDirtyStaticSections(
        current: ClientLevel,
        capture: FeatureCapture,
        chunkSource: ClientChunkCache,
        nee: Boolean,
        scratchPos: BlockPos.MutableBlockPos,
        blases: FeatureBlases,
    ) {
        if (dirtyStaticSections.isEmpty()) return
        val deltaTracker = Minecraft.getInstance().deltaTracker
        val tickRates = current.tickRateManager()
        for (sectionKey in dirtyStaticSections.toLongArray()) {
            dirtyStaticSections.remove(sectionKey)
            val settled = settledBySection[sectionKey]
            if (settled == null || settled.isEmpty()) {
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
                val iter = settled.longIterator()
                while (iter.hasNext()) {
                    val key = iter.nextLong()
                    if (isEntityKey(key)) {
                        val id = entityId(key)
                        val entity = current.getEntity(id)
                        if (entity == null || entity.isRemoved) {
                            iter.remove()
                            forgetEntityMetadata(id)
                            continue
                        }
                        staticStream.beginSlice()
                        val partial = deltaTracker.getGameTimeDeltaPartialTick(!tickRates.isEntityFrozen(entity))
                        capture.captureEntity(entity, partial, originX, originY, originZ)
                        settledEntityHashes.put(id, hashSlice(staticStream))
                    } else {
                        if (chunk == null) { iter.remove(); continue }
                        val bx = BlockPos.getX(key); val by = BlockPos.getY(key); val bz = BlockPos.getZ(key)
                        val be = chunk.getBlockEntity(scratchPos.set(bx, by, bz))
                        if (be == null || be.isRemoved) {
                            iter.remove()
                            removeBlockEntityFromIndex(ChunkPos.pack(sx, sz), sectionKey, key)
                            continue
                        }
                        capture.captureBlockEntity(be, bx - originX, by - originY, bz - originZ)
                    }
                }
                if (settled.isEmpty()) settledBySection.remove(sectionKey)
            } finally {
                capture.endWorld()
            }
            val misses = capture.takeCompositeMisses()
            if (misses.isNotEmpty()) {
                val iter = settled.longIterator()
                while (iter.hasNext()) {
                    val key = iter.nextLong()
                    for (miss in misses) compositeWaits.getOrPut(miss, ::LongOpenHashSet).add(key)
                }
            }
            if (staticStream.triangleCount == 0) {
                sections.remove(sectionKey)?.let(::unplace)
                continue
            }
            val lights = if (nee && staticStream.hasEmission) SectionLights.collect(sectionKey, staticStream) else SectionLights.EMPTY
            val existing = sections[sectionKey]
            val section = existing ?: StaticFeatureSection(sectionKey)
            if (blases.place(section, staticStream)) {
                if (existing == null) sections.put(sectionKey, section)
                section.lightBase = lightArena.replace(sectionKey, lights)
                section.placed = true
                setSectionTextures(section, textureArray(staticStream))
            } else {
                dirtyStaticSections.add(sectionKey)
            }
        }
    }

    private fun collectActive(
        current: ClientLevel,
        capture: FeatureCapture,
        chunkSource: ClientChunkCache,
        origin: Long,
        gameTime: Long,
        nee: Boolean,
        terrainSections: TerrainSections,
        scratchPos: BlockPos.MutableBlockPos,
        blases: FeatureBlases,
    ) {
        val stream = dynamicTail.stream
        stream.clear()
        val originX = SectionPos.sectionToBlockCoord(SectionPos.x(origin))
        val originY = SectionPos.sectionToBlockCoord(SectionPos.y(origin))
        val originZ = SectionPos.sectionToBlockCoord(SectionPos.z(origin))
        var dynamicHash = mix(HASH_SEED, origin)
        if (active.isNotEmpty() || hasParticles) {
            val deltaTracker = Minecraft.getInstance().deltaTracker
            val tickRates = current.tickRateManager()
            val floatingMode = LuminaConfig.floatingTextMode
            activeBeKeys.clear()
            activeEntityKeys.clear()
            val keyIt = active.keys.longIterator()
            while (keyIt.hasNext()) {
                val key = keyIt.nextLong()
                if (isEntityKey(key)) activeEntityKeys.add(key) else activeBeKeys.add(key)
            }
            capture.beginWorld(stream)
            try {
                if (!activeBeKeys.isEmpty) {
                    LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.BLOCK_ENTITY_CAPTURE).use {
                        for (i in 0..<activeBeKeys.size) {
                            dynamicHash = captureActiveBlockEntity(
                                activeBeKeys.getLong(i), capture, chunkSource, originX, originY, originZ,
                                gameTime, nee, terrainSections, scratchPos, stream, dynamicHash,
                            )
                        }
                    }
                }
                if (!activeEntityKeys.isEmpty) {
                    LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ENTITY_CAPTURE).use {
                        for (i in 0..<activeEntityKeys.size) {
                            dynamicHash = captureActiveEntity(
                                activeEntityKeys.getLong(i), current, capture, deltaTracker, tickRates, floatingMode,
                                originX, originY, originZ, gameTime, nee, stream, dynamicHash,
                            )
                        }
                    }
                }
                if (hasParticles) LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.PARTICLE_CAPTURE).use {
                    stream.beginSlice()
                    capture.captureParticles(originX, originY, originZ)
                    if (nee && stream.sliceEmitted) {
                        dynamicEmitters.updateParticles(stream.nonOpaque, originX, originY, originZ)
                    } else {
                        dynamicEmitters.clearParticles()
                    }
                    if (stream.nonOpaque.particleCount > 0) dynamicHash = hashParticles(stream.nonOpaque, dynamicHash)
                } else {
                    dynamicEmitters.clearParticles()
                }
            } finally {
                capture.endWorld()
            }
        } else {
            dynamicEmitters.clearParticles()
        }
        publishTail(dynamicTail, dynamicHash, blases.dynamicSlot != null, blases::placeDynamic, blases::clearDynamic)
    }

    private fun captureActiveBlockEntity(
        posLong: Long,
        capture: FeatureCapture,
        chunkSource: ClientChunkCache,
        originX: Int, originY: Int, originZ: Int,
        gameTime: Long,
        nee: Boolean,
        terrainSections: TerrainSections,
        scratchPos: BlockPos.MutableBlockPos,
        stream: DirectFeatureStream,
        dynamicHash: Long,
    ): Long {
        val state = active[posLong] ?: return dynamicHash
        val bx = BlockPos.getX(posLong); val by = BlockPos.getY(posLong); val bz = BlockPos.getZ(posLong)
        val sx = SectionPos.blockToSectionCoord(bx); val sz = SectionPos.blockToSectionCoord(bz)
        val chunk = chunkSource.getChunk(sx, sz, false)
        val be = if (chunk != null && chunk !is EmptyLevelChunk) chunk.getBlockEntity(scratchPos.set(bx, by, bz)) else null
        if (be == null || be.isRemoved) {
            active.remove(posLong)
            dynamicEmitters.remove(posLong)
            removeBlockEntityFromIndex(ChunkPos.pack(sx, sz), state.sectionKey, posLong)
            return dynamicHash
        }
        if (be !is BeaconBeamOwner && !isReachable(state.sectionKey, terrainSections)) {
            active.remove(posLong)
            dynamicEmitters.remove(posLong)
            return dynamicHash
        }
        stream.beginSlice()
        capture.takeCompositeMisses()
        capture.captureBlockEntity(be, bx - originX, by - originY, bz - originZ)
        val misses = capture.takeCompositeMisses()
        recordCompositeMisses(posLong, state, misses)
        val hash = hashSlice(stream)
        updateSliceEmitters(posLong, stream, originX, originY, originZ, bx, by, bz, hash, nee)
        val animRange = capture.blockEntityAnimationDistance(be)
        val tooFar = animRange != Int.MAX_VALUE && lastPlayerX != Int.MIN_VALUE &&
            distSq(bx - lastPlayerX, by - lastPlayerY, bz - lastPlayerZ) > animRange * animRange
        val freezeDistant = tooFar && hash != 0L && misses.isEmpty() && !state.pendingComposite &&
            state.lastHash != 0L && hash != state.lastHash
        if (freezeDistant || state.observe(hash, gameTime, misses.isNotEmpty(), settledCountIn(state.sectionKey))) {
            settleActive(posLong, state.sectionKey, hash)
            if (freezeDistant) proximityRange.put(posLong, animRange)
        }
        return mix(mix(dynamicHash, posLong), hash)
    }

    private fun captureActiveEntity(
        key: Long,
        current: ClientLevel,
        capture: FeatureCapture,
        deltaTracker: net.minecraft.client.DeltaTracker,
        tickRates: net.minecraft.world.TickRateManager,
        floatingMode: FloatingTextMode,
        originX: Int, originY: Int, originZ: Int,
        gameTime: Long,
        nee: Boolean,
        stream: DirectFeatureStream,
        dynamicHash: Long,
    ): Long {
        val state = active[key] ?: return dynamicHash
        val id = entityId(key)
        val entity = current.getEntity(id)
        if (entity == null || entity.isRemoved) {
            active.remove(key)
            dynamicEmitters.remove(key)
            return dynamicHash
        }
        val moving = isEntityMoving(entity, floatingMode)
        val partial = deltaTracker.getGameTimeDeltaPartialTick(!tickRates.isEntityFrozen(entity))
        stream.beginSlice()
        capture.takeCompositeMisses()
        capture.captureEntity(entity, partial, originX, originY, originZ)
        val misses = capture.takeCompositeMisses()
        recordCompositeMisses(key, state, misses)
        val hash = hashSlice(stream)
        updateSliceEmitters(
            key, stream, originX, originY, originZ,
            Mth.floor(entity.x), Mth.floor(entity.y), Mth.floor(entity.z), hash, nee,
        )
        val settledCount = if (hash == 0L) 0 else settledCountIn(state.sectionKey)
        val floor = if (hash == 0L) MIN_SETTLE_TICKS else entitySettleFloor.get(id)
        if (state.observe(hash, gameTime, misses.isNotEmpty() || (moving && hash != 0L), settledCount, floor)) {
            settleActive(key, state.sectionKey, hash)
            if (hash != 0L) {
                settledEntitySection.put(id, state.sectionKey)
                settledEntityTick.put(id, gameTime)
            }
        }
        return if (hash != 0L) mix(mix(dynamicHash, key), hash) else dynamicHash
    }

    private fun collectViewer(
        current: ClientLevel,
        capture: FeatureCapture,
        origin: Long,
        nee: Boolean,
        blases: FeatureBlases,
    ) {
        val viewer = activeViewer()
        if (viewer == null || viewer.isRemoved) {
            if (viewerOwnerKey != Long.MIN_VALUE) {
                dynamicEmitters.remove(viewerOwnerKey)
                viewerOwnerKey = Long.MIN_VALUE
            }
            publishTail(viewerTail, 0L, blases.viewerSlot != null, blases::placeViewer, blases::clearViewer, forceClear = true)
            return
        }
        val ownerKey = entityOwnerKey(viewer.id)
        if (viewerOwnerKey != Long.MIN_VALUE && viewerOwnerKey != ownerKey) dynamicEmitters.remove(viewerOwnerKey)
        viewerOwnerKey = ownerKey
        val originX = SectionPos.sectionToBlockCoord(SectionPos.x(origin))
        val originY = SectionPos.sectionToBlockCoord(SectionPos.y(origin))
        val originZ = SectionPos.sectionToBlockCoord(SectionPos.z(origin))
        val partial = Minecraft.getInstance().deltaTracker.getGameTimeDeltaPartialTick(!current.tickRateManager().isEntityFrozen(viewer))
        val stream = viewerTail.stream
        stream.clear()
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ENTITY_CAPTURE).use {
            capture.beginWorld(stream)
            try {
                capture.captureEntity(viewer, partial, originX, originY, originZ, viewer = true)
            } finally {
                capture.takeCompositeMisses()
                capture.endWorld()
            }
        }
        val sliceHash = hashSlice(stream)
        updateSliceEmitters(
            ownerKey, stream, originX, originY, originZ,
            Mth.floor(viewer.x), Mth.floor(viewer.y), Mth.floor(viewer.z), sliceHash, nee,
        )
        publishTail(
            viewerTail, mix(mix(HASH_SEED, origin), sliceHash),
            blases.viewerSlot != null, blases::placeViewer, blases::clearViewer,
        )
    }

    private inline fun publishTail(
        tail: TailStream,
        hash: Long,
        hasSlot: Boolean,
        place: (DirectFeatureStream) -> Boolean,
        clear: () -> Unit,
        forceClear: Boolean = false,
    ) {
        if (!forceClear && tail.stream.triangleCount > 0) {
            if (!tail.hasHash || hash != tail.lastHash || !hasSlot) {
                if (place(tail.stream)) {
                    setTailTextures(tail, textureArray(tail.stream))
                    tail.lastHash = hash
                    tail.hasHash = true
                }
            }
        } else {
            clear()
            setTailTextures(tail, StaticFeatureSection.EMPTY_INTS)
            tail.hasHash = false
        }
    }

    private fun updateSliceEmitters(
        ownerKey: Long,
        stream: DirectFeatureStream,
        originX: Int, originY: Int, originZ: Int,
        bx: Int, by: Int, bz: Int,
        hash: Long,
        nee: Boolean,
    ) {
        if (hash == 0L || !nee || !stream.sliceEmitted) {
            dynamicEmitters.remove(ownerKey)
        } else {
            dynamicEmitters.updateSlice(
                ownerKey, stream,
                (originX - bx).toFloat(), (originY - by).toFloat(), (originZ - bz).toFloat(),
                bx, by, bz, hash,
            )
        }
    }

    private fun recordCompositeMisses(key: Long, state: TrackedOwner, misses: List<Any>) {
        if (misses.isEmpty()) return
        state.pendingComposite = true
        for (miss in misses) compositeWaits.getOrPut(miss, ::LongOpenHashSet).add(key)
    }

    private fun settleActive(key: Long, sectionKey: Long, hash: Long) {
        active.remove(key)
        dynamicEmitters.remove(key)
        if (hash != 0L) {
            settledBySection.computeIfAbsent(sectionKey) { LongOpenHashSet() }.add(key)
            dirtyStaticSections.add(sectionKey)
        } else {
            settledEmpty.add(key)
        }
    }

    private fun syncWorldEntities(current: ClientLevel, camera: Vec3, terrainSections: TerrainSections) {
        seenEntities.clear()
        val mcCamera = Minecraft.getInstance().gameRenderer.mainCamera()
        val viewer = mcCamera.takeUnless { it.isDetached }?.entity()
        val floatingMode = LuminaConfig.floatingTextMode
        val hasMapUpdates = pendingMapIds.isNotEmpty()
        for (entity in current.entitiesForRendering()) {
            if (entity === viewer || (entity is LocalPlayer && entity !== mcCamera.entity())) continue
            if (floatingMode == FloatingTextMode.RASTERIZED && entity is Display.TextDisplay) continue
            if (!entity.shouldRender(camera.x, camera.y, camera.z)) continue
            val id = entity.id
            if (hasMapUpdates && entity is ItemFrame) {
                val mapId = entity.getFramedMapId(entity.item)
                if (mapId != null && pendingMapIds.contains(mapId.id())) onEntityWake(id)
            }
            val key = entityOwnerKey(id)
            val sectionKey = entitySectionKey(entity)
            val settledSec = settledEntitySection.get(id)
            if (settledSec != Long.MIN_VALUE) {
                seenEntities.add(id)
                if (!isEntityMoving(entity, floatingMode) && settledSec == sectionKey) continue
                evictSettledEntity(id, settledSec, current.gameTime, wakeIntoActive = true, nextSectionKey = sectionKey)
                continue
            }
            if (settledEmpty.contains(key)) {
                seenEntities.add(id)
                if (floatingMode == FloatingTextMode.RAYTRACED && entity.shouldShowName()) {
                    settledEmpty.remove(key)
                    addActive(key, sectionKey)
                    dynamicTail.hasHash = false
                }
                continue
            }
            if (!isReachable(sectionKey, terrainSections)) continue
            seenEntities.add(id)
            val existing = active[key]
            if (existing == null) active.put(key, TrackedOwner(sectionKey)) else existing.sectionKey = sectionKey
        }
        if (hasMapUpdates) pendingMapIds.clear()
        if (active.isNotEmpty()) {
            val iter = active.long2ObjectEntrySet().fastIterator()
            while (iter.hasNext()) {
                val key = iter.next().longKey
                if (!isEntityKey(key)) continue
                val id = entityId(key)
                if (!seenEntities.contains(id)) {
                    iter.remove()
                    dynamicEmitters.remove(key)
                    entitySettleFloor.remove(id)
                    pendingEntityRecheck.remove(id)
                    dynamicTail.hasHash = false
                }
            }
        }
        if (settledEntitySection.isNotEmpty()) {
            val iter = settledEntitySection.int2LongEntrySet().fastIterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                val id = entry.intKey
                if (!seenEntities.contains(id)) {
                    val sec = entry.longValue
                    iter.remove()
                    forgetEntityMetadata(id, removeSection = false)
                    removeFromSettledSection(sec, entityOwnerKey(id))
                    dirtyStaticSections.add(sec)
                }
            }
        }
        if (settledEmpty.isNotEmpty()) {
            val iter = settledEmpty.longIterator()
            while (iter.hasNext()) {
                val key = iter.nextLong()
                if (!isEntityKey(key)) continue
                val id = entityId(key)
                if (!seenEntities.contains(id)) {
                    iter.remove()
                    pendingEntityRecheck.remove(id)
                }
            }
        }
    }

    private fun evictSettledEntity(
        id: Int,
        settledSec: Long,
        gameTime: Long,
        wakeIntoActive: Boolean,
        nextSectionKey: Long = settledSec,
    ): TrackedOwner? {
        val settledAt = settledEntityTick.remove(id)
        settledEntitySection.remove(id)
        settledEntityHashes.remove(id)
        pendingEntityRecheck.remove(id)
        val key = entityOwnerKey(id)
        removeFromSettledSection(settledSec, key)
        dirtyStaticSections.add(settledSec)
        if (!wakeIntoActive) {
            entitySettleFloor.remove(id)
            return null
        }
        val floor = entitySettleFloor.get(id)
        if (gameTime - settledAt < floor * 4L) {
            entitySettleFloor.put(id, minOf(floor * 2, MAX_ENTITY_SETTLE_TICKS))
        } else {
            entitySettleFloor.remove(id)
        }
        dynamicTail.hasHash = false
        return addActive(key, nextSectionKey)
    }

    private fun forgetEntityMetadata(id: Int, removeSection: Boolean = true) {
        if (removeSection) settledEntitySection.remove(id)
        settledEntityHashes.remove(id)
        settledEntityTick.remove(id)
        entitySettleFloor.remove(id)
        pendingEntityRecheck.remove(id)
    }

    private fun removeFromSettledSection(sectionKey: Long, key: Long): Boolean {
        val settled = settledBySection[sectionKey] ?: return false
        if (!settled.remove(key)) return false
        if (settled.isEmpty()) settledBySection.remove(sectionKey)
        return true
    }

    private fun isReachable(sectionKey: Long, terrainSections: TerrainSections): Boolean {
        if (!terrainSections.hasLoadedColumns) return true
        val cached = reachabilityCache.get(sectionKey)
        if (cached != 0.toByte()) return cached == 1.toByte()
        val reachable = terrainSections.isSectionReachable(sectionKey)
        reachabilityCache.put(sectionKey, if (reachable) 1.toByte() else 2.toByte())
        return reachable
    }

    private fun settledCountIn(sectionKey: Long): Int = settledBySection[sectionKey]?.size ?: 0

    private fun activeViewer(): Entity? {
        if (LuminaConfig.selfMode == SelfMode.HIDDEN) return null
        val mcCamera = Minecraft.getInstance().gameRenderer.mainCamera()
        return mcCamera.takeUnless { it.isDetached }?.entity()
    }

    private fun textureArray(stream: DirectFeatureStream): IntArray =
        if (stream.textureIndices.isEmpty()) StaticFeatureSection.EMPTY_INTS else stream.textureIndices.toIntArray()

    private fun setSectionTextures(section: StaticFeatureSection, indices: IntArray) {
        updatePinnedTextures(section.textureIndices, indices)
        section.textureIndices = indices
    }

    private fun setTailTextures(tail: TailStream, indices: IntArray) {
        updatePinnedTextures(tail.textureIndices, indices)
        tail.textureIndices = indices
    }

    private fun updatePinnedTextures(old: IntArray, next: IntArray) {
        for (index in old) if (pinnedTextures.addTo(index, -1) == 1) pinnedTextures.remove(index)
        for (index in next) pinnedTextures.addTo(index, 1)
    }

    private fun unplace(section: StaticFeatureSection) {
        lightArena.replace(section.key, SectionLights.EMPTY)
        section.lightBase = 0
        section.placed = false
        if (section.textureIndices.isNotEmpty()) setSectionTextures(section, StaticFeatureSection.EMPTY_INTS)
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

    private fun refreshDirtyColumns(current: ClientLevel, capture: FeatureCapture, terrainSections: TerrainSections) {
        if (dirtyColumns.isEmpty()) return
        val iter = dirtyColumns.longIterator()
        while (iter.hasNext()) {
            val col = iter.nextLong()
            val chunk = current.chunkSource.getChunk(ChunkPos.getX(col), ChunkPos.getZ(col), false)
            if (chunk == null || chunk is EmptyLevelChunk || chunk.blockEntities.isEmpty()) { dropColumn(col); continue }
            val bySection = Long2ObjectOpenHashMap<LongOpenHashSet>()
            val beacons = LongOpenHashSet()
            for (be in chunk.blockEntities.values) {
                if (be.isRemoved || !capture.hasBlockEntityRenderer(be)) continue
                val posLong = be.blockPos.asLong()
                val sectionKey = SectionPos.asLong(be.blockPos)
                bySection.computeIfAbsent(sectionKey) { LongOpenHashSet() }.add(posLong)
                if (be is BeaconBeamOwner) beacons.add(posLong)
                if (isSpawner(be)) proximityRange.put(posLong, SPAWNER_ACTIVATION_RANGE)
            }
            columnSections[col]?.let { oldSections ->
                val prev = oldSections.longIterator()
                while (prev.hasNext()) {
                    val oldKey = prev.nextLong()
                    if (!bySection.containsKey(oldKey)) { prev.remove(); dropSection(oldKey) }
                }
                if (oldSections.isEmpty()) columnSections.remove(col)
            }
            val nextColSections = columnSections.computeIfAbsent(col) { LongOpenHashSet() }
            val entries = bySection.long2ObjectEntrySet().fastIterator()
            while (entries.hasNext()) {
                val entry = entries.next()
                val sectionKey = entry.longKey
                val nextPositions = entry.value
                val prevPositions = sectionBlockEntities.put(sectionKey, nextPositions)
                nextColSections.add(sectionKey)
                if (prevPositions != null) {
                    val removedIter = prevPositions.longIterator()
                    while (removedIter.hasNext()) {
                        val oldPos = removedIter.nextLong()
                        if (!nextPositions.contains(oldPos)) {
                            active.remove(oldPos)
                            settledEmpty.remove(oldPos)
                            proximityRange.remove(oldPos)
                            dynamicEmitters.remove(oldPos)
                            if (removeFromSettledSection(sectionKey, oldPos)) dirtyStaticSections.add(sectionKey)
                        }
                    }
                }
                val sectionReachable = isReachable(sectionKey, terrainSections)
                val addIter = nextPositions.longIterator()
                while (addIter.hasNext()) {
                    val posLong = addIter.nextLong()
                    if (prevPositions?.contains(posLong) != true && (sectionReachable || beacons.contains(posLong))) {
                        addActive(posLong, sectionKey)
                    }
                }
            }
        }
        dirtyColumns.clear()
    }

    private fun syncGlobalBlockEntities(current: ClientLevel) {
        if (current.globallyRenderedBlockEntities.isEmpty()) return
        val globals = current.globallyRenderedBlockEntities.iterator()
        while (globals.hasNext()) {
            val be = globals.next()
            if (be.isRemoved) globals.remove()
            else if (be is BeaconBeamOwner) {
                val posLong = be.blockPos.asLong()
                val sectionKey = SectionPos.asLong(be.blockPos)
                sectionBlockEntities.computeIfAbsent(sectionKey) { LongOpenHashSet() }.add(posLong)
                columnSections.computeIfAbsent(ChunkPos.pack(be.blockPos)) { LongOpenHashSet() }.add(sectionKey)
                if (settledBySection[sectionKey]?.contains(posLong) != true && !active.containsKey(posLong)) {
                    addActive(posLong, sectionKey)
                }
            }
        }
    }

    private fun wakeProximityBlockEntities(camera: Vec3) {
        val px = Mth.floor(camera.x); val py = Mth.floor(camera.y); val pz = Mth.floor(camera.z)
        if (px == lastPlayerX && py == lastPlayerY && pz == lastPlayerZ) return
        val hadLast = lastPlayerX != Int.MIN_VALUE
        lastPlayerX = px; lastPlayerY = py; lastPlayerZ = pz
        if (!hadLast || proximityRange.isEmpty()) return
        val iter = proximityRange.long2IntEntrySet().fastIterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            val posLong = entry.longKey
            val range = entry.intValue
            val dx = BlockPos.getX(posLong) - px; val dy = BlockPos.getY(posLong) - py; val dz = BlockPos.getZ(posLong) - pz
            if (distSq(dx, dy, dz) <= range * range) {
                val sectionKey = blockSectionKey(posLong)
                if (removeFromSettledSection(sectionKey, posLong)) {
                    dirtyStaticSections.add(sectionKey)
                    addActive(posLong, sectionKey)
                }
            }
        }
    }

    private fun pollCompositeWaits(capture: FeatureCapture) {
        if (compositeWaits.isEmpty()) return
        val waits = compositeWaits.entries.iterator()
        while (waits.hasNext()) {
            val (key, waiting) = waits.next()
            if (!capture.isCompositeReady(key)) continue
            val iter = waiting.longIterator()
            while (iter.hasNext()) {
                val ownerKey = iter.nextLong()
                val activeObj = active[ownerKey]
                if (activeObj != null) {
                    activeObj.pendingComposite = false
                    activeObj.reset()
                } else if (isEntityKey(ownerKey)) {
                    onEntityWake(entityId(ownerKey))
                } else {
                    wakeBlockEntity(ownerKey)
                }
            }
            waits.remove()
        }
    }

    private fun wakeBlockEntity(posLong: Long): Boolean {
        val sectionKey = blockSectionKey(posLong)
        if (sectionBlockEntities[sectionKey]?.contains(posLong) != true) return false
        settledEmpty.remove(posLong)
        if (removeFromSettledSection(sectionKey, posLong)) dirtyStaticSections.add(sectionKey)
        addActive(posLong, sectionKey)
        return true
    }

    private fun addActive(key: Long, sectionKey: Long): TrackedOwner =
        active[key]?.also { it.sectionKey = sectionKey; it.reset() } ?: TrackedOwner(sectionKey).also { active.put(key, it) }

    private fun removeBlockEntityFromIndex(col: Long, sectionKey: Long, posLong: Long) {
        settledEmpty.remove(posLong)
        proximityRange.remove(posLong)
        sectionBlockEntities[sectionKey]?.let {
            it.remove(posLong)
            if (it.isEmpty()) {
                sectionBlockEntities.remove(sectionKey)
                columnSections[col]?.let { secs -> secs.remove(sectionKey); if (secs.isEmpty()) columnSections.remove(col) }
            }
        }
    }

    private fun dropSection(sectionKey: Long) {
        sectionBlockEntities.remove(sectionKey)?.let { all ->
            val iter = all.longIterator()
            while (iter.hasNext()) {
                val posLong = iter.nextLong()
                active.remove(posLong)
                settledEmpty.remove(posLong)
                proximityRange.remove(posLong)
                dynamicEmitters.remove(posLong)
                removeFromSettledSection(sectionKey, posLong)
            }
        }
        if (settledBySection[sectionKey]?.isNotEmpty() == true) {
            dirtyStaticSections.add(sectionKey)
        } else {
            dirtyStaticSections.remove(sectionKey)
            sections.remove(sectionKey)?.let(::unplace)
        }
    }

    private fun dropColumn(col: Long) {
        val inCol = columnSections.remove(col) ?: return
        val iter = inCol.longIterator()
        while (iter.hasNext()) dropSection(iter.nextLong())
    }

    private companion object {
        val EMPTY_LONGS = LongArray(0)
        fun entityOwnerKey(id: Int): Long = (id.toLong() shl 12) or ENTITY_KEY_TAG
        fun isEntityKey(key: Long): Boolean = (key and ENTITY_KEY_MASK) == ENTITY_KEY_TAG
        fun entityId(key: Long): Int = (key ushr 12).toInt()
        fun blockSectionKey(posLong: Long): Long = SectionPos.asLong(
            SectionPos.blockToSectionCoord(BlockPos.getX(posLong)),
            SectionPos.blockToSectionCoord(BlockPos.getY(posLong)),
            SectionPos.blockToSectionCoord(BlockPos.getZ(posLong)),
        )
        fun entitySectionKey(entity: Entity): Long = SectionPos.asLong(
            SectionPos.blockToSectionCoord(entity.blockX),
            SectionPos.blockToSectionCoord(entity.blockY),
            SectionPos.blockToSectionCoord(entity.blockZ),
        )
        fun isSpawner(be: BlockEntity): Boolean = be is SpawnerBlockEntity || be is TrialSpawnerBlockEntity
        fun isTransformMoving(entity: Entity): Boolean =
            entity.x != entity.xOld || entity.y != entity.yOld || entity.z != entity.zOld ||
                entity.yRot != entity.yRotO || entity.xRot != entity.xRotO
        fun isRootVehicleMoving(entity: Entity): Boolean {
            var vehicle = entity.vehicle
            while (vehicle != null) {
                if (isTransformMoving(vehicle)) return true
                vehicle = vehicle.vehicle
            }
            return false
        }
        fun isEntityMoving(entity: Entity, floatingMode: FloatingTextMode): Boolean {
            if (isTransformMoving(entity) || entity.isOnFire || isRootVehicleMoving(entity)) return true
            if (entity is LivingEntity) {
                if (entity.yHeadRot != entity.yHeadRotO || entity.yBodyRot != entity.yBodyRotO ||
                    entity.hurtTime > 0 || entity.deathTime > 0 || entity.isSwinging ||
                    entity.walkAnimation.isMoving()
                ) return true
            }
            if (entity is Display && entity.billboardConstraints != Display.BillboardConstraints.FIXED) return true
            if (floatingMode == FloatingTextMode.RAYTRACED && (entity.shouldShowName() || entity.hasCustomName())) return true
            return false
        }
        fun distSq(dx: Int, dy: Int, dz: Int): Int = dx * dx + dy * dy + dz * dz
        fun mix(h: Long, v: Long): Long = ((h xor v) * MIX).let { it xor (it ushr 31) }

        fun hashParticles(b: DirectMaterialBucket, seed: Long): Long {
            var h = mix(seed, b.particleCount.toLong())
            val words = b.particleWords
            for (i in 0 until b.particleCount * DirectMaterialBucket.PARTICLE_WORDS) h = mix(h, words[i].toLong())
            return h
        }

        fun hashSlice(stream: DirectFeatureStream): Long {
            if (stream.opaque.sliceEmpty && stream.nonOpaque.sliceEmpty) return 0L
            val h = hashBucketSlice(stream.nonOpaque, hashBucketSlice(stream.opaque, HASH_SEED))
            return if (h == 0L) 1L else h
        }

        fun hashBucketSlice(b: DirectMaterialBucket, seed: Long): Long {
            val q0 = b.sliceQuadStart; val t0 = b.sliceTailStart; val p0 = b.slicePosedStart
            val qCount = b.quadCount - q0; val tCount = b.tailCount - t0; val pCount = b.posedCount - p0
            var h = mix(mix(seed, (qCount.toLong() shl 32) or (tCount.toLong() and 0xFFFF_FFFFL)), pCount.toLong())
            if (b.sliceEmpty) return h
            for (i in q0 * DirectMaterialBucket.FLOATS_PER_QUAD until b.quadCount * DirectMaterialBucket.FLOATS_PER_QUAD) {
                h = mix(h, b.quadVertices[i].toRawBits().toLong())
            }
            for (i in q0 * TriangleRecord.UINTS until b.quadCount * TriangleRecord.UINTS) h = mix(h, b.quadRecords[i].toLong())
            for (i in t0 * DirectMaterialBucket.FLOATS_PER_TRIANGLE until b.tailCount * DirectMaterialBucket.FLOATS_PER_TRIANGLE) {
                h = mix(h, b.tailVertices[i].toRawBits().toLong())
            }
            for (i in t0 * TriangleRecord.UINTS until b.tailCount * TriangleRecord.UINTS) h = mix(h, b.tailRecords[i].toLong())
            for (i in p0 until b.posedCount) h = mix(h, checkNotNull(b.posedShapes[i]).id.toLong())
            for (i in p0 * DirectMaterialBucket.POSED_WORDS until b.posedCount * DirectMaterialBucket.POSED_WORDS) {
                h = mix(h, b.posedWords[i].toLong())
            }
            return h
        }
    }
}
