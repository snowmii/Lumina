package me.snowmii.lumina.engine.accel.terrain

import com.mojang.blaze3d.systems.RenderSystem
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongComparator
import it.unimi.dsi.fastutil.longs.LongHeaps
import it.unimi.dsi.fastutil.longs.LongIterator
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import me.snowmii.lumina.engine.gi.SectionLights
import me.snowmii.lumina.engine.gi.FIRST_STATIC_LIGHT
import me.snowmii.lumina.engine.gi.LIGHT_ID_LIMIT
import me.snowmii.lumina.engine.gi.LightSlots
import me.snowmii.lumina.engine.gi.StaticLightArena
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.renderer.chunk.RenderRegionCache
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos
import net.minecraft.util.Mth
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.EmptyLevelChunk
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import java.util.*
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

internal enum class SectionState { DORMANT, PROXY, REQUESTED, BUILT, EMPTY }

internal class MeshResult(val key: Long, val request: Long, val packet: SectionBuildPacket?)

internal fun sectionRequestCapacity(freePacks: Int, poolCapacity: Int, meshing: Int, ready: Int): Int =
    minOf(freePacks, poolCapacity - meshing - ready).coerceAtLeast(0)

internal fun sectionDistanceSqr(key: Long, eye: Vec3): Double {
    val half = SectionPos.SECTION_SIZE / 2.0
    val dx = SectionPos.sectionToBlockCoord(SectionPos.x(key)) + half - eye.x
    val dy = SectionPos.sectionToBlockCoord(SectionPos.y(key)) + half - eye.y
    val dz = SectionPos.sectionToBlockCoord(SectionPos.z(key)) + half - eye.z
    return dx * dx + dy * dy + dz * dz
}

/** The section holding [pos], plus each neighbour whose mesh the block touches by sitting on the shared face. */
internal fun sectionsTouchedBy(pos: BlockPos): List<Long> {
    val sectionX = SectionPos.blockToSectionCoord(pos.x)
    val sectionY = SectionPos.blockToSectionCoord(pos.y)
    val sectionZ = SectionPos.blockToSectionCoord(pos.z)
    val sections = ArrayList<Long>()
    sections += SectionPos.asLong(sectionX, sectionY, sectionZ)
    val stepX = neighbourStep(SectionPos.sectionRelative(pos.x))
    val stepY = neighbourStep(SectionPos.sectionRelative(pos.y))
    val stepZ = neighbourStep(SectionPos.sectionRelative(pos.z))
    if (stepX != 0) sections += SectionPos.asLong(sectionX + stepX, sectionY, sectionZ)
    if (stepY != 0) sections += SectionPos.asLong(sectionX, sectionY + stepY, sectionZ)
    if (stepZ != 0) sections += SectionPos.asLong(sectionX, sectionY, sectionZ + stepZ)
    return sections
}

private fun neighbourStep(relative: Int): Int = when (relative) {
    0 -> -1
    SectionPos.SECTION_SIZE - 1 -> 1
    else -> 0
}

internal inline fun nearestSectionRequests(
    pending: LongIterator, camera: Vec3, limit: Int, eligible: (Long) -> Boolean,
): LongArray {
    if (limit <= 0) return LongArray(0)
    val selected = LongArray(limit)
    val farthestFirst = LongComparator { a, b -> sectionDistanceSqr(b, camera).compareTo(sectionDistanceSqr(a, camera)) }
    var count = 0
    var farthest = Double.POSITIVE_INFINITY
    while (pending.hasNext()) {
        val key = pending.nextLong()
        if (count == limit && sectionDistanceSqr(key, camera) >= farthest) continue
        if (!eligible(key)) continue
        if (count < limit) {
            selected[count++] = key
            LongHeaps.upHeap(selected, count, count - 1, farthestFirst)
        } else {
            selected[0] = key
            LongHeaps.downHeap(selected, count, 0, farthestFirst)
        }
        farthest = sectionDistanceSqr(selected[0], camera)
    }
    for (index in count - 1 downTo 1) {
        val key = selected[0]
        selected[0] = selected[index]
        selected[index] = key
        LongHeaps.downHeap(selected, index, 0, farthestFirst)
    }
    return if (count == limit) selected else selected.copyOf(count)
}

/**
 * Render-thread table of non-air terrain sections and their active TLAS instances.
 * Workers only post [MeshResult]s.
 */
class TerrainSections {
    internal class Section(val key: Long) {
        var slot = -1
        var lightBase = 0
        var slotRevision = 0L
        var request = 0L
        var blas: TerrainBlas? = null
        var meshed = false
        var edited = false
        var visibilityMask = ALL_FACES_VISIBLE
        var ready: SectionBuildPacket? = null
        var rayHitSeen = false
        var lastRayHitNanos = 0L
        val state: SectionState
            get() = when {
                request != 0L -> SectionState.REQUESTED
                blas != null -> SectionState.BUILT
                meshed -> SectionState.EMPTY
                slot >= 0 -> SectionState.PROXY
                else -> SectionState.DORMANT
            }
    }

    private val sections = Long2ObjectOpenHashMap<Section>()
    private val columns = LongOpenHashSet()
    private var slots = arrayOfNulls<Section>(0)
    private val inbox = ConcurrentLinkedQueue<MeshResult>()
    private val toSubmit = LongOpenHashSet()
    private val meshing = LongOpenHashSet()
    private val ready = LongOpenHashSet()
    private val frontierChanges = LongOpenHashSet()
    private val reachableColumns = LongOpenHashSet()
    private val lightSlots = LightSlots(FIRST_STATIC_LIGHT, LIGHT_ID_LIMIT)
    internal val lightArena = StaticLightArena(lightSlots)
    internal val featureLightArena = StaticLightArena(lightSlots)
    private var nextRequest = 0L
    private var level: ClientLevel? = null
    private var cameraSection: Long? = null
    private var hasRayVisibility = false
    private var rayVisibilityNanos = 0L

    internal var instanceCount = 0
        private set
    internal val hasLoadedColumns: Boolean get() = columns.isNotEmpty()
    internal val changed = BitSet()
    internal val retired = ArrayList<TerrainBlas>()
    /** Sections whose meshed geometry an edit replaced or removed since the world grid last consumed them. */
    internal val editedSections = LongOpenHashSet()
    /** Sections that landed, empty or not, since the feature scene last captured their still block entities. */
    internal val landedSections = LongOpenHashSet()
    var sceneRevision = 0L
        private set

    internal fun section(key: Long): Section? = sections[key]
    internal fun isMeshed(key: Long): Boolean = sections[key]?.meshed == true
    internal fun slot(slot: Int): Section? = slots[slot]
    internal fun sectionState(key: Long): SectionState? = sections[key]?.state

    fun onLevelChange(newLevel: ClientLevel?) {
        checkRenderThread()
        clearSections()
        columns.clear()
        level = newLevel
    }

    /** Discards every mesh (atlas or model reload) and re-registers the loaded columns. */
    fun rebuildAll() {
        checkRenderThread()
        val loaded = columns.toLongArray()
        clearSections()
        columns.clear()
        val current = level ?: return
        for (column in loaded) loadColumn(current, ChunkPos.getX(column), ChunkPos.getZ(column))
    }

    fun loadColumn(from: ClientLevel, x: Int, z: Int) {
        checkRenderThread()
        if (from !== level) return
        val chunk = from.chunkSource.getChunk(x, z, false) ?: return
        if (chunk is EmptyLevelChunk) return
        columns.add(ChunkPos.pack(x, z))
        for (index in chunk.sections.indices) {
            val key = SectionPos.asLong(x, from.getSectionYFromSectionIndex(index), z)
            updateOccupancy(key, chunk.sections[index].hasOnlyAir())
        }
        for (dx in -1..1) for (dz in -1..1) {
            if (dx != 0 && dz != 0) continue
            for (index in 0 until from.sectionsCount) updateProxy(
                SectionPos.asLong(
                    x + dx,
                    from.getSectionYFromSectionIndex(index),
                    z + dz,
                ),
            )
        }
    }

    fun unloadColumn(from: ClientLevel, x: Int, z: Int) {
        checkRenderThread()
        if (from === level) dropColumn(x, z)
    }

    /** Vanilla discards out-of-range chunks without unloading them when the view radius shrinks. */
    fun dropUnloadedColumns(from: ClientLevel) {
        checkRenderThread()
        if (from !== level) return
        for (column in columns.toLongArray()) {
            val x = ChunkPos.getX(column)
            val z = ChunkPos.getZ(column)
            if (!from.chunkSource.hasChunk(x, z)) dropColumn(x, z)
        }
    }

    fun markBlockChanged(from: ClientLevel, pos: BlockPos) {
        checkRenderThread()
        if (from !== level) return
        for (key in sectionsTouchedBy(pos)) {
            val x = SectionPos.x(key)
            val z = SectionPos.z(key)
            if (!columns.contains(ChunkPos.pack(x, z))) continue
            val chunk = from.chunkSource.getChunk(x, z, false) ?: continue
            val index = chunk.getSectionIndexFromSectionY(SectionPos.y(key))
            if (index in chunk.sections.indices) markSectionEdited(key, chunk.sections[index].hasOnlyAir())
        }
    }

    internal fun markSectionEdited(key: Long, onlyAir: Boolean) {
        if (onlyAir && sections[key]?.meshed == true) editedSections.add(key)
        refresh(key, onlyAir)
        if (!onlyAir) sections[key]?.edited = true
        rerequest(key)
    }

    /** Stands in for vanilla's "player section compiled" check while raster meshing is off. */
    fun isSectionTraceable(from: ClientLevel, pos: BlockPos): Boolean {
        val cx = SectionPos.blockToSectionCoord(pos.x)
        val cz = SectionPos.blockToSectionCoord(pos.z)
        val chunk = from.chunkSource.getChunk(cx, cz, false) ?: return false
        if (chunk is EmptyLevelChunk) return false
        val index = chunk.getSectionIndex(pos.y)
        if (index !in chunk.sections.indices || chunk.sections[index].hasOnlyAir()) return true
        val section = sections[SectionPos.asLong(pos)] ?: return false
        return section.meshed
    }

    internal fun isFeatureReachable(blockX: Int, blockY: Int, blockZ: Int): Boolean =
        isSectionReachable(
            SectionPos.blockToSectionCoord(blockX),
            SectionPos.blockToSectionCoord(blockY),
            SectionPos.blockToSectionCoord(blockZ),
        )

    internal inline fun forEachReachableColumn(consume: (Int, Int) -> Unit) {
        val iterator = collectReachableColumns().iterator()
        while (iterator.hasNext()) {
            val column = iterator.nextLong()
            consume(ChunkPos.getX(column), ChunkPos.getZ(column))
        }
    }

    internal fun collectReachableColumns(): LongOpenHashSet {
        reachableColumns.clear()
        cameraSection?.let { key ->
            val sx = SectionPos.x(key)
            val sz = SectionPos.z(key)
            val cam = sections[key]
            reachableColumns.add(ChunkPos.pack(sx, sz))
            for (direction in HORIZONTAL_DIRECTIONS) {
                if (cam == null || (cam.meshed && hasAnyVisibilityTo(cam.visibilityMask, direction))) {
                    addReachableNeighborColumn(sx + direction.stepX, sz + direction.stepZ)
                }
            }
        }
        for (slot in 0 until instanceCount) {
            val section = slots[slot] ?: continue
            if (section.blas == null || !isSectionActive(section)) continue
            val sx = SectionPos.x(section.key)
            val sz = SectionPos.z(section.key)
            reachableColumns.add(ChunkPos.pack(sx, sz))
            for (direction in HORIZONTAL_DIRECTIONS) {
                if (hasAnyVisibilityTo(section.visibilityMask, direction)) {
                    addReachableNeighborColumn(sx + direction.stepX, sz + direction.stepZ)
                }
            }
        }
        return reachableColumns
    }

    private fun addReachableNeighborColumn(cx: Int, cz: Int) {
        val key = ChunkPos.pack(cx, cz)
        if (columns.isEmpty() || columns.contains(key)) reachableColumns.add(key)
    }

    internal fun isFeatureReachable(box: AABB): Boolean {
        val minSx = SectionPos.blockToSectionCoord(Mth.floor(box.minX))
        val maxSx = SectionPos.blockToSectionCoord(Mth.floor(box.maxX))
        val minSy = SectionPos.blockToSectionCoord(Mth.floor(box.minY))
        val maxSy = SectionPos.blockToSectionCoord(Mth.floor(box.maxY))
        val minSz = SectionPos.blockToSectionCoord(Mth.floor(box.minZ))
        val maxSz = SectionPos.blockToSectionCoord(Mth.floor(box.maxZ))
        for (sx in minSx..maxSx) for (sy in minSy..maxSy) for (sz in minSz..maxSz) {
            if (isSectionReachable(sx, sy, sz)) return true
        }
        return false
    }

    private fun isSectionReachable(sx: Int, sy: Int, sz: Int): Boolean {
        val key = SectionPos.asLong(sx, sy, sz)
        if (key == cameraSection) return true
        val section = sections[key]
        if (section != null) {
            if (section.blas != null) return isSectionActive(section)
            if (!section.meshed) return false
        } else if (columns.isNotEmpty() && !columns.contains(ChunkPos.pack(sx, sz))) {
            return false
        }
        return hasOpenActiveNeighbor(key)
    }

    private fun hasOpenActiveNeighbor(key: Long): Boolean {
        for (direction in Direction.entries) {
            val neighborKey = SectionPos.offset(key, direction)
            if (neighborKey == cameraSection) {
                val cam = sections[neighborKey]
                if (cam == null || (cam.meshed && hasAnyVisibilityTo(cam.visibilityMask, direction.opposite))) return true
                continue
            }
            val neighbor = sections[neighborKey] ?: continue
            if (neighbor.blas != null && isSectionActive(neighbor) &&
                hasAnyVisibilityTo(neighbor.visibilityMask, direction.opposite)
            ) {
                return true
            }
        }
        return false
    }

    internal fun isSectionActive(section: Section): Boolean {
        if (!section.meshed) return false
        if (!hasRayVisibility || section.key == cameraSection) return true
        return section.rayHitSeen && rayVisibilityNanos - section.lastRayHitNanos <= RAY_ACTIVE_TTL_NANOS
    }

    internal fun beginRayVisibilityReadback(nowNanos: Long = System.nanoTime()) {
        hasRayVisibility = true
        rayVisibilityNanos = nowNanos
    }

    internal fun update(camera: Vec3) {
        checkRenderThread()
        val key = SectionPos.asLong(BlockPos.containing(camera))
        moveCamera(key)
        acceptResults()
        val section = sections[key]
        if (section?.state == SectionState.PROXY) request(section)
        submitRequests(camera)
    }

    internal fun moveCamera(key: Long) {
        val previous = cameraSection
        if (previous == key) return
        cameraSection = key
        previous?.let(::updateProxy)
        updateProxy(key)
    }

    internal fun requestHit(slot: Int, revision: Long) {
        if (slot !in 0 until instanceCount) return
        val section = requireNotNull(slots[slot])
        if (section.slotRevision <= revision) {
            if (hasRayVisibility) {
                section.rayHitSeen = true
                section.lastRayHitNanos = rayVisibilityNanos
            }
            if (section.state == SectionState.PROXY) request(section)
        }
    }

    /** Meshed sections waiting for their BLAS, nearest first; each stays here until it lands or is demoted. */
    internal fun readySections(camera: Vec3): List<Section> {
        if (ready.isEmpty()) return emptyList()
        return ready.mapNotNull { sections[it] }.sortedWith(nearestFirst(camera))
    }

    /** Swaps [section] to its built BLAS, or to no instance when [blas] is null (an empty mesh); the caller keeps [packet]. */
    internal fun land(section: Section, blas: TerrainBlas?, packet: SectionBuildPacket = requireNotNull(section.ready)) {
        if (section.ready === packet) section.ready = null
        section.blas?.let(retired::add)
        section.blas = blas
        if (section.meshed || section.edited) editedSections.add(section.key)
        section.edited = false
        section.meshed = true
        landedSections.add(section.key)
        section.visibilityMask = packet.visibilityMask
        if (hasRayVisibility) {
            section.rayHitSeen = true
            section.lastRayHitNanos = rayVisibilityNanos
        }
        cancelRequest(section)
        section.lightBase = lightArena.replace(section.key, packet.lights)
        if (blas == null) {
            removeInstance(section)
        } else if (section.slot < 0) {
            addInstance(section)
        } else {
            changed.set(section.slot)
            section.slotRevision = ++sceneRevision
        }
        for (direction in Direction.entries) frontierChanges.add(SectionPos.offset(section.key, direction))
    }

    /** Swaps [section]'s current BLAS for an equivalent one, such as its compacted copy. */
    internal fun replaceBlas(section: Section, blas: TerrainBlas) {
        section.blas?.let(retired::add)
        section.blas = blas
        markSlotDirty(section)
    }

    internal fun markSlotDirty(section: Section) {
        if (section.slot >= 0) changed.set(section.slot)
        sceneRevision++
    }

    /** Discards the old mesh and lets the frontier determine whether the section can be requested again. */
    internal fun demote(section: Section) {
        section.blas?.let(retired::add)
        section.blas = null
        section.meshed = false
        cancelRequest(section)
        section.lightBase = lightArena.replace(section.key, SectionLights.EMPTY)
        if (section.slot >= 0) {
            changed.set(section.slot)
            section.slotRevision = ++sceneRevision
        }
        frontierChanges.add(section.key)
        for (direction in Direction.entries) frontierChanges.add(SectionPos.offset(section.key, direction))
    }

    internal fun refreshLandedFrontier() {
        if (frontierChanges.isEmpty()) return
        val iterator = frontierChanges.iterator()
        while (iterator.hasNext()) updateProxy(iterator.nextLong())
        frontierChanges.clear()
    }

    internal fun post(result: MeshResult) = inbox.add(result)

    internal fun acceptResults() {
        while (true) {
            val result = inbox.poll() ?: break
            meshing.remove(result.request)
            accept(result)
        }
    }

    internal fun queuedPacketBytes(): Long {
        var bytes = inbox.sumOf { it.packet?.stagedBytes ?: 0L }
        val iterator = ready.iterator()
        while (iterator.hasNext()) bytes += sections[iterator.nextLong()]?.ready?.stagedBytes ?: 0L
        return bytes
    }

    private fun accept(result: MeshResult) {
        val section = sections[result.key]
        if (section == null || section.request == 0L || section.request != result.request) {
            result.packet?.close()
            return
        }
        val packet = result.packet ?: return demote(section)
        section.ready = packet
        ready.add(section.key)
    }

    private fun request(section: Section) {
        dropReady(section)
        section.request = ++nextRequest
        toSubmit.add(section.key)
    }

    private fun dropReady(section: Section) {
        section.ready?.close()
        section.ready = null
        ready.remove(section.key)
    }

    private fun rerequest(key: Long) {
        val section = sections[key] ?: return
        if (section.meshed || section.request != 0L) request(section)
    }

    private fun submitRequests(camera: Vec3) {
        val current = level ?: return
        if (toSubmit.isEmpty()) return
        val pool = RequestedSectionMesher.pool()
        val capacity = sectionRequestCapacity(
            pool.freeBufferCount, (pool as SectionMeshingPool).`lumina$packCapacity`(), meshing.size, ready.size,
        )
        if (capacity <= 0) return
        val queued = nearestSectionRequests(toSubmit.iterator(), camera, minOf(capacity, toSubmit.size)) { key ->
            sections.containsKey(key) && neighborColumnsLoaded(key)
        }
        if (queued.isEmpty()) return
        val compiler = RequestedSectionMesher.compiler()
        val regions = RenderRegionCache()
        for (key in queued) {
            val section = requireNotNull(sections[key])
            val pack = pool.acquire() ?: break
            val request = section.request
            try {
                val region = regions.createRegion(current, section.key)
                RequestedSectionMesher.submit(section.key, request, region, compiler, pack, ::post)
            } catch (failure: Throwable) {
                pool.release(pack)
                throw failure
            }
            meshing.add(request)
            toSubmit.remove(section.key)
        }
    }

    /** The mesher reads one block past each edge, across the 3x3 columns vanilla's chunk-load remesh covers. */
    private fun neighborColumnsLoaded(key: Long): Boolean {
        val x = SectionPos.x(key)
        val z = SectionPos.z(key)
        for (dx in -1..1) for (dz in -1..1) if (!columns.contains(ChunkPos.pack(x + dx, z + dz))) return false
        return true
    }

    private fun nearestFirst(camera: Vec3) = Comparator<Section> { a, b ->
        sectionDistanceSqr(a.key, camera).compareTo(sectionDistanceSqr(b.key, camera))
    }

    internal fun refresh(key: Long, onlyAir: Boolean) {
        if (!updateOccupancy(key, onlyAir)) return
        updateProxy(key)
        for (direction in Direction.entries) updateProxy(SectionPos.offset(key, direction))
    }

    private fun updateOccupancy(key: Long, onlyAir: Boolean): Boolean {
        if (onlyAir) return remove(key)
        if (sections.containsKey(key)) return false
        sections[key] = Section(key)
        return true
    }

    private fun updateProxy(key: Long) {
        val section = sections[key] ?: return
        if (section.meshed) return
        val exposed = key == cameraSection || Direction.entries.any { direction ->
            val neighbor = SectionPos.offset(key, direction)
            val neighborSection = sections[neighbor]
            if (neighborSection != null) {
                neighborSection.meshed && hasAnyVisibilityTo(neighborSection.visibilityMask, direction.opposite)
            } else {
                direction.axis == Direction.Axis.Y ||
                    columns.contains(ChunkPos.pack(SectionPos.x(neighbor), SectionPos.z(neighbor)))
            }
        }
        if (exposed && section.slot < 0) addInstance(section)
        if (!exposed && section.slot >= 0) {
            cancelRequest(section)
            removeInstance(section)
        }
    }

    private fun addInstance(section: Section) {
        val slot = instanceCount++
        if (slot >= slots.size) slots = slots.copyOf(maxOf(1, slots.size * 2))
        section.slot = slot
        section.slotRevision = ++sceneRevision
        slots[slot] = section
        changed.set(slot)
    }

    private fun removeInstance(section: Section) {
        val slot = section.slot
        if (slot < 0) return
        val last = --instanceCount
        val revision = ++sceneRevision
        if (slot != last) {
            val moved = requireNotNull(slots[last])
            moved.slot = slot
            moved.slotRevision = revision
            slots[slot] = moved
        }
        slots[last] = null
        section.slot = -1
        changed.set(slot)
    }

    private fun cancelRequest(section: Section) {
        section.request = 0L
        dropReady(section)
        toSubmit.remove(section.key)
    }

    private fun remove(key: Long): Boolean {
        val section = sections.remove(key) ?: return false
        section.blas?.let(retired::add)
        removeInstance(section)
        cancelRequest(section)
        lightArena.replace(key, SectionLights.EMPTY)
        return true
    }

    private fun dropColumn(x: Int, z: Int) {
        val current = level ?: return
        if (!columns.remove(ChunkPos.pack(x, z))) return
        for (index in 0 until current.sectionsCount) {
            val key = SectionPos.asLong(x, current.getSectionYFromSectionIndex(index), z)
            remove(key)
            for (direction in Direction.Plane.HORIZONTAL) updateProxy(SectionPos.offset(key, direction))
        }
    }

    private fun clearSections() {
        for (section in sections.values) {
            section.blas?.let(retired::add)
            section.ready?.close()
        }
        sections.clear()
        slots = arrayOfNulls(0)
        instanceCount = 0
        changed.clear()
        acceptResults()
        toSubmit.clear()
        ready.clear()
        lightArena.clear()
        frontierChanges.clear()
        editedSections.clear()
        landedSections.clear()
        reachableColumns.clear()
        cameraSection = null
        hasRayVisibility = false
        rayVisibilityNanos = 0L
        sceneRevision++
    }

    private fun checkRenderThread() = check(RenderSystem.isOnRenderThread()) { "terrain sections are render-thread owned" }

    internal companion object {
        val RAY_ACTIVE_TTL_NANOS = TimeUnit.SECONDS.toNanos(1L)
        private val HORIZONTAL_DIRECTIONS = arrayOf(Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST)
    }
}
