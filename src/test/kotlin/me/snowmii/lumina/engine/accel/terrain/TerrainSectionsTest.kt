package me.snowmii.lumina.engine.accel.terrain

import it.unimi.dsi.fastutil.longs.LongArrayList
import me.snowmii.lumina.engine.accel.BlasSizing
import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.engine.gi.SectionLights
import me.snowmii.lumina.engine.material.opacity.OpacityMicromapData
import net.minecraft.client.renderer.chunk.VisibilitySet
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos
import net.minecraft.world.phys.Vec3
import kotlin.test.Test
import kotlin.test.assertContentEquals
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
            BlasSizing.EMPTY, OpacityMicromapData.EMPTY, SectionLights.EMPTY)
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

    @Test
    fun sealedCeilingVisibilityBlocksProxiesAndEmptyAirAbove() {
        val sections = TerrainSections()
        val crypt = SectionPos.asLong(0, 3, 0)
        val above = SectionPos.asLong(0, 4, 0)
        sections.refresh(crypt, onlyAir = false)
        sections.refresh(above, onlyAir = false)
        for (dir in Direction.entries) {
            if (dir != Direction.DOWN) sections.refresh(SectionPos.offset(above, dir), onlyAir = false)
        }
        sections.moveCamera(crypt)

        val sealedTop = VisibilitySet().apply {
            for (from in Direction.entries) for (to in Direction.entries) {
                if (from != Direction.UP && to != Direction.UP) set(from, to, true)
            }
        }
        val cryptSection = requireNotNull(sections.section(crypt))
        sections.requestHit(cryptSection.slot, sections.sceneRevision)
        val packet = packSectionBuild(crypt, PackedTriangles.EMPTY, packVisibilitySet(sealedTop))
        sections.post(MeshResult(crypt, cryptSection.request, packet))
        sections.acceptResults()
        sections.land(cryptSection, null)
        sections.refreshLandedFrontier()

        assertEquals(SectionState.DORMANT, sections.sectionState(above))

        sections.refresh(above, onlyAir = true)
        assertFalse(sections.isFeatureReachable(4, 65, 4))
        assertTrue(sections.isFeatureReachable(20, 50, 4))
    }

    @Test
    fun reachableColumnsIncludeOpenNeighborsAndExcludeSealedOrDistantColumns() {
        val sections = TerrainSections()
        val cam = SectionPos.asLong(0, 3, 0)
        val distant = SectionPos.asLong(10, 3, 10)
        sections.refresh(cam, onlyAir = false)
        sections.refresh(distant, onlyAir = false)
        sections.moveCamera(cam)

        val eastOpenOnly = VisibilitySet().apply {
            set(Direction.EAST, Direction.WEST, false)
            set(Direction.EAST, Direction.UP, true)
        }
        val camSection = requireNotNull(sections.section(cam))
        sections.requestHit(camSection.slot, sections.sceneRevision)
        val packet = packSectionBuild(cam, PackedTriangles.EMPTY, packVisibilitySet(eastOpenOnly))
        sections.post(MeshResult(cam, camSection.request, packet))
        sections.acceptResults()
        sections.land(camSection, null)

        val visited = HashSet<Pair<Int, Int>>()
        sections.forEachReachableColumn { cx, cz -> visited.add(cx to cz) }

        assertTrue((0 to 0) in visited)
        assertTrue((1 to 0) in visited)
        assertFalse((-1 to 0) in visited)
        assertFalse((10 to 10) in visited)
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

    private fun enclosedSection() = TerrainSections().apply {
        refresh(key, onlyAir = false)
        for (direction in Direction.entries) refresh(SectionPos.offset(key, direction), onlyAir = false)
    }
}
