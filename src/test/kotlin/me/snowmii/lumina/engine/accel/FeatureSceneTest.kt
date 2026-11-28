package me.snowmii.lumina.engine.accel

import me.snowmii.lumina.engine.geometry.DirectFeatureMesh
import me.snowmii.lumina.engine.geometry.captureChestModel
import net.minecraft.SharedConstants
import net.minecraft.client.renderer.entity.state.ArmorStandRenderState
import net.minecraft.client.renderer.entity.state.AvatarRenderState
import net.minecraft.client.renderer.entity.state.BoatRenderState
import net.minecraft.client.renderer.entity.state.ItemFrameRenderState
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState
import net.minecraft.client.renderer.entity.state.MinecartRenderState
import net.minecraft.client.renderer.entity.state.MinecartTntRenderState
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.core.component.DataComponentMap
import net.minecraft.core.component.DataComponentPatch
import net.minecraft.core.component.DataComponents
import net.minecraft.server.Bootstrap
import net.minecraft.world.InteractionHand
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.decoration.ArmorStand
import net.minecraft.world.entity.decoration.ItemFrame
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.component.ResolvableProfile
import net.minecraft.world.item.component.SwingAnimation
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.ChestBlock
import net.minecraft.world.level.block.entity.ChestBlockEntity
import net.minecraft.world.level.block.entity.EnchantingTableBlockEntity
import net.minecraft.world.level.block.entity.HangingSignBlockEntity
import net.minecraft.world.level.block.entity.SignBlockEntity
import net.minecraft.world.level.block.entity.SkullBlockEntity
import net.minecraft.world.level.block.state.properties.ChestType
import net.minecraft.world.level.saveddata.maps.MapId
import java.util.concurrent.CompletableFuture
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class FeatureSceneTest {
    private val origin = SectionPos.asLong(BlockPos.ZERO)
    private val chestTexture = 2
    private val replacementTexture = 3
    private val settleTicks = SharedConstants.TICKS_PER_SECOND.toLong()

    @Test
    fun chestSettlesOnDistinctTicksAndWakesDuringTheNextCapture() {
        val scene = FeatureScene()
        val chest = chestAtOrigin()
        val closed = captureChestModel(chestTexture)
        var mesh = closed
        var captures = 0

        fun render(gameTime: Long) = scene.updateBlockEntity(chest, gameTime, visible = true, canSettle = true) {
            captures++
            if (mesh == it) it else mesh
        }

        repeat(SharedConstants.TICKS_PER_SECOND) { render(0L) }
        assertTrue(staticOwners(scene).isEmpty())
        assertEquals(triangleCount(closed), triangleCount(changingPacket(scene)))

        render(settleTicks)
        assertTrue(staticOwners(scene).isEmpty())
        val settledTick = 2 * settleTicks
        for (tick in (settleTicks + 1)..settledTick) render(tick)
        val committedOwners = staticOwners(scene)
        assertEquals(1, committedOwners.size)
        assertEquals(triangleCount(closed), triangleCount(changingPacket(scene)))
        assertNull(changingPacket(scene, committedOwners))

        val settledCaptures = captures
        val settledStaticRevision = scene.staticRevision
        render(settledTick)
        assertEquals(settledCaptures, captures)
        assertEquals(settledStaticRevision, scene.staticRevision)

        mesh = openChest(scene, chest)
        assertNotEquals(closed, mesh)
        render(settledTick)
        assertEquals(settledCaptures + 1, captures)
        assertTrue(staticOwners(scene).isEmpty())
        assertTrue(scene.staticRevision > settledStaticRevision)
        assertNull(changingPacket(scene, committedOwners))
        val actual = assertNotNull(changingPacket(scene))
        val expected = FeatureGeometryGroups().apply { addMesh(mesh, origin) }.pack(origin)
        assertContentEquals(vertices(assertNotNull(expected)), vertices(actual))
    }

    @Test
    fun oneChestEventWakesBothSettledHalves() {
        bootstrap()
        val scene = FeatureScene()
        val state = Blocks.CHEST.defaultBlockState()
        val leftState = state.setValue(ChestBlock.TYPE, ChestType.LEFT)
        val left = ChestBlockEntity(BlockPos.ZERO, leftState)
        val rightPos = left.blockPos.relative(ChestBlock.getConnectedDirection(leftState))
        val right = ChestBlockEntity(rightPos, state.setValue(ChestBlock.TYPE, ChestType.RIGHT))
        val halves = listOf(left, right)
        val captured = ArrayList<ChestBlockEntity>()
        var mesh = captureChestModel(chestTexture)

        fun render(tick: Long) {
            captured.clear()
            for (half in halves) {
                scene.updateBlockEntity(half, tick, visible = true, canSettle = true) { previous ->
                    captured.add(half)
                    if (mesh == previous) previous else mesh
                }
            }
        }

        for (tick in 0L..settleTicks) render(tick)
        val committed = staticOwners(scene)
        assertEquals(halves.size, committed.size)
        render(settleTicks)
        assertTrue(captured.isEmpty())

        mesh = openChest(scene, left)
        render(settleTicks)
        assertEquals(halves, captured)
        assertTrue(staticOwners(scene).isEmpty())
        assertNull(changingPacket(scene, committed))
        assertEquals(halves.size * triangleCount(mesh), triangleCount(changingPacket(scene)))
    }

    @Test
    fun entityPacketWakesASettledOwnerWithoutPositionChange() {
        bootstrap()
        val scene = FeatureScene()
        val entity = captureFixtureEntity(0.0, 0.0, 0.0)
        val first = captureChestModel(chestTexture)
        val changed = captureChestModel(replacementTexture)
        for (tick in 0L..settleTicks) {
            scene.updateEntity(entity, origin, tick) { it ?: first }
        }
        assertEquals(1, staticOwners(scene).size)
        scene.updateEntity(entity, origin, settleTicks) { error("Settled entity was recaptured") }

        scene.markEntityDirty(entity.id)
        scene.updateEntity(entity, origin, settleTicks) { previous ->
            assertSame(first, previous)
            changed
        }
        assertTrue(staticOwners(scene).isEmpty())
        assertEquals(replacementTexture, changingPacket(scene)?.textureIndices?.single())
    }

    @Test
    fun closedTextureEvictsItsCaptureBeforeItCanBePublishedAgain() {
        val scene = FeatureScene()
        val chest = chestAtOrigin()
        val first = captureChestModel(chestTexture)
        for (tick in 0L..settleTicks) {
            scene.updateBlockEntity(chest, tick, visible = true, canSettle = true) { it ?: first }
        }
        val committedOwners = staticOwners(scene)
        assertEquals(1, committedOwners.size)

        scene.invalidateTextures(intArrayOf(replacementTexture))
        assertEquals(committedOwners, staticOwners(scene))

        scene.invalidateTextures(intArrayOf(chestTexture))
        assertTrue(staticOwners(scene).isEmpty())
        assertNull(changingPacket(scene))
        val replacement = captureChestModel(replacementTexture)
        scene.updateBlockEntity(chest, settleTicks, visible = true, canSettle = true) { replacement }
        assertEquals(replacementTexture, changingPacket(scene)?.textureIndices?.single())
    }

    @Test
    fun continuousClientTickerKeepsACaptureChangingWhenIdle() {
        bootstrap()
        val scene = FeatureScene()
        val table = EnchantingTableBlockEntity(BlockPos.ZERO, Blocks.ENCHANTING_TABLE.defaultBlockState())
        val idleGeometry = captureChestModel(chestTexture)
        for (tick in 0L..settleTicks) {
            scene.updateBlockEntity(table, tick, visible = true, canSettle = false) { it ?: idleGeometry }
        }

        assertTrue(staticOwners(scene).isEmpty())
        assertEquals(triangleCount(idleGeometry), triangleCount(changingPacket(scene)))
    }

    @Test
    fun bothSignTypesSettleAndBlockEntityDataWakesThem() {
        bootstrap()
        val scene = FeatureScene()
        val level = captureFixtureEntity(0.0, 0.0, 0.0).level()
        val sign = SignBlockEntity(BlockPos.ZERO, Blocks.OAK_SIGN.defaultBlockState())
        val hanging = HangingSignBlockEntity(BlockPos.ZERO.above(), Blocks.OAK_HANGING_SIGN.defaultBlockState())
        val mesh = captureChestModel(chestTexture)
        for (owner in listOf(sign, hanging)) {
            val trackable = FeatureScene.canSettleBlockEntity(owner, level)
            assertTrue(trackable)
            for (tick in 0L..settleTicks) scene.updateBlockEntity(owner, tick, true, trackable) { mesh }
            scene.updateBlockEntity(owner, settleTicks + 1, true, trackable) { error("Settled sign recaptured") }
            scene.markBlockEntityDirty(owner)
            scene.updateBlockEntity(owner, settleTicks + 1, true, trackable) { assertNotNull(it) }
        }
    }

    @Test
    fun skullAndWornHeadWaitForSkinResolutionBeforeSettling() {
        bootstrap()
        val level = captureFixtureEntity(0.0, 0.0, 0.0).level()
        val scene = FeatureScene()
        val skull = SkullBlockEntity(BlockPos.ZERO, Blocks.PLAYER_HEAD.defaultBlockState())
        val profile = ResolvableProfile.createUnresolved("TextureFixture")
        skull.applyComponents(DataComponentMap.EMPTY, DataComponentPatch.builder().set(DataComponents.PROFILE, profile).build())
        assertEquals(profile, skull.ownerProfile)
        val stand = ArmorStand(EntityTypes.ARMOR_STAND, level).apply { setId(1) }
        val standState = ArmorStandRenderState().apply { wornHeadProfile = profile }
        val skullTrackable = FeatureScene.canSettleBlockEntity(skull, level)
        val standTrackable = FeatureScene.canSettleEntity(standState)
        assertTrue(skullTrackable)
        assertTrue(standTrackable)
        val fallback = captureChestModel(chestTexture)
        val skin = captureChestModel(replacementTexture)
        val future = CompletableFuture<DirectFeatureMesh>()
        fun render(tick: Long) {
            scene.updateBlockEntity(skull, tick, true, skullTrackable, skinResolved = future.isDone) { future.getNow(fallback) }
            scene.updateEntity(stand, origin, tick, standTrackable, skinResolved = future.isDone) { future.getNow(fallback) }
        }
        for (tick in 0L..2 * settleTicks) render(tick)
        assertTrue(staticOwners(scene).isEmpty())
        assertEquals(chestTexture, changingPacket(scene)?.textureIndices?.single())
        future.complete(skin)
        for (tick in (2 * settleTicks + 1)..(3 * settleTicks + 1)) render(tick)
        val groups = FeatureGeometryGroups()
        assertEquals(2, scene.staticGeometry(groups).size)
        assertEquals(replacementTexture, groups.pack(origin)?.textureIndices?.single())
    }

    @Test
    fun emptyArmorStandSettlesAndMapFrameCanSettleEvenWithAnimatedItemState() {
        bootstrap()
        val level = captureFixtureEntity(0.0, 0.0, 0.0).level()
        val scene = FeatureScene()
        val stand = ArmorStand(EntityTypes.ARMOR_STAND, level).apply { setId(1) }
        val trackable = FeatureScene.canSettleEntity(ArmorStandRenderState())
        for (tick in 0L..settleTicks) scene.updateEntity(stand, origin, tick, trackable) { null }
        scene.updateEntity(stand, origin, settleTicks + 1, trackable) { error("Settled empty owner recaptured") }
        assertTrue(staticOwners(scene).isEmpty())
        assertNull(changingPacket(scene))
        scene.markEntityDirty(stand.id)
        val mesh = captureChestModel(chestTexture)
        scene.updateEntity(stand, origin, settleTicks + 1, trackable) { mesh }
        assertEquals(mesh.triangleCount, changingPacket(scene)?.triangleCount)

        var framedMap: MapId? = null
        val frame = object : ItemFrame(EntityTypes.ITEM_FRAME, level) {
            override fun getFramedMapId(stack: ItemStack): MapId? = framedMap
        }.apply { setId(2) }
        val frameState = ItemFrameRenderState().apply {
            mapId = MapId(0)
            item.setAnimated()
        }
        val frameTrackable = FeatureScene.canSettleEntity(frameState)
        assertTrue(frameTrackable)
        for (tick in 0L..settleTicks) scene.updateEntity(frame, origin, tick, frameTrackable) { mesh }
        scene.updateEntity(frame, origin, settleTicks + 1, frameTrackable) { error("Settled map frame recaptured") }
        assertEquals(1, staticOwners(scene).size)

        framedMap = MapId(42)
        val updated = captureChestModel(replacementTexture)
        var recaptured = false
        scene.updateEntity(frame, origin, settleTicks + 1, frameTrackable) {
            recaptured = true
            updated
        }
        assertTrue(recaptured)
        for (tick in (settleTicks + 2)..(2 * settleTicks + 2)) scene.updateEntity(frame, origin, tick, frameTrackable) { updated }
        assertEquals(1, staticOwners(scene).size)

        scene.markMapFramesDirty(MapId(42))
        recaptured = false
        scene.updateEntity(frame, origin, 2 * settleTicks + 3, frameTrackable) {
            recaptured = true
            mesh
        }
        assertTrue(recaptured)
    }

    @Test
    fun motionlessLivingEntitySettlesAndWakesOnRotationMovementSwingOrDirty() {
        bootstrap()
        val level = captureFixtureEntity(0.0, 0.0, 0.0).level()
        val scene = FeatureScene()
        val living = ArmorStand(EntityTypes.ARMOR_STAND, level).apply { setId(10) }
        val idleAvatar = AvatarRenderState()
        assertTrue(FeatureScene.canSettleEntity(idleAvatar))
        assertTrue(FeatureScene.canSettleEntity(LivingEntityRenderState()))
        assertFalse(FeatureScene.canSettleEntity(AvatarRenderState().apply { isSpectator = true }))
        assertFalse(FeatureScene.canSettleEntity(LivingEntityRenderState().apply { walkAnimationSpeed = 0.5f }))
        assertFalse(FeatureScene.canSettleEntity(LivingEntityRenderState().apply { hasRedOverlay = true }))
        assertFalse(FeatureScene.canSettleEntity(AvatarRenderState().apply {
            currentSwing = LivingEntity.SwingDescription(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, 6)
        }))

        val first = captureChestModel(chestTexture)
        val rotated = captureChestModel(replacementTexture)
        var current = first
        var captures = 0
        var tick = 0L

        fun settle(): Set<Any> {
            for (i in 0L..settleTicks) {
                scene.updateEntity(living, origin, tick++, canSettle = true) { previous ->
                    captures++
                    if (previous == current) previous else current
                }
            }
            return staticOwners(scene)
        }

        assertEquals(1, settle().size)
        val settledCaptures = captures
        scene.updateEntity(living, origin, tick, canSettle = true) { error("Settled living entity recaptured") }
        assertEquals(settledCaptures, captures)

        living.yHeadRot = 45f
        current = rotated
        scene.updateEntity(living, origin, tick, canSettle = true) { previous ->
            captures++
            assertSame(first, previous)
            current
        }
        assertEquals(settledCaptures + 1, captures)
        assertTrue(staticOwners(scene).isEmpty())

        assertEquals(1, settle().size)
        living.setPosRaw(1.5, 0.0, 0.0)
        current = first
        scene.updateEntity(living, origin, tick, canSettle = true) { previous ->
            assertSame(rotated, previous)
            current
        }
        assertTrue(staticOwners(scene).isEmpty())

        assertEquals(1, settle().size)
        living.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false)
        current = rotated
        scene.updateEntity(living, origin, tick, canSettle = true) { previous ->
            assertSame(first, previous)
            current
        }
        assertTrue(staticOwners(scene).isEmpty())

        assertEquals(1, settle().size)
        scene.markEntityDirty(living.id)
        current = first
        scene.updateEntity(living, origin, tick, canSettle = true) { previous ->
            assertSame(rotated, previous)
            current
        }
        assertTrue(staticOwners(scene).isEmpty())
    }

    @Test
    fun stationaryVehiclesCanSettleUnlessDamagedOrPrimed() {
        assertTrue(FeatureScene.canSettleEntity(BoatRenderState()))
        assertFalse(FeatureScene.canSettleEntity(BoatRenderState().apply { hurtTime = 1f }))
        assertFalse(FeatureScene.canSettleEntity(BoatRenderState().apply { damageTime = 1f }))
        assertFalse(FeatureScene.canSettleEntity(BoatRenderState().apply { bubbleAngle = 0.5f }))
        assertTrue(FeatureScene.canSettleEntity(MinecartRenderState()))
        assertFalse(FeatureScene.canSettleEntity(MinecartRenderState().apply { hurtTime = 1f }))
        assertFalse(FeatureScene.canSettleEntity(MinecartRenderState().apply { damageTime = 1f }))
        assertTrue(FeatureScene.canSettleEntity(MinecartTntRenderState()))
        assertFalse(FeatureScene.canSettleEntity(MinecartTntRenderState().apply { fuseRemainingInTicks = 10f }))
    }

    private fun staticOwners(scene: FeatureScene): Set<Any> = scene.staticGeometry(FeatureGeometryGroups())

    private fun changingPacket(scene: FeatureScene, excludedOwners: Set<Any> = emptySet()): FeatureBuildPacket? {
        val groups = FeatureGeometryGroups()
        scene.changingGeometry(groups, excludedOwners)
        return groups.pack(origin)
    }

    private fun triangleCount(mesh: DirectFeatureMesh): Int = mesh.buckets.values.sumOf { it.quadCount * 2 + it.tailCount }

    private fun triangleCount(packet: FeatureBuildPacket?): Int = packet?.triangleCount ?: 0

    private fun vertices(packet: FeatureBuildPacket): FloatArray =
        java.nio.FloatBuffer.allocate((packet.vertexBytes / Float.SIZE_BYTES).toInt())
            .also(packet::writeVertices).array()

    private fun chestAtOrigin(): ChestBlockEntity {
        bootstrap()
        return ChestBlockEntity(BlockPos.ZERO, Blocks.CHEST.defaultBlockState())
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
