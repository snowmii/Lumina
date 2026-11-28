package me.snowmii.lumina.engine.accel

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import me.snowmii.lumina.FloatingTextMode
import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.debug.LuminaFrameProfiler
import me.snowmii.lumina.engine.geometry.DirectFeatureMesh
import me.snowmii.lumina.engine.geometry.DirectFeatureStream
import me.snowmii.lumina.engine.geometry.FeatureCapture
import me.snowmii.lumina.engine.geometry.capturesEntityGeometry
import me.snowmii.lumina.mixin.accessor.EntityRendererInvoker
import net.minecraft.SharedConstants
import net.minecraft.client.Camera
import net.minecraft.client.entity.ClientAvatarEntity
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.renderer.entity.ArmorStandRenderer
import net.minecraft.client.renderer.entity.EntityRenderDispatcher
import net.minecraft.client.renderer.entity.player.AvatarRenderer
import net.minecraft.client.player.AbstractClientPlayer
import net.minecraft.client.renderer.entity.state.ArmedEntityRenderState
import net.minecraft.client.renderer.entity.state.AvatarRenderState
import net.minecraft.client.renderer.entity.state.BoatRenderState
import net.minecraft.client.renderer.entity.state.DisplayEntityRenderState
import net.minecraft.client.renderer.entity.state.EntityRenderState
import net.minecraft.client.renderer.entity.state.ItemDisplayEntityRenderState
import net.minecraft.client.renderer.entity.state.ItemFrameRenderState
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState
import net.minecraft.client.renderer.entity.state.MinecartRenderState
import net.minecraft.client.renderer.entity.state.MinecartTntRenderState
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.core.component.DataComponents
import net.minecraft.util.Mth
import net.minecraft.world.entity.Display
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.decoration.ItemFrame
import net.minecraft.world.entity.player.Player
import net.minecraft.world.entity.player.PlayerSkin
import net.minecraft.world.item.component.ResolvableProfile
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.ChestBlock
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.entity.BlockEntityTypes
import net.minecraft.world.level.block.entity.SkullBlockEntity
import net.minecraft.world.level.block.state.properties.ChestType
import net.minecraft.world.level.chunk.EmptyLevelChunk
import net.minecraft.world.level.saveddata.maps.MapId

internal class FeatureScene {
    internal class FrameStats {
        var beTracked = 0
        var beVisible = 0
        var beStatic = 0
        var beCaptured = 0
        var beChanged = 0
        var beUnsettleable = 0
        var entTracked = 0
        var entExtracted = 0
        var entStatic = 0
        var entCaptured = 0
        var entChanged = 0
        var entUnsettleable = 0
        var staticOwners = 0
        var changingOwners = 0
        var particleTris = 0

        fun reset() {
            beTracked = 0
            beVisible = 0
            beStatic = 0
            beCaptured = 0
            beChanged = 0
            beUnsettleable = 0
            entTracked = 0
            entExtracted = 0
            entStatic = 0
            entCaptured = 0
            entChanged = 0
            entUnsettleable = 0
            staticOwners = 0
            changingOwners = 0
            particleTris = 0
        }
    }

    val stats = FrameStats()

    private enum class Representation { NONE, STATIC_EMPTY, STATIC, CHANGING, VIEWER }

    private open class Owner(val profileLabel: String) {
        var mesh: DirectFeatureMesh? = null
        var representation = Representation.NONE
        var dirty = true
        private var observedTick = 0L
        var stableTicks = 0
        var x = 0
        var y = 0
        var z = 0

        val settled: Boolean
            get() = representation == Representation.STATIC || representation == Representation.STATIC_EMPTY

        fun observe(meshChanged: Boolean, gameTime: Long, canSettle: Boolean): Boolean {
            if (dirty || meshChanged || !canSettle) {
                stableTicks = 0
                observedTick = gameTime
            } else if (observedTick != gameTime) {
                observedTick = gameTime
                stableTicks++
            }
            dirty = false
            return stableTicks >= SharedConstants.TICKS_PER_SECOND
        }

        fun append(groups: FeatureGeometryGroups) = groups.addMesh(mesh, x, y, z)
    }

    private class BlockOwner(val entity: BlockEntity) : Owner("BE:${entity.javaClass.simpleName}")

    private class EntityOwner(val entity: Entity) : Owner("Ent:${entity.javaClass.simpleName}") {
        var nameTagState: EntityRenderState? = null
        private var sourceX = entity.x
        private var sourceY = entity.y
        private var sourceZ = entity.z
        private var yRot = entity.yRot
        private var xRot = entity.xRot
        private var pose = entity.pose
        private var onFire = entity.isOnFire
        private var invisible = entity.isInvisible
        private var passengerCount = entity.passengers.size
        private var vehicle: Entity? = entity.vehicle
        private var yHeadRot = (entity as? LivingEntity)?.yHeadRot ?: 0f
        private var yBodyRot = (entity as? LivingEntity)?.yBodyRot ?: 0f
        private var walkSpeed = livingWalkSpeed(entity as? LivingEntity)
        private var swinging = (entity as? LivingEntity)?.isSwinging ?: false
        private var swingAnimation = (entity as? LivingEntity)?.getSwingAnimation(1f) ?: 0f
        private var hurtTime = (entity as? LivingEntity)?.hurtTime ?: 0
        private var deathTime = (entity as? LivingEntity)?.deathTime ?: 0
        private var shiftKeyDown = (entity as? LivingEntity)?.isShiftKeyDown ?: false
        private var sprinting = (entity as? LivingEntity)?.isSprinting ?: false
        private var swimming = (entity as? LivingEntity)?.isSwimming ?: false
        private var fallFlying = (entity as? LivingEntity)?.isFallFlying ?: false
        private var usingItem = (entity as? LivingEntity)?.isUsingItem ?: false
        private var skin: PlayerSkin? = (entity as? ClientAvatarEntity)?.skin
        var mapId: MapId? = null
            private set

        fun checkMap(next: MapId?) {
            if (mapId != next) dirty = true
            mapId = next
        }

        fun checkMovement() {
            val source = entity
            var changed = sourceX != source.x || sourceY != source.y || sourceZ != source.z ||
                yRot != source.yRot || xRot != source.xRot ||
                pose != source.pose || onFire != source.isOnFire || invisible != source.isInvisible ||
                passengerCount != source.passengers.size || vehicle !== source.vehicle
            if (source is LivingEntity) {
                val nextWalkSpeed = livingWalkSpeed(source)
                val nextSwinging = source.isSwinging
                val nextSwingAnimation = source.getSwingAnimation(1f)
                if (yHeadRot != source.yHeadRot || yBodyRot != source.yBodyRot ||
                    walkSpeed != nextWalkSpeed || swinging != nextSwinging || swingAnimation != nextSwingAnimation ||
                    hurtTime != source.hurtTime || deathTime != source.deathTime ||
                    shiftKeyDown != source.isShiftKeyDown || sprinting != source.isSprinting ||
                    swimming != source.isSwimming || fallFlying != source.isFallFlying ||
                    usingItem != source.isUsingItem) {
                    changed = true
                    yHeadRot = source.yHeadRot
                    yBodyRot = source.yBodyRot
                    walkSpeed = nextWalkSpeed
                    swinging = nextSwinging
                    swingAnimation = nextSwingAnimation
                    hurtTime = source.hurtTime
                    deathTime = source.deathTime
                    shiftKeyDown = source.isShiftKeyDown
                    sprinting = source.isSprinting
                    swimming = source.isSwimming
                    fallFlying = source.isFallFlying
                    usingItem = source.isUsingItem
                }
            }
            if (source is ClientAvatarEntity) {
                val nextSkin = source.skin
                if (skin != nextSkin) {
                    changed = true
                    skin = nextSkin
                }
            }
            if (source is ItemFrame) {
                val nextMap = source.getFramedMapId(source.item)
                if (mapId != nextMap) {
                    changed = true
                    mapId = nextMap
                }
            }
            if (!changed) return
            dirty = true
            sourceX = source.x
            sourceY = source.y
            sourceZ = source.z
            yRot = source.yRot
            xRot = source.xRot
            pose = source.pose
            onFire = source.isOnFire
            invisible = source.isInvisible
            passengerCount = source.passengers.size
            vehicle = source.vehicle
        }

        private fun livingWalkSpeed(living: LivingEntity?): Float =
            if (living != null && living.walkAnimation.isMoving) living.walkAnimation.speed() else 0f
    }

    private val blockColumns = Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockOwner>>()
    private val entities = Int2ObjectOpenHashMap<EntityOwner>()
    private val static = LinkedHashSet<Owner>()
    private val changing = LinkedHashSet<Owner>()
    private var viewer: Owner? = null
    private var changingStream = DirectFeatureStream()
    private var viewerStream = DirectFeatureStream()
    private var nextChangingStream = DirectFeatureStream()
    private var nextViewerStream = DirectFeatureStream()
    private var level: ClientLevel? = null

    var staticRevision = 0L
        private set
    var changingRevision = 0L
        private set
    var viewerRevision = 0L
        private set
    var textureEpoch = 0L
        private set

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
                clear(owner)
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
            for (owner in entry.value.values) clear(owner)
            columns.remove()
        }
    }

    private fun removeColumn(column: Long) {
        val tracked = blockColumns.remove(column) ?: return
        for (owner in tracked.values) clear(owner)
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
        if (previous != null) clear(previous)
        return BlockOwner(entity).also { owners.put(pos.asLong(), it) }
    }

    fun removeBlockEntity(pos: BlockPos) {
        val column = columnAt(pos)
        val owners = blockColumns[column] ?: return
        owners.remove(pos.asLong())?.let(::clear)
        if (owners.isEmpty()) blockColumns.remove(column)
    }

    fun markBlockEntityDirty(entity: BlockEntity) {
        val owner = blockOwnerAt(entity.blockPos) ?: return
        if (owner.entity === entity) markDirty(owner)
    }

    fun markBlockChanged(from: ClientLevel, pos: BlockPos) {
        if (from === level) blockOwnerAt(pos)?.let(::markDirty)
    }

    private fun blockOwnerAt(pos: BlockPos): BlockOwner? = blockColumns[columnAt(pos)]?.get(pos.asLong())

    private fun markDirty(owner: BlockOwner) {
        owner.dirty = true
        val entity = owner.entity
        val state = entity.blockState
        if (state.block is ChestBlock && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
            val connected = entity.blockPos.relative(ChestBlock.getConnectedDirection(state))
            val paired = blockOwnerAt(connected)
            if (paired?.entity?.blockState?.block === state.block) paired.dirty = true
        }
    }

    fun markEntityDirty(entityId: Int) {
        entities[entityId]?.dirty = true
    }

    fun markMapFramesDirty(mapId: MapId) {
        for (owner in entities.values) if (owner.mapId == mapId) owner.dirty = true
    }

    fun tryKeepSettledEntity(
        entity: Entity, camera: Camera, partialTicks: Float, dispatcher: EntityRenderDispatcher,
    ): Boolean {
        if (entity === camera.entity()) return false
        val owner = entities[entity.id] ?: return false
        if (owner.entity !== entity || !owner.settled || owner.dirty) return false
        if (entity is Display.TextDisplay && LuminaConfig.floatingTextMode == FloatingTextMode.RASTERIZED) return false
        owner.checkMovement()
        if (owner.dirty) return false
        val pos = entity.blockPosition()
        if (blockCoord(sectionCoord(pos.x)) != owner.x ||
            blockCoord(sectionCoord(pos.y)) != owner.y ||
            blockCoord(sectionCoord(pos.z)) != owner.z) {
            owner.dirty = true
            return false
        }
        if (needsNameTagExtraction(entity) && !extractSettledNameTag(owner, dispatcher, partialTicks)) return false
        FeatureCapture.rememberSettledEntity(entity)
        return true
    }

    private fun needsNameTagExtraction(entity: Entity): Boolean =
        entity is Player || entity.hasCustomName() || entity.shouldShowName() || entity.belowNameDisplay() != null

    private fun extractSettledNameTag(
        owner: EntityOwner, dispatcher: EntityRenderDispatcher, partialTicks: Float,
    ): Boolean {
        val entity = owner.entity
        if (entity.isPassenger || entity.isSpectator) return false
        val renderer = dispatcher.getRenderer(entity)
        if (renderer.javaClass != ArmorStandRenderer::class.java &&
            (entity !is AbstractClientPlayer || renderer.javaClass != AvatarRenderer::class.java)) return false
        val state = owner.nameTagState ?: renderer.createRenderState().also { owner.nameTagState = it }
        state.nameTagAttachment = null
        (renderer as EntityRendererInvoker).`lumina$extractNameTags`(entity, state, partialTicks)
        if (state.nameTagAttachment == null || (state.nameTag == null && state.scoreText == null)) return true
        state.entityType = entity.type
        val delta = partialTicks.toDouble()
        state.x = Mth.lerp(delta, entity.xOld, entity.x)
        state.y = Mth.lerp(delta, entity.yOld, entity.y)
        state.z = Mth.lerp(delta, entity.zOld, entity.z)
        state.isDiscrete = entity.isDiscrete
        state.lightCoords = renderer.getPackedLightCoords(entity, partialTicks)
        if (state is AvatarRenderState && entity is AbstractClientPlayer) {
            state.skin = entity.skin
            state.isCrouching = entity.isCrouching
            state.scale = entity.scale
            state.showExtraEars = entity.showExtraEars()
        }
        FeatureCapture.rememberEntity(state, entity, captureGeometry = false)
        return true
    }

    fun invalidateMeshes() {
        textureEpoch++
        for (column in blockColumns.values) for (owner in column.values) clear(owner)
        for (owner in entities.values) clear(owner)
        clearStreams()
        nextChangingStream.clear()
        nextViewerStream.clear()
    }

    fun invalidateTextures(closedIndices: IntArray) {
        if (closedIndices.isEmpty()) return
        invalidateOwners { mesh -> mesh.usesAnyTexture(closedIndices) }
        if (changingStream.discardTextures(closedIndices)) changingRevision++
        if (viewerStream.discardTextures(closedIndices)) viewerRevision++
    }

    private inline fun invalidateOwners(matches: (DirectFeatureMesh) -> Boolean) {
        for (column in blockColumns.values) for (owner in column.values) {
            val mesh = owner.mesh ?: continue
            if (matches(mesh)) clear(owner)
        }
        for (owner in entities.values) {
            val mesh = owner.mesh ?: continue
            if (matches(mesh)) clear(owner)
        }
    }

    private fun clearStreams() {
        if (changingStream.triangleCount != 0) changingRevision++
        if (viewerStream.triangleCount != 0) viewerRevision++
        changingStream.clear()
        viewerStream.clear()
    }

    fun update(frame: FeatureCapture.Frame?, origin: Long, publishedStatic: Set<Any>) {
        stats.reset()
        val current = level
        if (current == null || frame == null) {
            clearStreams()
            return
        }
        val capturedChanging = nextChangingStream
        val capturedViewer = nextViewerStream
        capturedChanging.begin(origin)
        capturedViewer.begin(origin)
        val gameTime = current.levelData.gameTime
        val profileOwners = LuminaFrameProfiler.isProfilingFeatureOwners()
        var batchActive = false
        try {
            frame.beginStreamBatch()
            batchActive = true
            if (blockColumns.isNotEmpty()) LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.BLOCK_ENTITY_CAPTURE).use {
                captureBlocks(frame, current, gameTime, publishedStatic, profileOwners, capturedChanging)
            }
            LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ENTITY_CAPTURE).use {
                captureEntities(frame, current, gameTime, publishedStatic, profileOwners, capturedChanging)
                frame.endStreamBatch(capturedChanging)
                batchActive = false
            }
        } finally {
            if (batchActive) frame.discardStreamBatch()
        }
        LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.PARTICLE_CAPTURE).use {
            val before = capturedChanging.triangleCount
            frame.captureParticles(origin, capturedChanging)
            stats.particleTris = capturedChanging.triangleCount - before
        }
        if (!capturedChanging.hasSameGeometry(changingStream)) changingRevision++
        if (!capturedViewer.hasSameGeometry(viewerStream)) viewerRevision++
        nextChangingStream = changingStream
        nextViewerStream = viewerStream
        changingStream = capturedChanging
        viewerStream = capturedViewer
        stats.staticOwners = static.size
        stats.changingOwners += changing.size
    }

    private fun captureBlocks(
        frame: FeatureCapture.Frame, level: ClientLevel, gameTime: Long,
        publishedStatic: Set<Any>, profileOwners: Boolean, stream: DirectFeatureStream,
    ) {
        for (column in blockColumns.values) for (owner in column.values) {
            stats.beTracked++
            val entity = owner.entity
            val visible = frame.shouldRender(entity)
            if (visible) stats.beVisible++
            val trackable = owner.settled && !owner.dirty || visible && canSettleBlockEntity(entity, level)
            if (!trackable && owner !in publishedStatic) {
                if (!visible) {
                    if (owner.representation != Representation.NONE) clear(owner)
                    continue
                }
                submitBatchedOwner(owner, gameTime, isBlockEntity = true, profileOwners) {
                    frame.submitStreamed(entity, stream.originX, stream.originY, stream.originZ)
                }
                continue
            }
            val profile = if (trackable && (!owner.settled || owner.dirty)) {
                (entity as? SkullBlockEntity)?.ownerProfile
            } else null
            updateBlock(owner, gameTime, visible, trackable, profile == null || frame.skinResolved(profile),
                profileOwners, null) { previous, target -> frame.capture(entity, previous, target) }
        }
    }

    private fun captureEntities(
        frame: FeatureCapture.Frame, level: ClientLevel, gameTime: Long,
        publishedStatic: Set<Any>, profileOwners: Boolean, stream: DirectFeatureStream,
    ) {
        val textMode = frame.floatingTextMode
        val raytracedText = textMode == FloatingTextMode.RAYTRACED
        val owners = entities.values.iterator()
        while (owners.hasNext()) {
            val owner = owners.next()
            val entity = owner.entity
            if (!entity.isRemoved && isLoaded(level, entity)) {
                if (frame.isKeptSettled(entity)) {
                    stats.entStatic++
                    if (profileOwners) {
                        LuminaFrameProfiler.recordFeatureOwner(owner.profileLabel, captured = false, changed = false,
                            settled = true, unsettleable = false, captureNanos = 0L, allocBytes = 0L)
                    }
                    continue
                }
                val state = frame.state(entity)
                if (state != null && capturesEntityGeometry(state, textMode)) continue
            }
            clear(owner)
            owners.remove()
        }
        val cameraEntity = frame.cameraEntity
        val firstPerson = frame.firstPerson
        stats.entExtracted = frame.entities.size
        for (state in frame.entities) {
            val entity = frame.source(state) ?: continue
            if (entity.isRemoved) continue
            if (!isLoaded(level, entity)) {
                entities.remove(entity.id)?.let(::clear)
                continue
            }
            if (frame.isKeptSettled(entity)) {
                stats.entExtracted--
            } else if (capturesEntityGeometry(state, textMode)) {
                val section = SectionPos.asLong(entity.blockPosition())
                val owner = entityOwner(entity)
                val framedMapId = (entity as? ItemFrame)?.let { it.getFramedMapId(it.item) }
                val stateMapId = (state as? ItemFrameRenderState)?.mapId
                owner.checkMap(framedMapId ?: stateMapId)
                val mapPending = framedMapId != null && stateMapId == null
                val trackable = entity !== cameraEntity && !mapPending &&
                    canSettleEntity(state, entity.type === EntityTypes.PAINTING)
                val viewer = entity === cameraEntity && firstPerson
                if (!trackable && owner !in publishedStatic && !viewer) {
                    owner.checkMovement()
                    submitBatchedOwner(owner, gameTime, isBlockEntity = false, profileOwners) {
                        frame.submitStreamed(state, section, stream)
                        true
                    }
                } else {
                    val targetStream = if (viewer) nextViewerStream else null
                    val profile = if (trackable && (!owner.settled || owner.dirty)) headProfile(entity, state) else null
                    captureEntity(owner, section, gameTime, trackable, profile == null || frame.skinResolved(profile),
                        viewer, profileOwners, targetStream) { previous, target ->
                        val recycleSnapshot = owner.representation == Representation.CHANGING && owner !in publishedStatic
                        frame.capture(state, section, previous, target, recycleSnapshot)
                    }
                }
            }
            if (raytracedText) frame.submitStreamedNameTag(state, stream)
        }
        stats.entTracked = entities.size
    }

    private inline fun submitBatchedOwner(
        owner: Owner, gameTime: Long, isBlockEntity: Boolean, profileOwners: Boolean, submit: () -> Boolean,
    ) {
        val startNanos = if (profileOwners) System.nanoTime() else 0L
        val startAlloc = if (profileOwners) LuminaFrameProfiler.allocatedBytes() else 0L
        val submitted = submit()
        val captureNanos = if (profileOwners) System.nanoTime() - startNanos else 0L
        val allocBytes = if (profileOwners) (LuminaFrameProfiler.allocatedBytes() - startAlloc).coerceAtLeast(0L) else 0L
        if (!submitted) {
            if (owner.representation != Representation.NONE) clear(owner)
            return
        }
        if (isBlockEntity) {
            stats.beCaptured++
            stats.beUnsettleable++
            stats.beChanged++
        } else {
            stats.entCaptured++
            stats.entUnsettleable++
            stats.entChanged++
        }
        stats.changingOwners++
        owner.observe(meshChanged = true, gameTime = gameTime, canSettle = false)
        owner.mesh = null
        setRepresentation(owner, Representation.NONE, false)
        if (profileOwners) {
            LuminaFrameProfiler.recordFeatureOwner(owner.profileLabel, captured = true, changed = true,
                settled = false, unsettleable = true, captureNanos = captureNanos, allocBytes = allocBytes)
        }
    }

    fun updateBlockEntity(
        entity: BlockEntity, gameTime: Long, visible: Boolean, canSettle: Boolean,
        skinResolved: Boolean = true, capture: (DirectFeatureMesh?) -> DirectFeatureMesh?,
    ) = updateBlock(register(entity), gameTime, visible, canSettle, skinResolved, false, null) { previous, _ -> capture(previous) }

    private inline fun updateBlock(
        owner: BlockOwner, gameTime: Long, visible: Boolean, canSettle: Boolean,
        skinResolved: Boolean, profileOwners: Boolean, stream: DirectFeatureStream?,
        capture: (DirectFeatureMesh?, DirectFeatureStream?) -> DirectFeatureMesh?,
    ) {
        if (!visible) {
            if (owner.representation != Representation.NONE) clear(owner)
            return
        }
        val pos = owner.entity.blockPos
        captureOwner(owner, pos.x, pos.y, pos.z, gameTime, canSettle, false, isBlockEntity = true,
            skinResolved = skinResolved, stream = stream, profileOwners = profileOwners, capture = capture)
    }

    fun updateEntity(
        source: Entity, sectionKey: Long, gameTime: Long, canSettle: Boolean = true,
        viewer: Boolean = false, skinResolved: Boolean = true, capture: (DirectFeatureMesh?) -> DirectFeatureMesh?,
    ) = captureEntity(entityOwner(source), sectionKey, gameTime, canSettle, skinResolved, viewer, false, null) { previous, _ ->
        capture(previous)
    }

    private fun entityOwner(source: Entity): EntityOwner {
        val previous = entities[source.id]
        if (previous?.entity === source) return previous
        if (previous != null) clear(previous)
        return EntityOwner(source).also { entities.put(source.id, it) }
    }

    private inline fun captureEntity(
        owner: EntityOwner, sectionKey: Long, gameTime: Long, canSettle: Boolean,
        skinResolved: Boolean, viewer: Boolean, profileOwners: Boolean, stream: DirectFeatureStream?,
        capture: (DirectFeatureMesh?, DirectFeatureStream?) -> DirectFeatureMesh?,
    ) {
        owner.checkMovement()
        captureOwner(owner, blockCoord(SectionPos.x(sectionKey)), blockCoord(SectionPos.y(sectionKey)),
            blockCoord(SectionPos.z(sectionKey)), gameTime, canSettle, viewer, isBlockEntity = false,
            skinResolved = skinResolved, stream = stream, profileOwners = profileOwners, capture = capture)
    }

    private inline fun captureOwner(
        owner: Owner, x: Int, y: Int, z: Int, gameTime: Long, canSettle: Boolean,
        asViewer: Boolean, isBlockEntity: Boolean, skinResolved: Boolean, stream: DirectFeatureStream?,
        profileOwners: Boolean, capture: (DirectFeatureMesh?, DirectFeatureStream?) -> DirectFeatureMesh?,
    ) {
        val movedOrigin = x != owner.x || y != owner.y || z != owner.z
        val readyToSettle = canSettle && skinResolved && !asViewer
        if (owner.settled && !owner.dirty && !movedOrigin && readyToSettle) {
            if (isBlockEntity) stats.beStatic++ else stats.entStatic++
            if (profileOwners) {
                LuminaFrameProfiler.recordFeatureOwner(owner.profileLabel, captured = false, changed = false,
                    settled = true, unsettleable = false, captureNanos = 0L, allocBytes = 0L)
            }
            return
        }
        if (isBlockEntity) {
            stats.beCaptured++
            if (!canSettle) stats.beUnsettleable++
        } else {
            stats.entCaptured++
            if (!canSettle && !asViewer) stats.entUnsettleable++
        }
        val previous = owner.mesh
        val previousTriangles = stream?.triangleCount ?: 0
        val startNanos = if (profileOwners) System.nanoTime() else 0L
        val startAlloc = if (profileOwners) LuminaFrameProfiler.allocatedBytes() else 0L
        val mesh = capture(if (stream == null) previous else null, stream)
        val captureNanos = if (profileOwners) System.nanoTime() - startNanos else 0L
        val allocBytes = if (profileOwners) (LuminaFrameProfiler.allocatedBytes() - startAlloc).coerceAtLeast(0L) else 0L
        val streamed = stream != null && stream.triangleCount != previousTriangles
        val changed = streamed || mesh !== previous || movedOrigin
        if (streamed && !asViewer) stats.changingOwners++
        if (changed) {
            if (isBlockEntity) stats.beChanged++ else stats.entChanged++
        }
        val settled = owner.observe(changed, gameTime, readyToSettle)
        val representation = when {
            settled && mesh == null -> Representation.STATIC_EMPTY
            mesh == null -> Representation.NONE
            asViewer -> Representation.VIEWER
            settled -> Representation.STATIC
            else -> Representation.CHANGING
        }
        if (settled) {
            if (isBlockEntity) stats.beStatic++ else stats.entStatic++
        }
        if (profileOwners) {
            LuminaFrameProfiler.recordFeatureOwner(owner.profileLabel, captured = true, changed = changed,
                settled = settled, unsettleable = !canSettle && !asViewer,
                captureNanos = captureNanos, allocBytes = allocBytes)
        }
        owner.x = x
        owner.y = y
        owner.z = z
        owner.mesh = mesh
        setRepresentation(owner, representation, changed)
    }

    private fun clear(owner: Owner) {
        setRepresentation(owner, Representation.NONE, false)
        owner.mesh = null
        owner.dirty = true
        owner.stableTicks = 0
    }

    private fun setRepresentation(owner: Owner, next: Representation, contentChanged: Boolean) {
        val previous = owner.representation
        if (previous != next) {
            when (previous) {
                Representation.STATIC -> static.remove(owner)
                Representation.CHANGING -> changing.remove(owner)
                Representation.VIEWER -> if (viewer === owner) viewer = null
                Representation.NONE, Representation.STATIC_EMPTY -> Unit
            }
            when (next) {
                Representation.STATIC -> static.add(owner)
                Representation.CHANGING -> changing.add(owner)
                Representation.VIEWER -> viewer = owner
                Representation.NONE, Representation.STATIC_EMPTY -> Unit
            }
            owner.representation = next
        } else if (!contentChanged) return
        if (previous == Representation.STATIC || next == Representation.STATIC) staticRevision++
        if (previous.inWorld || next.inWorld) changingRevision++
        if (previous == Representation.VIEWER || next == Representation.VIEWER) viewerRevision++
    }

    private val Representation.inWorld: Boolean
        get() = this == Representation.STATIC || this == Representation.CHANGING

    fun staticGeometry(groups: FeatureGeometryGroups): Set<Any> {
        if (static.isEmpty()) return emptySet()
        for (owner in static) owner.append(groups)
        return HashSet(static)
    }

    fun changingGeometry(groups: FeatureGeometryGroups, excludedOwners: Set<Any>, includeUnpublishedStatic: Boolean = true) {
        for (owner in changing) if (owner !in excludedOwners) owner.append(groups)
        if (includeUnpublishedStatic) for (owner in static) if (owner !in excludedOwners) owner.append(groups)
        groups.addStream(changingStream)
    }

    fun viewerGeometry(groups: FeatureGeometryGroups, excludedOwners: Set<Any> = emptySet()) {
        val owner = viewer
        if (owner != null && owner !in excludedOwners) owner.append(groups)
        groups.addStream(viewerStream)
    }

    internal fun describeEntity(entity: Entity, publishedStatic: Set<Any>): String {
        val owner = entities[entity.id] ?: return "owner=UNTRACKED"
        val sameRef = owner.entity === entity
        val inStatic = owner in static
        val inChanging = owner in changing
        val inPublished = owner in publishedStatic
        val mesh = owner.mesh
        val buckets = if (mesh == null) "[]" else formatBuckets(mesh.buckets)
        return "owner=TRACKED(sameRef=$sameRef rep=${owner.representation} dirty=${owner.dirty} " +
            "stable=${owner.stableTicks} origin=(${owner.x},${owner.y},${owner.z}) " +
            "static=$inStatic changing=$inChanging pubStatic=$inPublished mapId=${owner.mapId?.id()} " +
            "tris=${mesh?.triangleCount ?: 0} buckets=$buckets)"
    }

    internal fun describeStreams(): String =
        "changing(tris=${changingStream.triangleCount} buckets=${formatBuckets(changingStream.buckets)}) " +
            "viewer(tris=${viewerStream.triangleCount} buckets=${formatBuckets(viewerStream.buckets)})"

    internal fun describeBlockEntities(camera: net.minecraft.world.phys.Vec3, capture: FeatureCapture.Frame?): List<String> {
        val entries = ArrayList<Pair<Double, BlockOwner>>()
        for (column in blockColumns.values) for (owner in column.values) {
            val pos = owner.entity.blockPos
            val dx = pos.x + 0.5 - camera.x
            val dy = pos.y + 0.5 - camera.y
            val dz = pos.z + 0.5 - camera.z
            entries.add((dx * dx + dy * dy + dz * dz) to owner)
        }
        entries.sortBy { it.first }
        return entries.map { (distSq, owner) ->
            val be = owner.entity
            val pos = be.blockPos
            val visible = capture?.shouldRender?.invoke(be)
            val mesh = owner.mesh
            val buckets = if (mesh == null) "[]" else formatBuckets(mesh.buckets)
            String.format(
                java.util.Locale.ROOT,
                "pos=(%d,%d,%d) dist=%.2f class=%s state=%s rep=%s dirty=%b stable=%d visible=%s tris=%d buckets=%s",
                pos.x, pos.y, pos.z, kotlin.math.sqrt(distSq), be.javaClass.simpleName, be.blockState,
                owner.representation, owner.dirty, owner.stableTicks, visible, mesh?.triangleCount ?: 0, buckets,
            )
        }
    }

    private fun formatBuckets(buckets: Map<me.snowmii.lumina.engine.geometry.FeatureMaterial, me.snowmii.lumina.engine.geometry.DirectMaterialBucket>): String {
        if (buckets.isEmpty()) return "[]"
        return buckets.entries.joinToString(prefix = "[", postfix = "]") { (mat, b) ->
            "tex=${mat.textureIndex}/L${mat.triangleLayer}/f${Integer.toHexString(mat.flags)}/q${b.quadCount}/t${b.tailCount}" +
                if (mat.layers != null) "/layers=${mat.layers.count}" else ""
        }
    }

    companion object {
        internal fun canSettleBlockEntity(entity: BlockEntity, level: Level): Boolean {
            val type = entity.type
            return type === BlockEntityTypes.CHEST || type === BlockEntityTypes.TRAPPED_CHEST ||
                type === BlockEntityTypes.ENDER_CHEST || type === BlockEntityTypes.SHULKER_BOX ||
                type === BlockEntityTypes.BELL || type === BlockEntityTypes.SIGN || type === BlockEntityTypes.HANGING_SIGN ||
                entity.blockState.getTicker(level, type) == null
        }

        internal fun canSettleEntity(state: EntityRenderState, isPainting: Boolean = false): Boolean {
            if (state.displayFireAnimation) return false
            return when (state) {
                is ItemFrameRenderState -> state.mapId != null || !state.item.isAnimated
                is DisplayEntityRenderState -> state.renderState?.billboardConstraints() === Display.BillboardConstraints.FIXED &&
                    state.interpolationProgress >= 1f && (state !is ItemDisplayEntityRenderState || !state.item.isAnimated)
                is LivingEntityRenderState -> !state.headItem.isAnimated &&
                    (state !is ArmedEntityRenderState || (!state.leftHandItemState.isAnimated &&
                        !state.rightHandItemState.isAnimated && state.currentSwing == null)) &&
                    !state.hasRedOverlay && state.deathTime == 0f && state.walkAnimationSpeed == 0f &&
                    !state.isAutoSpinAttack && (state !is AvatarRenderState || (!state.heldOnHead.isAnimated && !state.isSpectator))
                is BoatRenderState -> state.hurtTime == 0f && state.damageTime == 0f && state.bubbleAngle == 0f
                is MinecartRenderState -> state.hurtTime == 0f && state.damageTime == 0f &&
                    (state !is MinecartTntRenderState || state.fuseRemainingInTicks < 0f)
                else -> isPainting
            }
        }
    }

    private fun headProfile(entity: Entity, state: EntityRenderState): ResolvableProfile? = when (state) {
        is LivingEntityRenderState -> state.wornHeadProfile
        is ItemFrameRenderState -> (entity as? ItemFrame)?.item?.get(DataComponents.PROFILE)
        is ItemDisplayEntityRenderState -> (entity as? Display.ItemDisplay)?.itemStack?.get(DataComponents.PROFILE)
        else -> null
    }

    private fun isLoaded(level: ClientLevel, entity: Entity): Boolean {
        val pos = entity.blockPosition()
        return level.chunkSource.hasChunk(sectionCoord(pos.x), sectionCoord(pos.z))
    }

    private fun columnAt(pos: BlockPos): Long = ChunkPos.pack(sectionCoord(pos.x), sectionCoord(pos.z))
    private fun sectionCoord(block: Int) = SectionPos.blockToSectionCoord(block)
    private fun blockCoord(section: Int) = SectionPos.sectionToBlockCoord(section)
}
