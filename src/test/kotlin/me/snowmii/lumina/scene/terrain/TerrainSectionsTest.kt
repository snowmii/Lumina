package me.snowmii.lumina.scene.terrain

import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import me.snowmii.lumina.scene.BuiltBlas
import me.snowmii.lumina.scene.NoOpLightSink
import me.snowmii.lumina.scene.StaticBlas
import me.snowmii.lumina.scene.TerrainLayout
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.world.level.ChunkPos
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TerrainSectionsTest {
    private data class RowView(
        val blockX: Int,
        val blockY: Int,
        val blockZ: Int,
        val geomBase: Int,
        val mask: Int,
        val blasAddress: Long,
        val geomCount: Int,
    )

    private fun solidBlas(deviceAddress: Long = 101L) =
        StaticBlas(BuiltBlas(0, deviceAddress, 0, emptyList()), 55L, 1, 0, 0, 1, true, false, 0, false, emptyList())

    private fun readRow(sections: TerrainSections, slot: Int, proxyAddress: Long = 77L): RowView {
        val buf = ByteBuffer.allocate(TerrainLayout.SLOT_ROW_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        sections.writeSlotRow(slot, proxyAddress, buf)
        buf.flip()
        val bx = buf.int
        val by = buf.int
        val bz = buf.int
        val customAndMask = buf.int
        val blasAddr = buf.long
        val geomCount = buf.int
        return RowView(
            bx, by, bz,
            customAndMask and TerrainLayout.CUSTOM_INDEX_GEOM_MASK,
            (customAndMask ushr 24) and 0xFF,
            blasAddr,
            geomCount,
        )
    }

    private fun distance(key: Long) = SectionPos.x(key) * SectionPos.x(key) + SectionPos.y(key) * SectionPos.y(key) +
        SectionPos.z(key) * SectionPos.z(key)

    @Test
    fun picksTheNearestEligibleSectionsNearestFirst() {
        val random = Random(1)
        val pending = LongOpenHashSet()
        repeat(2000) { pending.add(SectionPos.asLong(random.nextInt(-20, 20), random.nextInt(-8, 8), random.nextInt(-20, 20))) }
        val eligible = { key: Long -> SectionPos.x(key) % 3 != 0 }
        for (limit in listOf(0, 1, 16, 5000)) {
            val picked = nearestSections(pending.iterator(), 0, 0, 0, limit, eligible)
            assertEquals(pending.filter(eligible).map(::distance).sorted().take(limit), picked.map(::distance))
            assertEquals(picked.size, picked.filter(eligible).distinct().size)
        }
    }

    @Test
    fun unloadingAColumnForgetsOnlyItsOwnSections() {
        val sections = TerrainSections(NoOpLightSink)
        val gone = SectionPos.asLong(3, 0, -2)
        val waiting = SectionPos.asLong(3, 1, -2)
        val kept = SectionPos.asLong(4, 0, -2)
        for (key in listOf(gone, waiting, kept)) sections.load(key, onlyAir = false)
        for (key in listOf(gone, kept)) {
            sections.takeRequestToken(key); sections.install(key, null, 0)
        }
        sections.unloadColumn(ChunkPos(3, -2), -4..19)
        assertEquals(setOf(kept), sections.sections.keys.toSet())
        assertEquals(0, sections.nextToMesh(0, 0, 0, 16) { true }.size)
    }

    @Test
    fun editedSectionKeepsItsGeometryAndSlotWithoutRebuildingTopology() {
        val sections = TerrainSections(NoOpLightSink)
        val key = SectionPos.asLong(0, 0, 0)
        val old = solidBlas(deviceAddress = 333L)
        sections.load(key, onlyAir = false)
        val loadedTopology = sections.topologyRevision
        assertTrue(sections.hasProxies)
        assertEquals(RowView(0, 0, 0, 0, TerrainLayout.INSTANCE_MASK_PROXY, 77L, 0), readRow(sections, 0))

        val first = sections.takeRequestToken(key)
        sections.clearDirtySlots()
        sections.install(key, old, 0)
        assertFalse(sections.hasProxies)
        assertEquals(loadedTopology, sections.topologyRevision)
        assertEquals(1, sections.dirtySlotCount())
        assertEquals(RowView(0, 0, 0, 0, TerrainLayout.INSTANCE_MASK_OPAQUE, 333L, 1), readRow(sections, 0))

        sections.markDirty(BlockPos(8, 8, 8))
        val second = sections.takeRequestToken(key)
        assertFalse(sections.hasProxies)
        assertEquals(setOf(key), sections.builtKeys.toSet())
        assertEquals(RowView(0, 0, 0, 0, TerrainLayout.INSTANCE_MASK_OPAQUE, 333L, 1), readRow(sections, 0))
        assertEquals(false, sections.isCurrent(MeshResult(key, first, null, emptyList())))
        assertEquals(true, sections.isCurrent(MeshResult(key, second, null, emptyList())))

        sections.clearDirtySlots()
        assertEquals(old, sections.install(key, null, 0))
        assertEquals(loadedTopology, sections.topologyRevision)
        assertEquals(1, sections.dirtySlotCount())
        assertEquals(RowView(0, 0, 0, 0, 0, 77L, 0), readRow(sections, 0))
    }

    @Test
    fun changingWhatMeshesContainRebuildsFinishedAndUnfinishedSections() {
        val sections = TerrainSections(NoOpLightSink)
        val built = SectionPos.asLong(1, 0, 0)
        val meshing = SectionPos.asLong(2, 0, 0)
        val waiting = SectionPos.asLong(3, 0, 0)
        val air = SectionPos.asLong(4, 0, 0)
        for (key in listOf(built, meshing, waiting)) sections.load(key, onlyAir = false)
        sections.load(air, onlyAir = true)
        for (key in listOf(built, meshing)) sections.takeRequestToken(key)
        sections.install(built, solidBlas(), 0)

        sections.remeshAll()
        assertEquals(listOf(built, meshing), sections.nextToMesh(0, 0, 0, 16) { true }.toList())
        assertEquals(setOf(built), sections.builtKeys.toSet())
    }

    @Test
    fun onlySectionsRaysHitAreMeshedEvenWhenHiddenOnesChange() {
        val sections = TerrainSections(NoOpLightSink)
        val hidden = SectionPos.asLong(1, 0, 0)
        val visible = SectionPos.asLong(9, 0, 0)
        val air = SectionPos.asLong(0, 9, 0)
        for (key in listOf(hidden, visible)) sections.load(key, onlyAir = false)
        sections.load(air, onlyAir = true)
        assertEquals(2, sections.slotCount)
        sections.markDirty(BlockPos(16 + 8, 8, 8))
        assertEquals(0, sections.nextToMesh(0, 0, 0, 16) { true }.size)
        sections.rayHitSlot(1)
        assertEquals(listOf(visible), sections.nextToMesh(0, 0, 0, 16) { true }.toList())

        sections.markDirty(BlockPos(8, 9 * 16 + 8, 8))
        assertEquals(2, sections.slotCount)
        assertTrue(air in sections.nextToMesh(0, 0, 0, 16) { true })

        val beforeAirSolid = sections.topologyRevision
        sections.takeRequestToken(air)
        sections.install(air, solidBlas(deviceAddress = 444L), 0)
        assertEquals(3, sections.slotCount)
        assertEquals(beforeAirSolid + 1, sections.topologyRevision)
        assertEquals(RowView(0, 144, 0, 2 * TerrainSections.GEOMETRIES_PER_TERRAIN_SLOT, TerrainLayout.INSTANCE_MASK_OPAQUE, 444L, 1), readRow(sections, 2))
    }

    @Test
    fun recyclesUnloadedSlotsAndDirtiesOnlyCompactedSlot() {
        val sections = TerrainSections(NoOpLightSink)
        val s0 = SectionPos.asLong(0, 0, 0)
        val s1 = SectionPos.asLong(1, 0, 0)
        val s2 = SectionPos.asLong(2, 0, 0)
        val s3 = SectionPos.asLong(5, 0, 0)
        for (key in listOf(s0, s1, s2)) sections.load(key, onlyAir = false)
        val b0 = solidBlas(100L)
        val b2 = solidBlas(200L)
        sections.takeRequestToken(s0); sections.install(s0, b0, 0)
        sections.takeRequestToken(s2); sections.install(s2, b2, 0)

        sections.unloadColumn(ChunkPos(1, 0), 0..0)
        assertEquals(RowView(0, 0, 0, 0, 0, 0L, 0), readRow(sections, 1))

        sections.load(s3, onlyAir = false)
        assertEquals(3, sections.slotCount)
        assertEquals(RowView(80, 0, 0, TerrainSections.GEOMETRIES_PER_TERRAIN_SLOT, TerrainLayout.INSTANCE_MASK_PROXY, 77L, 0), readRow(sections, 1))

        sections.clearDirtySlots()
        val topologyBeforeCompact = sections.topologyRevision
        b2.built = BuiltBlas(0, 999L, 0, emptyList())
        sections.onBlasCompacted(b2.ownerKey, b2)
        assertEquals(topologyBeforeCompact, sections.topologyRevision)
        val runs = ArrayList<Pair<Int, Int>>()
        sections.forEachDirtyRun { first, count -> runs += first to count }
        assertEquals(listOf(2 to 1), runs)
        assertEquals(999L, readRow(sections, 2).blasAddress)
    }
}
