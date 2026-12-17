package me.snowmii.lumina.engine.accel.terrain

import it.unimi.dsi.fastutil.longs.LongArrayList
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
        for (meshing in 0..8) for (ready in 0..8 - meshing) for (free in 0..8) {
            val capacity = sectionRequestCapacity(freePacks = free, poolCapacity = 8, meshing = meshing, ready = ready)
            assertTrue(capacity in 0..free, "free=$free meshing=$meshing ready=$ready")
            assertTrue(meshing + ready + capacity <= 8, "free=$free meshing=$meshing ready=$ready")
        }
    }

    @Test
    fun selectNearestRequestsPicksClosestEligibleSections() {
        val center = SectionPos.asLong(0, 0, 0)
        val unloaded = SectionPos.asLong(1, 0, 0)
        val near = SectionPos.asLong(-2, 0, 0)
        val next = SectionPos.asLong(3, 0, 0)
        val far = SectionPos.asLong(12, 0, 0)
        val queue = LongArrayList(longArrayOf(far, next, unloaded, near, center))
        val selected = selectNearestRequests(queue.longIterator(), 0, 0, 0, 2) { it != unloaded }.toSet()

        assertEquals(setOf(center, near), selected)
    }

    @Test
    fun everyPacketTheTableDropsIsClosed() {
        val sections = TerrainSections()
        val section = requestedSection(sections)
        val stale = section.request
        val replaced = emptyMesh()
        sections.deliver(stale, replaced)
        sections.markSectionEdited(key, onlyAir = false)
        assertTrue(replaced.closed, "a re-request drops the ready packet")

        val late = emptyMesh()
        sections.deliver(stale, late)
        assertTrue(late.closed, "a stale result is dropped on arrival")

        val removed = emptyMesh()
        sections.deliver(section.request, removed)
        sections.refresh(key, onlyAir = true)
        assertTrue(removed.closed, "a removed section drops its packet")

        val orphan = emptyMesh()
        sections.deliver(section.request, orphan)
        assertTrue(orphan.closed, "a result for a missing section is dropped")
    }

    @Test
    fun hitRequestsAProxyAndItsMeshLands() {
        val sections = TerrainSections()
        val section = requestedSection(sections)
        sections.deliver(section.request, emptyMesh())
        assertEquals(listOf(section), sections.readySections())
        sections.land(section, null)
        assertEquals(SectionState.EMPTY, section.state)
        assertEquals(emptyList(), sections.readySections())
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
        assertEquals(emptyList(), sections.readySections())
        sections.deliver(section.request, emptyMesh())
        sections.land(section, null)
    }

    @Test
    fun onlyAnEditedMeshReportsTheSectionAsEdited() {
        val sections = TerrainSections()
        val section = requestedSection(sections)
        sections.deliver(section.request, emptyMesh())
        sections.land(section, null)
        assertEquals(emptySet(), sections.editedSections)
        sections.markSectionEdited(key, onlyAir = false)
        sections.deliver(section.request, emptyMesh())
        sections.land(section, null)
        assertEquals(setOf(key), sections.editedSections)
    }

    @Test
    fun editingAnAirOnlySectionReportsItAsEditedWhenBuilt() {
        val sections = TerrainSections()
        sections.refresh(key, onlyAir = true)
        assertNull(sections.section(key))
        sections.markSectionEdited(key, onlyAir = false)
        val section = requireNotNull(sections.section(key))
        sections.requestHit(section.slot, sections.sceneRevision)
        sections.deliver(section.request, emptyMesh())
        sections.land(section, null)
        assertEquals(setOf(key), sections.editedSections)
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
        assertEquals(emptyList(), sections.readySections())
        sections.refresh(key, onlyAir = false)
        val replacement = requireNotNull(sections.section(key))
        assertEquals(slot, replacement.slot)
        sections.requestHit(slot, revision)
        assertEquals(SectionState.PROXY, replacement.state)
    }

    @Test
    fun landingAnEmptyMeshKeepsItsSlotWithoutChangingLayout() {
        val sections = TerrainSections()
        val section = requestedSection(sections)
        val slot = section.slot
        sections.layoutChanged = false
        sections.deliver(section.request, emptyMesh())
        sections.land(section, null)
        assertEquals(SectionState.EMPTY, section.state)
        assertEquals(slot, section.slot)
        assertEquals(1, sections.instanceCount)
        assertFalse(sections.layoutChanged)
        assertTrue(sections.changed[slot])
    }

    @Test
    fun aRayHitOnAnUnseenSectionReportsItAndItsNeighboursAsNewlySeen() {
        val sections = TerrainSections()
        sections.refresh(key, onlyAir = false)
        sections.beginRayVisibilityReadback()
        sections.requestHit(requireNotNull(sections.section(key)).slot, sections.sceneRevision)
        assertTrue(key in sections.newlySeen)
        for (dir in Direction.entries) assertTrue(SectionPos.offset(key, dir) in sections.newlySeen)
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

    @Test
    fun reachableSectionsIncludeCameraNeighboursAndExcludeDistantSections() {
        val sections = TerrainSections()
        val cam = SectionPos.asLong(0, 3, 0)
        val distant = SectionPos.asLong(10, 3, 10)
        sections.refresh(cam, onlyAir = false)
        sections.refresh(distant, onlyAir = false)
        sections.moveCamera(cam)

        val camSection = requireNotNull(sections.section(cam))
        sections.requestHit(camSection.slot, sections.sceneRevision)
        sections.post(MeshResult(cam, camSection.request, packSectionBuild(cam, PackedTriangles.EMPTY)))
        sections.acceptResults()
        sections.land(camSection, null)

        assertTrue(sections.isSectionReachable(cam))
        assertTrue(sections.isSectionReachable(SectionPos.offset(cam, Direction.EAST)))
        assertFalse(sections.isSectionReachable(distant))
    }

    @Test
    fun `block on a section corner touches the three neighbours it borders`() {
        val touched = sectionsTouchedBy(BlockPos(0, 0, 0)).toSet()
        assertEquals(
            setOf(
                SectionPos.asLong(0, 0, 0), SectionPos.asLong(-1, 0, 0),
                SectionPos.asLong(0, -1, 0), SectionPos.asLong(0, 0, -1),
            ),
            touched,
        )
    }

    @Test
    fun `block inside a section touches only that section`() {
        assertEquals(listOf(SectionPos.asLong(0, 0, 0)), sectionsTouchedBy(BlockPos(5, 6, 7)))
    }
}
