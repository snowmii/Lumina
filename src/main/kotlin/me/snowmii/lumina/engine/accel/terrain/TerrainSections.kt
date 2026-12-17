package me.snowmii.lumina.engine.accel.terrain

import com.mojang.blaze3d.systems.RenderSystem
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongIterator
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import me.snowmii.lumina.engine.gi.FIRST_STATIC_LIGHT
import me.snowmii.lumina.engine.gi.LIGHT_ID_LIMIT
import me.snowmii.lumina.engine.gi.LightSlots
import me.snowmii.lumina.engine.gi.SectionLights
import me.snowmii.lumina.engine.gi.StaticLightArena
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
import java.util.concurrent.TimeUnit

internal enum class SectionState { PROXY, REQUESTED, BUILT, EMPTY }

internal class MeshResult(val key: Long, val request: Long, val packet: SectionBuildPacket?)

internal fun sectionRequestCapacity(freePacks: Int, poolCapacity: Int, meshing: Int, ready: Int): Int =
    minOf(freePacks, poolCapacity - meshing - ready).coerceAtLeast(0)

internal inline fun selectNearestRequests(
    pending: LongIterator,
    cameraX: Int,
    cameraY: Int,
    cameraZ: Int,
    limit: Int,
    eligible: (Long) -> Boolean,
): LongArray {
    if (limit <= 0) return LongArray(0)
    val keys = LongArray(limit)
    val dists = LongArray(limit)
    var count = 0
    var worstIndex = 0
    var worstDist = Long.MAX_VALUE
    while (pending.hasNext()) {
        val key = pending.nextLong()
        if (!eligible(key)) continue
        val dx = (SectionPos.x(key) - cameraX).toLong()
        val dy = (SectionPos.y(key) - cameraY).toLong()
        val dz = (SectionPos.z(key) - cameraZ).toLong()
        val d2 = dx * dx + dy * dy + dz * dz
        if (count < limit) {
            keys[count] = key
            dists[count] = d2
            count++
            if (count == limit) {
                worstIndex = 0
                worstDist = dists[0]
                for (i in 1 until limit) {
                    if (dists[i] > worstDist) {
                        worstDist = dists[i]
                        worstIndex = i
                    }
                }
            }
        } else if (d2 < worstDist) {
            keys[worstIndex] = key
            dists[worstIndex] = d2
            worstIndex = 0
            worstDist = dists[0]
            for (i in 1 until limit) {
                if (dists[i] > worstDist) {
                    worstDist = dists[i]
                    worstIndex = i
                }
            }
        }
    }
    return if (count == limit) keys else keys.copyOf(count)
}

internal fun sectionsTouchedBy(pos: BlockPos): List<Long> {
    val sx = SectionPos.blockToSectionCoord(pos.x)
    val sy = SectionPos.blockToSectionCoord(pos.y)
    val sz = SectionPos.blockToSectionCoord(pos.z)
    fun step(rel: Int) = if (rel == 0) -1 else if (rel == SectionPos.SECTION_SIZE - 1) 1 else 0
    return buildList(4) {
        add(SectionPos.asLong(sx, sy, sz))
        step(SectionPos.sectionRelative(pos.x)).takeIf { it != 0 }?.let { add(SectionPos.asLong(sx + it, sy, sz)) }
        step(SectionPos.sectionRelative(pos.y)).takeIf { it != 0 }?.let { add(SectionPos.asLong(sx, sy + it, sz)) }
        step(SectionPos.sectionRelative(pos.z)).takeIf { it != 0 }?.let { add(SectionPos.asLong(sx, sy, sz + it)) }
    }
}

class TerrainSections {
    internal class Section(val key: Long) {
        var slot = -1
        var lightBase = 0
        var slotRevision = 0L
        var request = 0L
        var blas: TerrainBlas? = null
        var meshed = false
        var edited = false
        var ready: SectionBuildPacket? = null
        var rayHitSeen = false
        var lastRayHitNanos = 0L
        val state: SectionState
            get() = when {
                request != 0L -> SectionState.REQUESTED
                blas != null -> SectionState.BUILT
                meshed -> SectionState.EMPTY
                else -> SectionState.PROXY
            }
    }

    private val sections = Long2ObjectOpenHashMap<Section>()
    private val columns = LongOpenHashSet()
    private var slots = arrayOfNulls<Section>(0)
    private val inbox = ConcurrentLinkedQueue<MeshResult>()
    private val toSubmit = LongOpenHashSet()
    private val meshing = LongOpenHashSet()
    private val ready = LongOpenHashSet()
    internal val newlySeen = LongOpenHashSet()
    internal val lightArena = StaticLightArena(LightSlots(FIRST_STATIC_LIGHT, LIGHT_ID_LIMIT))
    private var nextRequest = 0L
    private var level: ClientLevel? = null
    private var cameraSection: Long? = null
    private var hasRayVisibility = false
    private var rayVisibilityNanos = 0L

    internal var instanceCount = 0
        private set
    internal val hasLoadedColumns: Boolean get() = columns.isNotEmpty()
    internal val changed = BitSet()
    internal var layoutChanged = false
    internal val retired = ArrayList<TerrainBlas>()
    internal val editedSections = LongOpenHashSet()
    var sceneRevision = 0L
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
        for (i in chunk.sections.indices) {
            updateOccupancy(SectionPos.asLong(x, from.getSectionYFromSectionIndex(i), z), chunk.sections[i].hasOnlyAir())
        }
    }

    fun unloadColumn(from: ClientLevel, x: Int, z: Int) {
        checkRenderThread()
        if (from === level) dropColumn(x, z)
    }

    fun dropUnloadedColumns(from: ClientLevel) {
        checkRenderThread()
        if (from !== level) return
        for (column in columns.toLongArray()) {
            val x = ChunkPos.getX(column); val z = ChunkPos.getZ(column)
            if (!from.chunkSource.hasChunk(x, z)) dropColumn(x, z)
        }
    }

    fun markBlockChanged(from: ClientLevel, pos: BlockPos) {
        checkRenderThread()
        if (from !== level) return
        for (key in sectionsTouchedBy(pos)) {
            val x = SectionPos.x(key); val z = SectionPos.z(key)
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
        sections[key]?.let { if (it.meshed || it.request != 0L) request(it) }
    }

    fun isSectionTraceable(from: ClientLevel, pos: BlockPos): Boolean {
        val chunk = from.chunkSource.getChunk(SectionPos.blockToSectionCoord(pos.x), SectionPos.blockToSectionCoord(pos.z), false)
            ?: return false
        if (chunk is EmptyLevelChunk) return false
        val index = chunk.getSectionIndex(pos.y)
        if (index !in chunk.sections.indices || chunk.sections[index].hasOnlyAir()) return true
        return sections[SectionPos.asLong(pos)]?.meshed == true
    }

    internal fun isSectionReachable(key: Long): Boolean {
        if (key == cameraSection) return true
        val section = sections[key]
        if (section != null) {
            if (section.blas != null) return isSectionActive(section)
            if (!section.meshed) return false
        } else if (columns.isNotEmpty() && !columns.contains(ChunkPos.pack(SectionPos.x(key), SectionPos.z(key)))) {
            return false
        }
        return Direction.entries.any { dir ->
            val neighborKey = SectionPos.offset(key, dir)
            val neighbor = sections[neighborKey]
            if (neighborKey == cameraSection) neighbor == null || neighbor.meshed
            else neighbor != null && neighbor.blas != null && isSectionActive(neighbor)
        }
    }

    internal fun isSectionActive(section: Section): Boolean {
        if (!section.meshed) return false
        if (!hasRayVisibility || section.key == cameraSection) return true
        return section.rayHitSeen && rayVisibilityNanos - section.lastRayHitNanos <= RAY_ACTIVE_TTL_NANOS
    }

    internal fun beginRayVisibilityReadback(nowNanos: Long = System.nanoTime()) {
        hasRayVisibility = true; rayVisibilityNanos = nowNanos
    }

    internal fun update(camera: Vec3) {
        checkRenderThread()
        val key = SectionPos.asLong(BlockPos.containing(camera))
        moveCamera(key)
        acceptResults()
        sections[key]?.takeIf { it.state == SectionState.PROXY }?.let(::request)
        submitRequests(camera)
    }

    internal fun moveCamera(key: Long) {
        cameraSection = key
    }

    internal fun requestHit(slot: Int, revision: Long) {
        if (slot !in 0 until instanceCount) return
        val section = requireNotNull(slots[slot])
        if (section.slotRevision <= revision) {
            if (hasRayVisibility) {
                if (!isSectionActive(section)) {
                    newlySeen.add(section.key)
                    for (dir in Direction.entries) newlySeen.add(SectionPos.offset(section.key, dir))
                }
                section.rayHitSeen = true; section.lastRayHitNanos = rayVisibilityNanos
            }
            if (section.state == SectionState.PROXY && (columns.isEmpty() || neighborColumnsLoaded(section.key))) {
                request(section)
            }
        }
    }

    internal fun readySections(): List<Section> =
        if (ready.isEmpty()) emptyList() else ready.mapNotNull(sections::get)

    internal fun takeReady(section: Section, packet: SectionBuildPacket) {
        if (section.ready === packet) section.ready = null
        ready.remove(section.key)
    }

    internal fun land(section: Section, blas: TerrainBlas?, packet: SectionBuildPacket = requireNotNull(section.ready)) {
        if (section.ready === packet) section.ready = null
        section.blas?.let(retired::add)
        section.blas = blas
        if (section.meshed || section.edited) editedSections.add(section.key)
        section.edited = false
        section.meshed = true
        if (hasRayVisibility) { section.rayHitSeen = true; section.lastRayHitNanos = rayVisibilityNanos }
        cancelRequest(section)
        section.lightBase = lightArena.replace(section.key, packet.lights)
        if (section.slot < 0) addInstance(section)
        else { changed.set(section.slot); section.slotRevision = ++sceneRevision }
    }

    internal fun replaceBlas(section: Section, blas: TerrainBlas) {
        section.blas?.let(retired::add)
        section.blas = blas
        if (section.slot >= 0) changed.set(section.slot)
        sceneRevision++
    }

    internal fun demote(section: Section) {
        section.blas?.let(retired::add)
        section.blas = null
        section.meshed = false
        cancelRequest(section)
        section.lightBase = lightArena.replace(section.key, SectionLights.EMPTY)
        if (section.slot >= 0) { changed.set(section.slot); section.slotRevision = ++sceneRevision }
    }

    internal fun post(result: MeshResult) = inbox.add(result)

    internal fun acceptResults() {
        while (true) {
            val result = inbox.poll() ?: break
            meshing.remove(result.request)
            val section = sections[result.key]
            if (section == null || section.request == 0L || section.request != result.request) {
                result.packet?.close()
            } else if (result.packet == null) {
                demote(section)
            } else {
                section.ready = result.packet
                ready.add(section.key)
            }
        }
    }

    internal fun queuedPacketBytes(): Long {
        var bytes = inbox.sumOf { it.packet?.stagedBytes ?: 0L }
        val iter = ready.longIterator()
        while (iter.hasNext()) bytes += sections[iter.nextLong()]?.ready?.stagedBytes ?: 0L
        return bytes
    }

    private fun request(section: Section) {
        dropReady(section)
        section.request = ++nextRequest
        toSubmit.add(section.key)
    }

    private fun dropReady(section: Section) {
        section.ready?.close(); section.ready = null; ready.remove(section.key)
    }

    private fun submitRequests(camera: Vec3) {
        val current = level ?: return
        if (toSubmit.isEmpty()) return
        val pool = RequestedSectionMesher.pool()
        val capacity = sectionRequestCapacity(pool.freeBufferCount, (pool as SectionMeshingPool).`lumina$packCapacity`(), meshing.size, ready.size)
        if (capacity <= 0) return
        val queued = selectNearestRequests(
            toSubmit.longIterator(),
            SectionPos.blockToSectionCoord(camera.x),
            SectionPos.blockToSectionCoord(camera.y),
            SectionPos.blockToSectionCoord(camera.z),
            minOf(capacity, toSubmit.size),
        ) { key -> sections.containsKey(key) && neighborColumnsLoaded(key) }
        if (queued.isEmpty()) return
        val compiler = RequestedSectionMesher.compiler()
        val regions = RenderRegionCache()
        for (key in queued) {
            val section = requireNotNull(sections[key])
            val pack = pool.acquire() ?: break
            try {
                RequestedSectionMesher.submit(section.key, section.request, regions.createRegion(current, section.key), compiler, pack, ::post)
            } catch (failure: Throwable) {
                pool.release(pack)
                throw failure
            }
            meshing.add(section.request)
            toSubmit.remove(section.key)
        }
    }

    private fun neighborColumnsLoaded(key: Long): Boolean {
        val x = SectionPos.x(key); val z = SectionPos.z(key)
        for (dx in -1..1) for (dz in -1..1) if (!columns.contains(ChunkPos.pack(x + dx, z + dz))) return false
        return true
    }

    internal fun refresh(key: Long, onlyAir: Boolean) {
        updateOccupancy(key, onlyAir)
    }

    private fun updateOccupancy(key: Long, onlyAir: Boolean): Boolean {
        if (onlyAir) return remove(key)
        if (sections.containsKey(key)) return false
        val section = Section(key)
        sections[key] = section
        addInstance(section)
        return true
    }

    private fun addInstance(section: Section) {
        val slot = instanceCount++
        if (slot >= slots.size) slots = slots.copyOf(maxOf(1, slots.size * 2))
        section.slot = slot; section.slotRevision = ++sceneRevision
        slots[slot] = section; changed.set(slot); layoutChanged = true
    }

    private fun removeInstance(section: Section) {
        val slot = section.slot
        if (slot < 0) return
        val last = --instanceCount
        val revision = ++sceneRevision
        if (slot != last) {
            val moved = requireNotNull(slots[last])
            moved.slot = slot; moved.slotRevision = revision; slots[slot] = moved
        }
        slots[last] = null; section.slot = -1; changed.set(slot); layoutChanged = true
    }

    private fun cancelRequest(section: Section) {
        section.request = 0L; dropReady(section); toSubmit.remove(section.key)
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
        for (i in 0 until current.sectionsCount) {
            remove(SectionPos.asLong(x, current.getSectionYFromSectionIndex(i), z))
        }
    }

    private fun clearSections() {
        for (section in sections.values) { section.blas?.let(retired::add); section.ready?.close() }
        sections.clear(); slots = arrayOfNulls(0); instanceCount = 0; changed.clear(); layoutChanged = true
        acceptResults(); toSubmit.clear(); ready.clear(); lightArena.clear()
        editedSections.clear(); newlySeen.clear()
        cameraSection = null; hasRayVisibility = false; rayVisibilityNanos = 0L; sceneRevision++
    }

    private fun checkRenderThread() = check(RenderSystem.isOnRenderThread()) { "terrain sections are render-thread owned" }

    internal companion object { val RAY_ACTIVE_TTL_NANOS = TimeUnit.SECONDS.toNanos(1L) }
}
