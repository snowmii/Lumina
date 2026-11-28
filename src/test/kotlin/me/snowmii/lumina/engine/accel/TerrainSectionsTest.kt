package me.snowmii.lumina.engine.accel

import it.unimi.dsi.fastutil.longs.LongArrayList
import me.snowmii.lumina.engine.geometry.PackedTriangles
import me.snowmii.lumina.engine.geometry.TriangleRecord
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.Marker
import net.minecraft.world.phys.Vec3
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TerrainSectionsTest {
    private val key = SectionPos.asLong(2, 3, 4)

    private fun requestedSection(sections: TerrainSections): TerrainSections.Section {
        sections.refresh(key, onlyAir = false)
        val section = requireNotNull(sections.section(key))
        assertEquals(SectionState.PROXY, section.state)
        sections.requestHit(section.slot, sections.sceneRevision)
        assertEquals(SectionState.REQUESTED, section.state)
        return section
    }

    private fun TerrainSections.deliver(request: Long, packet: SectionBuildPacket?) {
        post(MeshResult(key, request, packet))
        acceptResults()
    }

    private fun emptyMesh() = packSectionBuild(key, PackedTriangles.EMPTY)

    @Test
    fun admissionReservesPacketSpaceIndependentlyOfFreePacks() {
        assertEquals(5, sectionRequestCapacity(freePacks = 5, poolCapacity = 8, meshing = 3, ready = 0))
        assertEquals(3, sectionRequestCapacity(freePacks = 5, poolCapacity = 8, meshing = 3, ready = 2))
        assertEquals(1, sectionRequestCapacity(freePacks = 5, poolCapacity = 8, meshing = 5, ready = 2))
        assertEquals(3, sectionRequestCapacity(freePacks = 3, poolCapacity = 8, meshing = 1, ready = 0))
        assertEquals(0, sectionRequestCapacity(freePacks = 5, poolCapacity = 8, meshing = 5, ready = 3))
    }

    @Test
    fun requestSelectionRetainsOnlyTheNearestEligibleSections() {
        val center = SectionPos.asLong(0, 0, 0)
        val unloaded = SectionPos.asLong(1, 0, 0)
        val near = SectionPos.asLong(-2, 0, 0)
        val next = SectionPos.asLong(3, 0, 0)
        val far = SectionPos.asLong(12, 0, 0)
        val queue = LongArrayList(longArrayOf(far, next, unloaded, near, center))
        val selected = nearestSectionRequests(queue.iterator(), Vec3.ZERO, 2) { it != unloaded }

        assertContentEquals(longArrayOf(center, near), selected)
    }

    @Test
    fun packetBytesMoveFromInboxToReadyWithoutBeingCountedTwice() {
        val sections = TerrainSections()
        val section = requestedSection(sections)
        val attrs = IntArray(TriangleRecord.UINTS)
        val vertices = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f)
        val packet = SectionBuildPacket(key, attrs, PreparedBlas(vertices, listOf(BlasGeometry(1, true))),
            BlasSizing.EMPTY, OpacityMicromapData.EMPTY, IntArray(0))
        val bytes = attrs.size * Int.SIZE_BYTES.toLong() + vertices.size * Float.SIZE_BYTES.toLong()

        sections.post(MeshResult(key, section.request, packet))
        assertEquals(bytes, sections.queuedPacketBytes())
        sections.acceptResults()
        assertEquals(bytes, sections.queuedPacketBytes())
        sections.refresh(key, onlyAir = true)
        assertEquals(0L, sections.queuedPacketBytes())
    }

    @Test
    fun hitRequestsAProxyAndItsMeshLands() {
        val sections = TerrainSections()
        val section = requestedSection(sections)
        sections.deliver(section.request, emptyMesh())
        assertEquals(listOf(section), sections.readySections(Vec3.ZERO))
        sections.land(section, null)
        assertEquals(SectionState.EMPTY, section.state)
        assertEquals(emptyList(), sections.readySections(Vec3.ZERO))
    }

    @Test
    fun editDuringMeshingDiscardsTheStaleResult() {
        val sections = TerrainSections()
        val section = requestedSection(sections)
        val stale = section.request
        sections.markSectionEdited(key, onlyAir = false)
        assertNotEquals(stale, section.request)
        sections.deliver(stale, emptyMesh())
        assertEquals(SectionState.REQUESTED, section.state)
        assertEquals(emptyList(), sections.readySections(Vec3.ZERO))
        assertEquals(emptyList(), sections.takeLandedEdits())
        sections.deliver(section.request, emptyMesh())
        sections.land(section, null)
        assertEquals(listOf(key), sections.takeLandedEdits())
    }

    @Test
    fun failedMeshReturnsToProxyUntilTheNextHit() {
        val sections = TerrainSections()
        val section = requestedSection(sections)
        sections.deliver(section.request, null)
        assertEquals(SectionState.PROXY, section.state)
        sections.requestHit(section.slot, sections.sceneRevision)
        assertEquals(SectionState.REQUESTED, section.state)
    }

    @Test
    fun clearedSectionIgnoresItsLateResultAndFreesItsSlot() {
        val sections = TerrainSections()
        val section = requestedSection(sections)
        val slot = section.slot
        val revision = sections.sceneRevision
        sections.markSectionEdited(key, onlyAir = true)
        assertNull(sections.section(key))
        sections.deliver(section.request, emptyMesh())
        assertEquals(emptyList(), sections.readySections(Vec3.ZERO))
        sections.refresh(key, onlyAir = false)
        val replacement = requireNotNull(sections.section(key))
        assertEquals(slot, replacement.slot)
        sections.requestHit(slot, revision)
        assertEquals(SectionState.PROXY, replacement.state)
    }

    @Test
    fun enclosedSectionsStayOutOfTheTlasUntilTheCameraOrAirExposesThem() {
        val sections = enclosedSection()
        val center = requireNotNull(sections.section(key))
        assertEquals(SectionState.DORMANT, center.state)
        assertEquals(Direction.entries.size, sections.instanceCount)

        sections.moveCamera(key)
        assertEquals(SectionState.PROXY, center.state)
        sections.requestHit(center.slot, sections.sceneRevision)
        assertEquals(SectionState.REQUESTED, center.state)
        val stale = center.request
        sections.moveCamera(SectionPos.offset(key, Direction.UP))
        sections.deliver(stale, emptyMesh())
        assertEquals(SectionState.DORMANT, center.state)
        assertEquals(emptyList(), sections.readySections(Vec3.ZERO))

        sections.refresh(SectionPos.offset(key, Direction.UP), onlyAir = true)
        assertEquals(SectionState.PROXY, center.state)
        assertTrue(center.slot in 0 until sections.instanceCount)
    }

    @Test
    fun landingAnEmptyMeshOpensTheNextSectionAndShrinksTheTlas() {
        val sections = enclosedSection()
        val upper = requireNotNull(sections.section(SectionPos.offset(key, Direction.UP)))
        sections.requestHit(upper.slot, sections.sceneRevision)
        sections.post(MeshResult(upper.key, upper.request, packSectionBuild(upper.key, PackedTriangles.EMPTY)))
        sections.acceptResults()
        sections.land(upper, null)
        assertEquals(SectionState.EMPTY, upper.state)
        assertEquals(Direction.entries.size - 1, sections.instanceCount)
        sections.refreshLandedFrontier()
        assertEquals(SectionState.PROXY, sections.sectionState(key))
    }

    @Test
    fun compactedSlotRejectsFeedbackFromItsPreviousOccupant() {
        val sections = TerrainSections()
        val other = SectionPos.offset(key, Direction.EAST)
        sections.refresh(key, onlyAir = false)
        sections.refresh(other, onlyAir = false)
        val revision = sections.sceneRevision
        sections.refresh(key, onlyAir = true)
        val moved = requireNotNull(sections.section(other))
        assertEquals(0, moved.slot)
        sections.requestHit(moved.slot, revision)
        assertEquals(SectionState.PROXY, moved.state)
        sections.requestHit(moved.slot, sections.sceneRevision)
        assertEquals(SectionState.REQUESTED, moved.state)
    }

    private fun enclosedSection() = TerrainSections().apply {
        refresh(key, onlyAir = false)
        for (direction in Direction.entries) refresh(SectionPos.offset(key, direction), onlyAir = false)
    }
}

private val fixtureEntityIds = java.util.concurrent.atomic.AtomicInteger()

internal fun captureFixtureEntity(x: Double, y: Double, z: Double): Marker {
    val unsafeField = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe")
    unsafeField.isAccessible = true
    val unsafe = unsafeField.get(null) as sun.misc.Unsafe
    val level = unsafe.allocateInstance(ClientLevel::class.java) as ClientLevel
    return Marker(EntityTypes.MARKER, level).apply {
        setId(fixtureEntityIds.incrementAndGet())
        setPosRaw(x, y, z)
    }
}
