package me.snowmii.lumina.engine.accel

import com.mojang.blaze3d.systems.RenderSystem
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongArrayList
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.renderer.chunk.RenderRegionCache
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.EmptyLevelChunk
import net.minecraft.world.phys.Vec3
import java.util.BitSet
import java.util.concurrent.ConcurrentLinkedQueue

internal enum class SectionState { DORMANT, PROXY, REQUESTED, BUILT, EMPTY }

internal class MeshResult(val key: Long, val request: Long, val packet: SectionBuildPacket?)

/**
 * Render-thread table of non-air terrain sections and their active TLAS instances.
 * Workers only post [MeshResult]s.
 */
class TerrainSections {
    internal class Section(val key: Long) {
        var slot = -1
        var slotRevision = 0L
        var request = 0L
        var blas: TerrainBlas? = null
        var meshed = false
        var ready: SectionBuildPacket? = null
        val state: SectionState get() = when {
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
    private val edits = LongOpenHashSet()
    private val emissive = Long2ObjectOpenHashMap<IntArray>()
    private var nextRequest = 0L
    private var level: ClientLevel? = null
    private var cameraSection: Long? = null

    internal var instanceCount = 0
        private set
    internal val hasLoadedColumns: Boolean get() = columns.isNotEmpty()
    internal val changed = BitSet()
    internal val retired = ArrayList<TerrainBlas>()
    var sceneRevision = 0L
        private set
    var emissiveRevision = 0L
        private set

    internal fun section(key: Long): Section? = sections[key]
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
            for (index in 0 until from.sectionsCount) updateProxy(SectionPos.asLong(x + dx, from.getSectionYFromSectionIndex(index), z + dz))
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
        for (key in blockEditSections(pos.x, pos.y, pos.z)) {
            val x = SectionPos.x(key)
            val z = SectionPos.z(key)
            if (!columns.contains(ChunkPos.pack(x, z))) continue
            val chunk = from.chunkSource.getChunk(x, z, false) ?: continue
            val index = chunk.getSectionIndexFromSectionY(SectionPos.y(key))
            if (index in chunk.sections.indices) markSectionEdited(key, chunk.sections[index].hasOnlyAir())
        }
    }

    internal fun markSectionEdited(key: Long, onlyAir: Boolean) {
        refresh(key, onlyAir)
        rerequest(key)
        edits.add(key)
    }

    /** Stands in for vanilla's "player section compiled" check while raster meshing is off. */
    fun isSectionTraceable(from: ClientLevel, pos: BlockPos): Boolean {
        val cx = SectionPos.blockToSectionCoord(pos.x)
        val cz = SectionPos.blockToSectionCoord(pos.z)
        val chunk = from.chunkSource.getChunk(cx, cz, false) ?: return false
        if (chunk is EmptyLevelChunk) return false
        val index = chunk.getSectionIndex(pos.y)
        if (index !in chunk.sections.indices || chunk.sections[index].hasOnlyAir()) return true
        val state = sectionState(SectionPos.asLong(pos))
        return state == SectionState.BUILT || state == SectionState.EMPTY
    }

    fun update(camera: Vec3) {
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
        if (section.slotRevision <= revision && section.state == SectionState.PROXY) request(section)
    }

    /** Meshed sections waiting for their BLAS, nearest first; each stays here until it lands or is demoted. */
    internal fun readySections(camera: Vec3): List<Section> {
        if (ready.isEmpty()) return emptyList()
        return ready.mapNotNull { sections[it] }.sortedWith(nearestFirst(camera))
    }

    /** Swaps [section] to its built BLAS, or to no instance when [blas] is null (an empty mesh). */
    internal fun land(section: Section, blas: TerrainBlas?) {
        val packet = requireNotNull(section.ready)
        section.blas?.let(retired::add)
        section.blas = blas
        section.meshed = true
        cancelRequest(section)
        setEmitters(section.key, packet.lights)
        if (blas == null) {
            removeInstance(section)
        } else if (section.slot < 0) {
            addInstance(section)
        } else {
            changed.set(section.slot)
            sceneRevision++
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
        setEmitters(section.key, EMPTY_LIGHTS)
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

    /** Edited sections whose new geometry, or removal, has reached the committed TLAS. */
    internal fun takeLandedEdits(): List<Long> {
        if (edits.isEmpty()) return emptyList()
        val landed = LongArrayList()
        val iterator = edits.iterator()
        while (iterator.hasNext()) {
            val key = iterator.nextLong()
            if ((sections[key]?.request ?: 0L) == 0L) {
                landed.add(key)
                iterator.remove()
            }
        }
        return landed
    }

    internal fun forEachSectionNeeAtTriangles(consume: (Int, Int, Int, IntArray) -> Unit) {
        for (entry in emissive.long2ObjectEntrySet()) {
            val key = entry.longKey
            consume(SectionPos.x(key), SectionPos.y(key), SectionPos.z(key), entry.value)
        }
    }

    internal fun post(result: MeshResult) = inbox.add(result)

    internal fun acceptResults() {
        while (true) {
            val result = inbox.poll() ?: break
            meshing.remove(result.request)
            accept(result)
        }
    }

    private fun accept(result: MeshResult) {
        val section = sections[result.key] ?: return
        if (section.request == 0L || section.request != result.request) return
        val packet = result.packet ?: return demote(section)
        section.ready = packet
        ready.add(section.key)
    }

    private fun request(section: Section) {
        section.request = ++nextRequest
        section.ready = null
        ready.remove(section.key)
        toSubmit.add(section.key)
    }

    private fun rerequest(key: Long) {
        val section = sections[key] ?: return
        if (section.meshed || section.request != 0L) request(section)
    }

    private fun submitRequests(camera: Vec3) {
        val current = level ?: return
        if (toSubmit.isEmpty()) return
        val pool = RequestedSectionMesher.pool()
        val capacity = pool.freeBufferCount - meshing.size - ready.size
        if (capacity <= 0) return
        val compiler = RequestedSectionMesher.compiler()
        val regions = RenderRegionCache()
        val queued = toSubmit.mapNotNull { sections[it] }.filter { neighborColumnsLoaded(it.key) }.sortedWith(nearestFirst(camera))
        for (section in queued.take(capacity)) {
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

    private fun updateOccupancy(key: Long, onlyAir: Boolean): Boolean =
        if (onlyAir) remove(key)
        else if (sections.containsKey(key)) false
        else {
            sections[key] = Section(key)
            true
        }

    private fun updateProxy(key: Long) {
        val section = sections[key] ?: return
        if (section.meshed) return
        val exposed = key == cameraSection || Direction.entries.any { direction ->
            val neighbor = SectionPos.offset(key, direction)
            sections[neighbor]?.meshed ?: (direction.axis == Direction.Axis.Y ||
                columns.contains(ChunkPos.pack(SectionPos.x(neighbor), SectionPos.z(neighbor))))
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
        section.ready = null
        ready.remove(section.key)
        toSubmit.remove(section.key)
    }

    private fun remove(key: Long): Boolean {
        val section = sections.remove(key) ?: return false
        section.blas?.let(retired::add)
        removeInstance(section)
        cancelRequest(section)
        setEmitters(key, EMPTY_LIGHTS)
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

    private fun setEmitters(key: Long, lights: IntArray) {
        val changedEmitters = if (lights.isEmpty()) emissive.remove(key) != null else { emissive[key] = lights; true }
        if (changedEmitters) emissiveRevision++
    }

    private fun clearSections() {
        for (section in sections.values) section.blas?.let(retired::add)
        sections.clear()
        slots = arrayOfNulls(0)
        instanceCount = 0
        changed.clear()
        acceptResults()
        toSubmit.clear()
        ready.clear()
        edits.clear()
        emissive.clear()
        frontierChanges.clear()
        cameraSection = null
        emissiveRevision++
        sceneRevision++
    }

    private fun checkRenderThread() = check(RenderSystem.isOnRenderThread()) { "terrain sections are render-thread owned" }

    private companion object {
        val EMPTY_LIGHTS = IntArray(0)
    }
}
