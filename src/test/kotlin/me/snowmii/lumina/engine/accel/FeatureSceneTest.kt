package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.geometry.DirectFeatureMesh
import me.snowmii.lumina.engine.geometry.DirectFeatureSink
import me.snowmii.lumina.engine.geometry.TriangleRecord
import me.snowmii.lumina.engine.geometry.captureChestModel
import net.minecraft.SharedConstants
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.server.Bootstrap
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.decoration.ArmorStand
import net.minecraft.world.entity.decoration.ItemFrame
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.ChestBlock
import net.minecraft.world.level.block.entity.ChestBlockEntity
import net.minecraft.world.level.saveddata.maps.MapId
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class FeatureSceneTest {
    private val origin = SectionPos.asLong(BlockPos.ZERO)
    private val chestTexture = 2
    private val replacementTexture = 3

    @Test
    fun chestFixesOnceALaterTickReproducesItsMeshAndWakesOnItsEvent() {
        val scene = FeatureScene()
        val chest = chestAt(BlockPos.ZERO)
        val closed = captureChestModel(chestTexture)
        var mesh = closed
        var captures = 0

        fun render(gameTime: Long) = scene.updateBlockEntity(chest, gameTime, visible = true) {
            captures++
            if (mesh == it) it else mesh
        }

        repeat(SharedConstants.TICKS_PER_SECOND) { render(0L) }
        assertEquals(0, scene.fixedOwnerCount)
        assertEquals(triangleCount(closed), triangleCount(worldPacket(scene)))
        val cachedRevision = scene.worldRevision

        render(1L)
        assertEquals(1, scene.fixedOwnerCount)
        assertEquals(cachedRevision, scene.worldRevision)
        assertEquals(triangleCount(closed), triangleCount(worldPacket(scene)))

        val fixedCaptures = captures
        render(2L)
        assertEquals(fixedCaptures, captures)
        assertEquals(cachedRevision, scene.worldRevision)

        mesh = openChest(scene, chest)
        assertNotEquals(closed, mesh)
        render(2L)
        assertEquals(fixedCaptures + 1, captures)
        assertEquals(0, scene.fixedOwnerCount)
        assertTrue(scene.worldRevision > cachedRevision)
        val expected = FeatureGeometryGroups().apply { addMesh(mesh, origin) }.pack(origin)
        assertContentEquals(vertices(assertNotNull(expected)), vertices(assertNotNull(worldPacket(scene))))
    }

    @Test
    fun worldPacketKeepsOwnersAcrossSectionsAndRemovesOnlyTheHiddenOwner() {
        val scene = FeatureScene()
        val near = listOf(chestAt(BlockPos.ZERO), chestAt(BlockPos(1, 0, 0)))
        val far = chestAt(BlockPos(SectionPos.SECTION_SIZE, 0, 0))
        val mesh = captureChestModel(chestTexture)
        val chests = near + listOf(far)
        for (tick in 0L..1L) for (chest in chests) scene.updateBlockEntity(chest, tick, visible = true) { mesh }
        assertEquals(3, scene.fixedOwnerCount)
        val expected = FeatureGeometryGroups().apply {
            for (chest in chests) addMesh(mesh, chest.blockPos.x, chest.blockPos.y, chest.blockPos.z)
        }.pack(origin)
        assertContentEquals(vertices(assertNotNull(expected)), vertices(assertNotNull(worldPacket(scene))))

        val before = scene.worldRevision
        scene.markBlockEntityDirty(near[0])
        scene.updateBlockEntity(near[0], 2L, visible = true) { mesh }
        assertEquals(before, scene.worldRevision)
        scene.updateBlockEntity(near[0], 3L, visible = false) { error("Hidden owner recaptured") }
        assertTrue(scene.worldRevision > before)
        assertEquals(2 * triangleCount(mesh), triangleCount(worldPacket(scene)))
    }

    @Test
    fun volatileCaptureNeverFixes() {
        val scene = FeatureScene()
        val chest = chestAt(BlockPos.ZERO)
        val mesh = captureChestModel(chestTexture)
        for (tick in 0L..SharedConstants.TICKS_PER_SECOND) {
            scene.updateBlockEntity(chest, tick, visible = true, volatile = true) { mesh }
        }
        assertEquals(0, scene.fixedOwnerCount)
        assertEquals(triangleCount(mesh), triangleCount(worldPacket(scene)))
    }

    @Test
    fun entityEventWakesAFixedOwnerWithoutPoseChange() {
        bootstrap()
        val scene = FeatureScene()
        val entity = captureFixtureEntity(0.0, 0.0, 0.0)
        val first = captureChestModel(chestTexture)
        val changed = captureChestModel(replacementTexture)
        for (tick in 0L..1L) scene.updateEntity(entity, origin, tick) { it ?: first }
        assertEquals(1, scene.fixedOwnerCount)
        scene.updateEntity(entity, origin, 2L) { error("Fixed entity was recaptured") }

        scene.markEntityDirty(entity.id)
        scene.updateEntity(entity, origin, 2L) { previous ->
            assertSame(first, previous)
            changed
        }
        assertEquals(0, scene.fixedOwnerCount)
        assertEquals(replacementTexture, stagedTexture(assertNotNull(worldPacket(scene))))
    }

    @Test
    fun fixedLivingEntityWakesOnRotationOrMovement() {
        bootstrap()
        val level = captureFixtureEntity(0.0, 0.0, 0.0).level()
        val scene = FeatureScene()
        val living = ArmorStand(EntityTypes.ARMOR_STAND, level).apply { setId(10) }
        val mesh = captureChestModel(chestTexture)
        var tick = 0L
        var captures = 0

        fun fix() {
            repeat(2) { scene.updateEntity(living, origin, tick++) { captures++; mesh } }
            assertEquals(1, scene.fixedOwnerCount)
        }

        fix()
        val fixedCaptures = captures
        scene.updateEntity(living, origin, tick) { error("Fixed living entity recaptured") }

        living.yHeadRot = 45f
        scene.updateEntity(living, origin, tick) { captures++; mesh }
        assertEquals(fixedCaptures + 1, captures)
        assertEquals(0, scene.fixedOwnerCount)

        fix()
        living.setPosRaw(1.5, 0.0, 0.0)
        scene.updateEntity(living, origin, tick) { mesh }
        assertEquals(0, scene.fixedOwnerCount)
    }

    @Test
    fun emptyOwnerFixesWithoutGeometryAndMapUpdateWakesItsFrame() {
        bootstrap()
        val level = captureFixtureEntity(0.0, 0.0, 0.0).level()
        val scene = FeatureScene()
        val stand = ArmorStand(EntityTypes.ARMOR_STAND, level).apply { setId(1) }
        for (tick in 0L..1L) scene.updateEntity(stand, origin, tick) { null }
        scene.updateEntity(stand, origin, 2L) { error("Fixed empty owner recaptured") }
        assertNull(worldPacket(scene))
        scene.markEntityDirty(stand.id)
        val mesh = captureChestModel(chestTexture)
        scene.updateEntity(stand, origin, 2L) { mesh }
        assertEquals(mesh.triangleCount, worldPacket(scene)?.triangleCount)

        val frame = object : ItemFrame(EntityTypes.ITEM_FRAME, level) {
            override fun getFramedMapId(stack: ItemStack): MapId = MapId(42)
        }.apply { setId(2) }
        for (tick in 0L..1L) scene.updateEntity(frame, origin, tick) { mesh }
        scene.updateEntity(frame, origin, 2L) { error("Fixed map frame recaptured") }
        scene.markMapFramesDirty(MapId(7))
        scene.updateEntity(frame, origin, 2L) { error("Unrelated map woke the frame") }

        scene.markMapFramesDirty(MapId(42))
        var recaptured = false
        scene.updateEntity(frame, origin, 2L) { recaptured = true; mesh }
        assertTrue(recaptured)
    }

    @Test
    fun closedTextureForgetsItsCapture() {
        val scene = FeatureScene()
        val chest = chestAt(BlockPos.ZERO)
        val first = captureChestModel(chestTexture)
        for (tick in 0L..1L) scene.updateBlockEntity(chest, tick, visible = true) { it ?: first }
        assertEquals(1, scene.fixedOwnerCount)

        scene.invalidateTextures(intArrayOf(replacementTexture))
        assertEquals(1, scene.fixedOwnerCount)

        scene.invalidateTextures(intArrayOf(chestTexture))
        assertEquals(0, scene.fixedOwnerCount)
        assertNull(worldPacket(scene))
        val replacement = captureChestModel(replacementTexture)
        scene.updateBlockEntity(chest, 1L, visible = true) { previous ->
            assertNull(previous)
            replacement
        }
        assertEquals(replacementTexture, stagedTexture(assertNotNull(worldPacket(scene))))
    }

    private fun worldPacket(scene: FeatureScene): FeatureBuildPacket? =
        FeatureGeometryGroups().also(scene::appendWorld).pack(origin)

    private fun triangleCount(mesh: DirectFeatureMesh): Int = mesh.buckets.values.sumOf { it.quadCount * 2 + it.tailCount }

    private fun triangleCount(packet: FeatureBuildPacket?): Int = packet?.triangleCount ?: 0

    private fun vertices(packet: FeatureBuildPacket): FloatArray =
        java.nio.FloatBuffer.allocate((packet.vertexBytes / Float.SIZE_BYTES).toInt())
            .also(packet::writeVertices).array()

    private fun stagedTexture(packet: FeatureBuildPacket): Int {
        val records = java.nio.IntBuffer.allocate(Math.toIntExact(packet.recordBytes / Int.SIZE_BYTES))
        packet.writeRecords(records)
        return records.get(TriangleRecord.TANGENT_WORD) and DirectFeatureSink.MATERIAL_INDEX_MASK
    }

    private fun chestAt(pos: BlockPos): ChestBlockEntity {
        bootstrap()
        return ChestBlockEntity(pos, Blocks.CHEST.defaultBlockState())
    }

    private fun openChest(scene: FeatureScene, chest: ChestBlockEntity): DirectFeatureMesh {
        assertTrue(chest.triggerEvent(ChestBlock.EVENT_SET_OPEN_COUNT, 1))
        scene.markBlockEntityDirty(chest)
        val level = captureFixtureEntity(0.0, 0.0, 0.0).level()
        ChestBlockEntity.lidAnimateTick(level, chest.blockPos, chest.blockState, chest)
        return captureChestModel(chestTexture, chest.getOpenNess(1f))
    }

    private fun bootstrap() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
    }
}
