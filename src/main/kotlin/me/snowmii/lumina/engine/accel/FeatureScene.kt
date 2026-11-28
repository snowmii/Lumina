package me.snowmii.lumina.engine.accel

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongArrayList
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.engine.geometry.DirectFeatureMesh
import me.snowmii.lumina.engine.geometry.DirectFeatureStream
import me.snowmii.lumina.engine.geometry.FeatureCapture
import me.snowmii.lumina.engine.geometry.capturesEntityGeometry
import net.minecraft.client.entity.ClientAvatarEntity
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.decoration.ItemFrame
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.chunk.EmptyLevelChunk
import net.minecraft.world.level.saveddata.maps.MapId

/**
 * Tracks every traced block entity and entity as either Live (captured every frame into one shared BLAS) or
 * Fixed (kept in a per-section BLAS until an event wakes it). An owner becomes Fixed once a capture in a later
 * game tick reproduces the same mesh; captures that depend on the camera or on another entity never settle.
 */
internal class FeatureScene {
    private abstract class Owner {
        var mesh: DirectFeatureMesh? = null
        var x = 0
        var y = 0
        var z = 0
        var live = true
        var stableTick = UNSEEN
        val section: Long get() = SectionPos.asLong(SectionPos.blockToSectionCoord(x),
            SectionPos.blockToSectionCoord(y), SectionPos.blockToSectionCoord(z))

        fun moveTo(section: Long) {
            x = SectionPos.sectionToBlockCoord(SectionPos.x(section))
            y = SectionPos.sectionToBlockCoord(SectionPos.y(section))
            z = SectionPos.sectionToBlockCoord(SectionPos.z(section))
        }
    }

    private class BlockOwner(val entity: BlockEntity) : Owner() {
        var ticks = false
        var checkedTick = Long.MIN_VALUE
    }

    private class EntityOwner(val entity: Entity) : Owner() {
        var seenFrame = 0L
        private var sourceX = 0.0
        private var sourceY = 0.0
        private var sourceZ = 0.0
        private var xRot = 0f
        private var yRot = 0f
        private var yHeadRot = 0f
        private var yBodyRot = 0f
        private var skin: Any? = null

        fun rememberPose() {
            sourceX = entity.x
            sourceY = entity.y
            sourceZ = entity.z
            xRot = entity.xRot
            yRot = entity.yRot
            yHeadRot = (entity as? LivingEntity)?.yHeadRot ?: 0f
            yBodyRot = (entity as? LivingEntity)?.yBodyRot ?: 0f
            skin = (entity as? ClientAvatarEntity)?.skin
        }

        fun poseChanged(): Boolean = sourceX != entity.x || sourceY != entity.y || sourceZ != entity.z ||
            xRot != entity.xRot || yRot != entity.yRot ||
            yHeadRot != ((entity as? LivingEntity)?.yHeadRot ?: 0f) ||
            yBodyRot != ((entity as? LivingEntity)?.yBodyRot ?: 0f) ||
            skin !== (entity as? ClientAvatarEntity)?.skin
    }

    private class FixedGroup(var revision: Long) {
        val owners = LinkedHashSet<Owner>()
    }

    private val blockColumns = Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockOwner>>()
    private val entities = Int2ObjectOpenHashMap<EntityOwner>()
    private val fixed = Long2ObjectOpenHashMap<FixedGroup>()
    private val liveOwners = ArrayList<Owner>()
    private val liveMeshes = ArrayList<DirectFeatureMesh>()
    private val previousLiveMeshes = ArrayList<DirectFeatureMesh>()
    private val liveSections = LongArrayList()
    private val previousLiveSections = LongArrayList()
    private var stream = DirectFeatureStream()
    private var nextStream = DirectFeatureStream()
    private var viewer: EntityOwner? = null
    private var viewerMesh: DirectFeatureMesh? = null
    private var level: ClientLevel? = null
    private var frame = 0L
    private var revisionCounter = 0L

    var fixedRevision = 0L
        private set
    var liveRevision = 0L
        private set
    var viewerRevision = 0L
        private set
    val fixedOwnerCount: Int get() = fixed.values.sumOf { it.owners.size }
    val liveOwnerCount: Int get() = liveOwners.size
    val fixedSectionCount: Int get() = fixed.size
    val isEmpty: Boolean get() = fixed.isEmpty() && liveOwners.isEmpty() && stream.triangleCount == 0 && viewerMesh == null

    fun onLevelChange(newLevel: ClientLevel?) {
        invalidateMeshes()
        blockColumns.clear()
        entities.clear()
        level = newLevel
    }

    fun loadColumn(from: ClientLevel, x: Int, z: Int) {
        if (from !== level) return
        val chunk = from.chunkSource.getChunk(x, z, false) ?: return
        if (chunk is EmptyLevelChunk) return
        val column = ChunkPos.pack(x, z)
        val current = chunk.blockEntities
        blockColumns[column]?.let { tracked ->
            val owners = tracked.values.iterator()
            while (owners.hasNext()) {
                val owner = owners.next()
                if (current[owner.entity.blockPos] === owner.entity) continue
                forget(owner)
                owners.remove()
            }
        }
        if (current.isEmpty()) blockColumns.remove(column)
        for (entity in current.values) register(entity)
    }

    fun unloadColumn(from: ClientLevel, x: Int, z: Int) {
        if (from === level) removeColumn(ChunkPos.pack(x, z))
    }

    fun dropUnloadedColumns(from: ClientLevel) {
        if (from !== level) return
        val columns = blockColumns.long2ObjectEntrySet().fastIterator()
        while (columns.hasNext()) {
            val entry = columns.next()
            if (from.chunkSource.hasChunk(ChunkPos.getX(entry.longKey), ChunkPos.getZ(entry.longKey))) continue
            for (owner in entry.value.values) forget(owner)
            columns.remove()
        }
    }

    private fun removeColumn(column: Long) {
        val tracked = blockColumns.remove(column) ?: return
        for (owner in tracked.values) forget(owner)
    }

    fun registerBlockEntity(entity: BlockEntity) {
        val current = level ?: return
        if (entity.level !== current) return
        val pos = entity.blockPos
        val chunk = current.chunkSource.getChunk(sectionCoord(pos.x), sectionCoord(pos.z), false) ?: return
        if (chunk.blockEntities[pos] === entity) register(entity)
    }

    private fun register(entity: BlockEntity): BlockOwner {
        val pos = entity.blockPos
        val owners = blockColumns.getOrPut(columnAt(pos)) { Long2ObjectOpenHashMap() }
        val previous = owners[pos.asLong()]
        if (previous?.entity === entity) return previous
        if (previous != null) forget(previous)
        return BlockOwner(entity).also { owners.put(pos.asLong(), it) }
    }

    fun removeBlockEntity(pos: BlockPos) {
        val column = columnAt(pos)
        val owners = blockColumns[column] ?: return
        owners.remove(pos.asLong())?.let(::forget)
        if (owners.isEmpty()) blockColumns.remove(column)
    }

    fun markBlockEntityDirty(entity: BlockEntity) {
        val owner = blockOwnerAt(entity.blockPos) ?: return
        if (owner.entity === entity) wake(owner)
    }

    fun markBlockChanged(from: ClientLevel, pos: BlockPos) {
        if (from === level) blockOwnerAt(pos)?.let(::wake)
    }

    private fun blockOwnerAt(pos: BlockPos): BlockOwner? = blockColumns[columnAt(pos)]?.get(pos.asLong())

    fun markEntityDirty(entityId: Int) {
        entities[entityId]?.let(::wake)
    }

    fun markMapFramesDirty(mapId: MapId) {
        for (owner in entities.values) {
            val frame = owner.entity as? ItemFrame ?: continue
            if (frame.getFramedMapId(frame.item) == mapId) wake(owner)
        }
    }

    fun wakeAll() {
        for (column in blockColumns.values) for (owner in column.values) wake(owner)
        for (owner in entities.values) wake(owner)
    }

    fun invalidateMeshes() {
        for (column in blockColumns.values) for (owner in column.values) forget(owner)
        for (owner in entities.values) forget(owner)
        dropViewer()
        if (stream.triangleCount != 0) liveRevision = nextRevision()
        stream.clear()
        nextStream.clear()
        publishLive()
    }

    fun invalidateTextures(closedIndices: IntArray) {
        if (closedIndices.isEmpty()) return
        for (column in blockColumns.values) for (owner in column.values) forgetIfUses(owner, closedIndices)
        for (owner in entities.values) forgetIfUses(owner, closedIndices)
        if (viewerMesh?.usesAnyTexture(closedIndices) == true) dropViewer()
        if (stream.discardTextures(closedIndices)) liveRevision = nextRevision()
        publishLive()
    }

    private fun forgetIfUses(owner: Owner, indices: IntArray) {
        if (owner.mesh?.usesAnyTexture(indices) == true) forget(owner)
    }

    fun update(capture: FeatureCapture?, origin: Long) {
        val current = level ?: return
        capture ?: return
        liveOwners.clear()
        frame++
        val gameTime = current.levelData.gameTime
        val captured = nextStream
        captured.begin(origin)
        if (blockColumns.isNotEmpty()) LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.BLOCK_ENTITY_CAPTURE).use {
            for (column in blockColumns.values) for (owner in column.values) {
                updateBlock(owner, gameTime, capture.shouldRender(owner.entity), current, { capture.volatile }) {
                    previous -> capture.capture(owner.entity, previous)
                }
            }
        }
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ENTITY_CAPTURE).use {
            captureEntities(capture, current, gameTime)
            capture.captureNameTags(captured)
        }
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.PARTICLE_CAPTURE).use {
            capture.captureParticles(captured)
        }
        if (!captured.hasSameGeometry(stream)) liveRevision = nextRevision()
        nextStream = stream
        stream = captured
        capture.retireClosedTextures()?.let(::invalidateTextures)
        publishLive()
    }

    private fun captureEntities(capture: FeatureCapture, level: ClientLevel, gameTime: Long) {
        val viewerEntity = capture.viewerEntity
        var viewed: EntityOwner? = null
        for (state in capture.entities) {
            if (!capturesEntityGeometry(state, capture.floatingTextMode)) continue
            val entity = capture.source(state) ?: continue
            if (entity.isRemoved || !isLoaded(level, entity)) continue
            val owner = entityOwner(entity)
            owner.seenFrame = frame
            val section = SectionPos.asLong(entity.blockPosition())
            if (entity === viewerEntity) {
                viewed = owner
                updateViewer(owner, section) { previous -> capture.capture(state, section, previous) }
                continue
            }
            updateEntity(owner, section, gameTime, { capture.volatile }) { previous ->
                capture.capture(state, section, previous, recycleSnapshot = owner.live)
            }
        }
        if (viewed == null) dropViewer()
        val owners = entities.values.iterator()
        while (owners.hasNext()) {
            val owner = owners.next()
            if (owner.seenFrame == frame) continue
            forget(owner)
            owners.remove()
        }
    }

    fun updateViewer(source: Entity, section: Long, capture: (DirectFeatureMesh?) -> DirectFeatureMesh?) =
        updateViewer(entityOwner(source), section, capture)

    private inline fun updateViewer(owner: EntityOwner, section: Long, capture: (DirectFeatureMesh?) -> DirectFeatureMesh?) {
        if (!owner.live || owner.mesh != null) forget(owner)
        val previous = viewerMesh.takeIf { viewer === owner }
        val mesh = capture(previous)
        if (viewer !== owner || mesh !== previous) viewerRevision = nextRevision()
        viewer = owner
        viewerMesh = mesh
        owner.moveTo(section)
    }

    private fun dropViewer() {
        if (viewer != null || viewerMesh != null) viewerRevision = nextRevision()
        viewer = null
        viewerMesh = null
    }

    fun updateBlockEntity(
        entity: BlockEntity, gameTime: Long, visible: Boolean, volatile: Boolean = false,
        capture: (DirectFeatureMesh?) -> DirectFeatureMesh?,
    ) {
        val owner = register(entity)
        liveOwners.remove(owner)
        updateBlock(owner, gameTime, visible, level, { volatile }, capture)
        publishLive()
    }

    fun updateEntity(
        source: Entity, section: Long, gameTime: Long, volatile: Boolean = false,
        capture: (DirectFeatureMesh?) -> DirectFeatureMesh?,
    ) {
        val owner = entityOwner(source)
        liveOwners.remove(owner)
        updateEntity(owner, section, gameTime, { volatile }, capture)
        publishLive()
    }

    private inline fun updateBlock(
        owner: BlockOwner, gameTime: Long, visible: Boolean, level: ClientLevel?, volatile: () -> Boolean,
        capture: (DirectFeatureMesh?) -> DirectFeatureMesh?,
    ) {
        if (!visible) {
            forget(owner)
            return
        }
        if (!owner.live) {
            if (!owner.ticks || owner.checkedTick == gameTime) return
            owner.checkedTick = gameTime
            val previous = owner.mesh
            val mesh = capture(previous)
            if (mesh === previous && !volatile()) return
            wake(owner)
            observe(owner, mesh, owner.x, owner.y, owner.z, gameTime, volatile())
            return
        }
        val pos = owner.entity.blockPos
        val mesh = capture(owner.mesh)
        observe(owner, mesh, pos.x, pos.y, pos.z, gameTime, volatile())
        if (!owner.live) {
            owner.ticks = level != null && owner.entity.blockState.getTicker(level, owner.entity.type) != null
            owner.checkedTick = gameTime
        }
    }

    private inline fun updateEntity(
        owner: EntityOwner, section: Long, gameTime: Long, volatile: () -> Boolean,
        capture: (DirectFeatureMesh?) -> DirectFeatureMesh?,
    ) {
        if (!owner.live) {
            if (!owner.poseChanged()) return
            wake(owner)
        }
        val mesh = capture(owner.mesh)
        observe(owner, mesh, blockCoord(SectionPos.x(section)), blockCoord(SectionPos.y(section)),
            blockCoord(SectionPos.z(section)), gameTime, volatile())
        if (!owner.live) owner.rememberPose()
    }

    private fun observe(owner: Owner, mesh: DirectFeatureMesh?, x: Int, y: Int, z: Int, gameTime: Long, volatile: Boolean) {
        val changed = mesh !== owner.mesh || x != owner.x || y != owner.y || z != owner.z
        owner.mesh = mesh
        owner.x = x
        owner.y = y
        owner.z = z
        if (changed || volatile || owner.stableTick == UNSEEN) owner.stableTick = gameTime
        if (gameTime > owner.stableTick) fix(owner) else if (mesh != null) liveOwners.add(owner)
    }

    private fun entityOwner(source: Entity): EntityOwner {
        val previous = entities[source.id]
        if (previous?.entity === source) return previous
        if (previous != null) forget(previous)
        return EntityOwner(source).also { entities.put(source.id, it) }
    }

    private fun fix(owner: Owner) {
        owner.live = false
        if (owner.mesh == null) return
        val section = owner.section
        val group = fixed.getOrPut(section) { FixedGroup(0L) }
        group.owners.add(owner)
        touchFixed(section, group)
    }

    private fun unfix(owner: Owner) {
        if (owner.live) return
        owner.live = true
        if (owner.mesh == null) return
        val section = owner.section
        val group = fixed[section] ?: return
        if (!group.owners.remove(owner)) return
        if (group.owners.isEmpty()) {
            fixed.remove(section)
            fixedRevision = nextRevision()
        } else touchFixed(section, group)
    }

    private fun touchFixed(section: Long, group: FixedGroup) {
        group.revision = nextRevision()
        fixedRevision = group.revision
        fixed[section] = group
    }

    private fun wake(owner: Owner) {
        unfix(owner)
        owner.stableTick = UNSEEN
    }

    private fun forget(owner: Owner) {
        wake(owner)
        owner.mesh = null
    }

    private fun publishLive() {
        liveMeshes.clear()
        liveSections.clear()
        for (owner in liveOwners) {
            liveMeshes.add(owner.mesh ?: continue)
            liveSections.add(BlockPos.asLong(owner.x, owner.y, owner.z))
        }
        if (!sameIdentity(liveMeshes, previousLiveMeshes) || liveSections != previousLiveSections) {
            liveRevision = nextRevision()
            previousLiveMeshes.clear()
            previousLiveMeshes.addAll(liveMeshes)
            previousLiveSections.clear()
            previousLiveSections.addAll(liveSections)
        }
    }

    private fun sameIdentity(a: List<Any>, b: List<Any>): Boolean {
        if (a.size != b.size) return false
        for (index in a.indices) if (a[index] !== b[index]) return false
        return true
    }

    private fun nextRevision(): Long = ++revisionCounter

    fun forEachFixedSection(visit: (section: Long, revision: Long) -> Unit) {
        val entries = fixed.long2ObjectEntrySet().fastIterator()
        while (entries.hasNext()) {
            val entry = entries.next()
            visit(entry.longKey, entry.value.revision)
        }
    }

    fun hasFixedSection(section: Long): Boolean = fixed.containsKey(section)

    fun appendFixed(section: Long, groups: FeatureGeometryGroups) {
        val group = fixed[section] ?: return
        for (owner in group.owners) groups.addMesh(owner.mesh, owner.x, owner.y, owner.z)
    }

    fun appendLive(groups: FeatureGeometryGroups) {
        for (owner in liveOwners) groups.addMesh(owner.mesh, owner.x, owner.y, owner.z)
        groups.addStream(stream)
    }

    fun appendViewer(groups: FeatureGeometryGroups) {
        val owner = viewer ?: return
        groups.addMesh(viewerMesh, owner.x, owner.y, owner.z)
    }

    private fun isLoaded(level: ClientLevel, entity: Entity): Boolean {
        val pos = entity.blockPosition()
        return level.chunkSource.hasChunk(sectionCoord(pos.x), sectionCoord(pos.z))
    }

    private fun columnAt(pos: BlockPos): Long = ChunkPos.pack(sectionCoord(pos.x), sectionCoord(pos.z))
    private fun sectionCoord(block: Int) = SectionPos.blockToSectionCoord(block)
    private fun blockCoord(section: Int) = SectionPos.sectionToBlockCoord(section)

    private companion object {
        const val UNSEEN = Long.MAX_VALUE
    }
}
