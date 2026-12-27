package me.snowmii.lumina.scene.features

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap
import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import it.unimi.dsi.fastutil.ints.IntOpenHashSet
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongArrayList
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import me.snowmii.lumina.scene.BlasGeometry
import me.snowmii.lumina.scene.CachedDynamicBlas
import me.snowmii.lumina.scene.DynamicBlasHandle
import me.snowmii.lumina.scene.DynamicBlasItem
import me.snowmii.lumina.scene.DynamicBuildRequest
import me.snowmii.lumina.scene.EmitterCollector
import me.snowmii.lumina.scene.LightOwner
import me.snowmii.lumina.scene.LightSink
import me.snowmii.lumina.scene.MeshBucket
import me.snowmii.lumina.scene.MeshBucketBuilder
import me.snowmii.lumina.scene.SectionEmitters
import me.snowmii.lumina.scene.StaticBlas
import me.snowmii.lumina.scene.StaticBlasManager
import me.snowmii.lumina.scene.SurfaceLight
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.scene.TriangleRecord
import me.snowmii.lumina.scene.VersionedEntityData
import me.snowmii.lumina.setting.FloatingTextMode
import me.snowmii.lumina.setting.LuminaConfig
import me.snowmii.lumina.setting.SelfMode
import me.snowmii.lumina.textures.BindlessTextureRegistry
import me.snowmii.lumina.vk.CompletionToken
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.barrierAfterTransfer
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.debug.FrameInstrumentation
import me.snowmii.lumina.vk.memory.GpuBufferPool
import me.snowmii.lumina.vk.memory.UploadArenas
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.player.LocalPlayer
import net.minecraft.client.renderer.state.level.LevelRenderState
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.world.entity.Display
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.Leashable
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.decoration.ArmorStand
import net.minecraft.world.entity.decoration.ItemFrame
import net.minecraft.world.entity.decoration.painting.Painting
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.phys.Vec3
import org.joml.Quaternionfc
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteOrder

/** Everything that is not terrain: still block entities and static entities merged per section, plus cached/refitted dynamic streams. */
internal class FeatureScene(
    private val context: VulkanContext,
    private val lightSink: LightSink,
    private val blasManager: StaticBlasManager,
    private val textures: BindlessTextureRegistry,
) : AutoCloseable {
    /** A capture that is out of date when one of its [textures] changes or an [awaited] one is ready. */
    internal open class TextureUser(var textures: IntOpenHashSet = EMPTY_INT_SET, var awaited: List<Any> = emptyList())

    private class TextureUsers {
        private val counts = Int2IntOpenHashMap()
        var waiting = 0; private set

        fun holds(index: Int) = counts.get(index) > 0

        fun attach(user: TextureUser, used: IntOpenHashSet, awaited: List<Any>) {
            release(user)
            user.textures = used; user.awaited = awaited
            val it = used.iterator()
            while (it.hasNext()) counts.addTo(it.nextInt(), 1)
            if (awaited.isNotEmpty()) waiting++
        }

        fun release(user: TextureUser) {
            val it = user.textures.iterator()
            while (it.hasNext()) counts.addTo(it.nextInt(), -1)
            if (user.awaited.isNotEmpty()) waiting--
            user.textures = EMPTY_INT_SET; user.awaited = emptyList()
        }

        fun clear() {
            counts.clear(); waiting = 0
        }
    }

    internal class PendingStillMesh(
        val slot: StillSlot,
        val key: Long,
        val isEntity: Boolean,
        val mesh: MeshBucket,
        val emitters: SectionEmitters,
        usedTextures: IntOpenHashSet,
        awaited: List<Any>,
        val includedEntities: List<CachedEntity>,
    ) : TextureUser(usedTextures, awaited) {
        private val drops = slot.drops
        val isCurrent: Boolean get() = slot.drops == drops
    }

    internal open class StillSlot : TextureUser() {
        var still: StaticBlas? = null
        var drops = 0
    }

    private class Section(var animated: List<BlockEntity>) : StillSlot() {
        var stillSnapshot: MeshBucket? = null
    }
    private class EntitySection : StillSlot() {
        val entities = Int2ObjectOpenHashMap<CachedEntity>()
    }

    internal class CachedEntity(var entity: Entity, var key: Any, var seenFrame: Int, var checkedTick: Int, var inStillBlas: Boolean = false)
    private data class ItemKey(val item: Any, val count: Int, val patch: Any)
    private data class EntityStateKey(
        val x: Double, val y: Double, val z: Double, val yRot: Float, val xRot: Float,
        val flags: Int, val a: Any?, val b: Any? = null, val c: Any? = null,
    )
    private data class ArmorStandKey(
        val x: Double, val y: Double, val z: Double, val yBodyRot: Float, val yHeadRot: Float, val flags: Int,
        val head: Any, val body: Any, val leftArm: Any, val rightArm: Any, val leftLeg: Any, val rightLeg: Any,
        val mainHand: ItemKey?, val offHand: ItemKey?, val feet: ItemKey?, val legs: ItemKey?, val chest: ItemKey?, val headItem: ItemKey?,
    )

    /** What is captured this frame, and what the dynamic BLASes on the GPU were built from. */
    private class StreamPair(val viewer: Boolean) {
        var current = FeatureStream(posesOnGpu = true); private set
        var built = FeatureStream(posesOnGpu = true); private set

        fun swap() {
            val captured = current
            current = built; built = captured
        }
    }

    private enum class SlotPart { MODELS, BLOCKS, PARTICLES }

    private class DynamicSlot(val streams: StreamPair, val part: SlotPart) {
        var blas: CachedDynamicBlas? = null
        private var anchor = BlockPos.ZERO
        private var lightBase = 0
        private var mask = 0
        var dirty = false

        val triangleCount: Int
            get() = streams.current.let {
                when (part) {
                    SlotPart.MODELS -> it.builder.triangleCount + (it.opaque.faces + it.nonOpaque.faces) * 2
                    SlotPart.BLOCKS -> it.blocks.triangleCount
                    SlotPart.PARTICLES -> it.particleCount * 2
                }
            }

        private fun sameGeometry(): Boolean {
            val now = streams.current
            val built = streams.built
            return when (part) {
                SlotPart.MODELS -> built.builder.contentEquals(now.builder) &&
                    built.opaque.contentEquals(now.opaque) && built.nonOpaque.contentEquals(now.nonOpaque)
                SlotPart.BLOCKS -> built.blocks.contentEquals(now.blocks)
                SlotPart.PARTICLES -> built.particlesEqual(now)
            }
        }

        fun matches(anchor: BlockPos, lightBase: Int, mask: Int): Boolean =
            blas != null && this.anchor == anchor && this.lightBase == lightBase && this.mask == mask && sameGeometry()

        fun recordMeta(anchor: BlockPos, lightBase: Int, mask: Int) {
            this.anchor = anchor; this.lightBase = lightBase; this.mask = mask
        }
    }

    private enum class EntityCacheState { PROBING_SUBTICK, PROBING_TICK, TICK_ANIMATED, TIME_CONSTANT, SUBTICK_ANIMATED }

    private class CachedDynamicEntity : TextureUser() {
        val opaque = Placements()
        val nonOpaque = Placements()
        var builder: MeshBucketBuilder? = null
        var blocks: MeshBucketBuilder? = null
        var state = EntityCacheState.PROBING_SUBTICK
        var entity: Entity? = null
        var seenFrame = 0
        var checkedTick = Int.MIN_VALUE
        var checkedEpoch = 0
        var capturedTick = Int.MIN_VALUE
        var capturedPartialTick = Float.NaN
        var anchorX = 0; var anchorY = 0; var anchorZ = 0
        var dataVersion = 0; var packetVersion = 0
        var x = 0.0; var y = 0.0; var z = 0.0; var xo = 0.0; var yo = 0.0; var zo = 0.0
        var yRot = 0f; var yRotO = 0f; var xRot = 0f; var xRotO = 0f
        var livingFlags = 0
        var yBodyRot = 0f; var yBodyRotO = 0f; var yHeadRot = 0f; var yHeadRotO = 0f
        var walkSpeed = 0f; var walkPos = 0f; var attackAnim = 0f; var oAttackAnim = 0f
        var cameraDependent = false
        var camQx = 0f; var camQy = 0f; var camQz = 0f; var camQw = 0f

        fun clearGeometry() {
            opaque.clear(); nonOpaque.clear()
            builder?.clear(); blocks?.clear()
        }

        fun contentEquals(stream: FeatureStream): Boolean {
            if (!opaque.contentEquals(stream.opaque) || !nonOpaque.contentEquals(stream.nonOpaque)) return false
            val b = builder
            if (b == null) {
                if (!stream.builder.isEmpty) return false
            } else if (!b.contentEquals(stream.builder)) return false
            val bl = blocks
            if (bl == null) {
                if (!stream.blocks.isEmpty) return false
            } else if (!bl.contentEquals(stream.blocks)) return false
            return true
        }

        fun copyFrom(stream: FeatureStream) {
            opaque.copyFrom(stream.opaque)
            nonOpaque.copyFrom(stream.nonOpaque)
            if (stream.builder.isEmpty) {
                builder?.clear()
            } else {
                val dst = builder ?: MeshBucketBuilder().also { builder = it }
                dst.clear()
                dst.appendFrom(stream.builder, 1)
            }
            if (stream.blocks.isEmpty) {
                blocks?.clear()
            } else {
                val dst = blocks ?: MeshBucketBuilder().also { blocks = it }
                dst.clear()
                dst.appendFrom(stream.blocks, 1)
            }
        }

        fun appendTo(dst: FeatureStream, ownerId: Long) {
            dst.startOwner(LightOwner.Kind.ENTITY, ownerId)
            val ord = dst.builder.ownerOrdinal
            dst.opaque.appendFrom(opaque, ord)
            dst.nonOpaque.appendFrom(nonOpaque, ord)
            builder?.let { if (!it.isEmpty) dst.builder.appendFrom(it, ord) }
            blocks?.let { if (!it.isEmpty) dst.blocks.appendFrom(it, ord) }
        }

        fun sameCamera(camQ: Quaternionfc): Boolean =
            !cameraDependent || (camQx == camQ.x() && camQy == camQ.y() && camQz == camQ.z() && camQw == camQ.w())

        fun matches(e: Entity, anchor: BlockPos, dataVer: Int, pktVer: Int, camQ: Quaternionfc): Boolean {
            if (entity !== e || anchorX != anchor.x || anchorY != anchor.y || anchorZ != anchor.z ||
                dataVersion != dataVer || packetVersion != pktVer ||
                x != e.x || y != e.y || z != e.z || xo != e.xo || yo != e.yo || zo != e.zo ||
                yRot != e.yRot || yRotO != e.yRotO || xRot != e.xRot || xRotO != e.xRotO
            ) return false
            if (!sameCamera(camQ)) return false
            if (e is LivingEntity) {
                val flags = livingFlagsOf(e)
                if (livingFlags != flags ||
                    yBodyRot != e.yBodyRot || yBodyRotO != e.yBodyRotO ||
                    yHeadRot != e.yHeadRot || yHeadRotO != e.yHeadRotO ||
                    walkSpeed != e.walkAnimation.speed() || walkPos != e.walkAnimation.position() ||
                    attackAnim != e.getSwingAnimation(1f) || oAttackAnim != e.getSwingAnimation(0f)
                ) return false
            } else if (livingFlags != e.pose.ordinal) {
                return false
            }
            return true
        }

        fun record(e: Entity, anchor: BlockPos, dataVer: Int, pktVer: Int, tick: Int, partialTick: Float, camDep: Boolean, camQ: Quaternionfc) {
            entity = e
            anchorX = anchor.x; anchorY = anchor.y; anchorZ = anchor.z
            dataVersion = dataVer; packetVersion = pktVer
            capturedTick = tick; capturedPartialTick = partialTick
            x = e.x; y = e.y; z = e.z; xo = e.xo; yo = e.yo; zo = e.zo
            yRot = e.yRot; yRotO = e.yRotO; xRot = e.xRot; xRotO = e.xRotO
            if (e is LivingEntity) {
                livingFlags = livingFlagsOf(e)
                yBodyRot = e.yBodyRot; yBodyRotO = e.yBodyRotO
                yHeadRot = e.yHeadRot; yHeadRotO = e.yHeadRotO
                walkSpeed = e.walkAnimation.speed(); walkPos = e.walkAnimation.position()
                attackAnim = e.getSwingAnimation(1f); oAttackAnim = e.getSwingAnimation(0f)
            } else {
                livingFlags = e.pose.ordinal
                yBodyRot = 0f; yBodyRotO = 0f; yHeadRot = 0f; yHeadRotO = 0f
                walkSpeed = 0f; walkPos = 0f; attackAnim = 0f; oAttackAnim = 0f
            }
            cameraDependent = camDep
            if (camDep) {
                camQx = camQ.x(); camQy = camQ.y(); camQz = camQ.z(); camQw = camQ.w()
            }
        }

        private fun livingFlagsOf(e: LivingEntity): Int {
            var f = e.pose.ordinal
            if (e.hurtTime != 0) f = f or (1 shl 6)
            if (e.deathTime != 0) f = f or (1 shl 7)
            if (e.isSwinging) f = f or (1 shl 8)
            if (e.isUsingItem) f = f or (1 shl 9)
            if (e.isSleeping) f = f or (1 shl 10)
            if (e.isAutoSpinAttack) f = f or (1 shl 11)
            return f
        }
    }

    private val shapes = FeatureShapes()
    private val capture = FeatureCapture(textures, shapes)
    private val poser = FeaturePoser(context)
    private val worldStreams = StreamPair(viewer = false)
    private val viewerStreams = StreamPair(viewer = true)
    private val dynamicStream get() = worldStreams.current
    private val viewerStream get() = viewerStreams.current
    private val entityScratchStream = FeatureStream(posesOnGpu = true)
    private val stillStream = FeatureStream(posesOnGpu = false)
    private val probeStream0 = FeatureStream(posesOnGpu = false)
    private val probeStream1 = FeatureStream(posesOnGpu = false)
    private val emitterCollector = EmitterCollector()
    private var lastMovingLights: List<SurfaceLight> = emptyList()
    private val dynamicSlots = listOf(
        DynamicSlot(worldStreams, SlotPart.MODELS), DynamicSlot(worldStreams, SlotPart.BLOCKS),
        DynamicSlot(viewerStreams, SlotPart.MODELS), DynamicSlot(viewerStreams, SlotPart.BLOCKS),
        DynamicSlot(worldStreams, SlotPart.PARTICLES),
    )
    private val activeHandles = ArrayList<DynamicBlasHandle>(MAX_DYNAMIC_SLOTS)
    private val unsealedDynamicRetires = ArrayList<CachedDynamicBlas>(MAX_DYNAMIC_SLOTS)
    private val queuedStillBlockEntities = Long2ObjectOpenHashMap<PendingStillMesh>()
    private var stillInBuild: List<PendingStillMesh> = emptyList()
    private val owners = Long2ObjectOpenHashMap<List<BlockEntity>>()
    private val sections = Long2ObjectOpenHashMap<Section>()
    private val staticEntities = Long2ObjectOpenHashMap<EntitySection>()
    private val entitySectionById = Int2LongOpenHashMap().apply { defaultReturnValue(NO_SECTION) }
    private val animatedEntities = IntOpenHashSet()
    private val dynamicEntityCache = Int2ObjectOpenHashMap<CachedDynamicEntity>()
    private val entityTextures = TextureUsers()
    private val entityMutationVersions = Int2IntOpenHashMap()
    private var lastAnimatedPruneTick = Int.MIN_VALUE
    private val dirtyEntitySections = LongOpenHashSet()
    private val stillTextures = TextureUsers()
    private val stale = LongOpenHashSet()
    private val sectionsToRecheck = LongArrayList()
    private val pendingBlockEventSections = LongOpenHashSet()
    private var pendingBlockEventTick = Int.MIN_VALUE
    private var entityFrame = 0
    private var lastFloatingTextMode = LuminaConfig.floatingTextMode
    private var preparedAnchor = BlockPos.ZERO
    private var preparedLightBase = 0
    private var preparedViewerMask = TerrainLayout.INSTANCE_MASK_VIEWER

    var stillCount = 0; private set
    var stillRevision = 0L; private set
    var stillTopologyRevision = 0L; private set
    var dynamicRevision = 0L; private set
    var needsDynamicGpu = false; private set

    fun install(section: Long, blockEntities: List<BlockEntity>) {
        if (blockEntities.isEmpty()) {
            val had = owners.remove(section) != null || sections.containsKey(section)
            if (had) refresh(section)
        } else {
            owners.put(section, blockEntities)
            refresh(section)
        }
    }

    fun refresh(section: Long) {
        stale.add(section)
    }

    fun blockEvent(pos: BlockPos) {
        val tick = Minecraft.getInstance().gui.hud.guiTicks
        fun touch(x: Int, y: Int, z: Int) {
            val key = SectionPos.asLong(SectionPos.blockToSectionCoord(x), SectionPos.blockToSectionCoord(y), SectionPos.blockToSectionCoord(z))
            stale.add(key)
            pendingBlockEventSections.add(key)
        }
        touch(pos.x, pos.y, pos.z)
        touch(pos.x + 1, pos.y, pos.z); touch(pos.x - 1, pos.y, pos.z)
        touch(pos.x, pos.y, pos.z + 1); touch(pos.x, pos.y, pos.z - 1)
        pendingBlockEventTick = tick
    }

    fun entityMutated(entityId: Int) {
        entityMutationVersions.addTo(entityId, 1)
        VersionedEntityData.bumpClientEpoch()
    }

    fun refreshAllStill() {
        stale.addAll(sections.keys)
        dirtyEntitySections.addAll(staticEntities.keys)
        clearDynamicEntityCache()
    }

    fun unloadColumn(chunk: ChunkPos, sectionYs: IntRange, token: CompletionToken) {
        for (y in sectionYs) {
            val key = SectionPos.asLong(chunk.x(), y, chunk.z())
            stale.remove(key); queuedStillBlockEntities.remove(key); owners.remove(key)
            sections.remove(key)?.let { dropSlot(it, token) { lightSink.removeFeatureSection(key) } }
        }
    }

    private fun dropSlot(slot: StillSlot, token: CompletionToken, removeLights: (() -> Unit)?) {
        slot.drops++
        stillTextures.release(slot)
        slot.still?.let {
            blasManager.retire(token, it); removeLights?.invoke(); slot.still = null; stillCount--; stillRevision++
            if (removeLights != null) stillTopologyRevision++
        }
    }

    private fun clearDynamicEntityCache() {
        dynamicEntityCache.clear()
        entityTextures.clear()
    }

    private fun collectStreamTextures(stream: FeatureStream): IntOpenHashSet {
        var set: IntOpenHashSet? = null
        fun addPlacements(p: Placements) {
            val count = p.shapes.size
            val w = p.words
            for (i in 0..<count) {
                val idx = TriangleRecord.featureTextureIndex(w[i * Placements.WORDS + 12])
                (set ?: IntOpenHashSet(4).also { set = it }).add(idx)
            }
        }
        addPlacements(stream.opaque)
        addPlacements(stream.nonOpaque)
        if (!stream.builder.isEmpty) {
            val mesh = stream.builder.build()
            for (r in 0..<mesh.recordCount) {
                val idx = TriangleRecord.featureTextureIndex(TriangleRecord.flags(mesh.records, r * TriangleRecord.INTS))
                (set ?: IntOpenHashSet(4).also { set = it }).add(idx)
            }
        }
        return set ?: EMPTY_INT_SET
    }

    private fun collectUsedTextures(mesh: MeshBucket): IntOpenHashSet =
        if (mesh.recordCount == 0) EMPTY_INT_SET else IntOpenHashSet().also { set ->
            for (r in 0..<mesh.recordCount) set.add(TriangleRecord.featureTextureIndex(TriangleRecord.flags(mesh.records, r * TriangleRecord.INTS)))
        }

    fun prepareFrame(
        level: ClientLevel,
        cameraPos: Vec3,
        anchor: BlockPos,
        drawn: LevelRenderState?,
        changedTextures: IntArray,
    ) {
        capture.beginFrame()
        val retired = textures.retireUnusedComposites { index ->
            stillTextures.holds(index) || entityTextures.holds(index) || stillOnTheWay().any { it.textures.contains(index) }
        }
        refreshTextures(if (retired.isEmpty()) changedTextures else changedTextures + retired)
        val tick = Minecraft.getInstance().gui.hud.guiTicks
        if (!pendingBlockEventSections.isEmpty() && tick != pendingBlockEventTick) {
            stale.addAll(pendingBlockEventSections)
            pendingBlockEventSections.clear()
        }
        val recheck = nextSectionToRecheck(cameraPos)
        classifyStaleBlockEntities(if (recheck != NO_SECTION && stale.add(recheck)) recheck else NO_SECTION)

        dynamicStream.clear(); viewerStream.clear()
        FrameInstrumentation.cpu("entities").use { captureEntities(level, cameraPos, anchor) }
        val partialTick = Minecraft.getInstance().deltaTracker.getGameTimeDeltaPartialTick(level.tickRateManager().runsNormally())
        FrameInstrumentation.cpu("block-entities").use { captureAnimated(cameraPos, anchor, partialTick) }
        if (drawn != null) FrameInstrumentation.cpu("particles").use {
            capture.cracks(level, drawn, anchor.x, anchor.y, anchor.z, partialTick, dynamicStream)
            capture.particles(drawn, anchor.x, anchor.y, anchor.z, dynamicStream)
        }

        FrameInstrumentation.cpu("emitters").use {
            val emitters = emitterCollector.collect(anchor, lastMovingLights) {
                dynamicStream.builder.collectEmitters(this, feature = true, dynamicStream::ownerAt)
                dynamicStream.blocks.collectEmitters(this, feature = false, dynamicStream::ownerAt)
                addPlacements(dynamicStream.opaque, dynamicStream::ownerAt)
                addPlacements(dynamicStream.nonOpaque, dynamicStream::ownerAt)
                viewerStream.builder.collectEmitters(this, feature = true, viewerStream::ownerAt)
                viewerStream.blocks.collectEmitters(this, feature = false, viewerStream::ownerAt)
                addPlacements(viewerStream.opaque, viewerStream::ownerAt)
                addPlacements(viewerStream.nonOpaque, viewerStream::ownerAt)
            }
            lastMovingLights = emitters.lights
            preparedLightBase = lightSink.putMoving(emitters)
        }
        preparedViewerMask = if (LuminaConfig.selfMode == SelfMode.FULL) TerrainLayout.INSTANCE_MASK_OPAQUE else TerrainLayout.INSTANCE_MASK_VIEWER
        preparedAnchor = anchor

        needsDynamicGpu = false
        FrameInstrumentation.cpu("dynamic-diff").use {
            for (slot in dynamicSlots) {
                val empty = slot.triangleCount == 0
                slot.dirty = if (empty) slot.blas != null else !slot.matches(anchor, lightBaseOf(slot), maskOf(slot))
                if (slot.dirty && !empty) needsDynamicGpu = true
            }
        }
        if (dynamicSlots.any { it.dirty }) dynamicRevision++
    }

    /** A block entity can start to move with no word from the game, so the sections in sight are looked at again in turn, one per frame. */
    private fun nextSectionToRecheck(cameraPos: Vec3): Long {
        if (sectionsToRecheck.isEmpty) for (e in owners.long2ObjectEntrySet()) {
            if (e.value.any { capture.rendererOf(it)?.shouldRender(it, cameraPos) == true }) sectionsToRecheck.add(e.longKey)
        }
        return if (sectionsToRecheck.isEmpty) NO_SECTION else sectionsToRecheck.popLong()
    }

    /** In the [recheck] section nothing goes from moving to still: its still mesh lands frames later, so it would blink. */
    private fun classifyStaleBlockEntities(recheck: Long) {
        if (stale.isEmpty()) return
        val token = context.lastSubmittedToken()
        FrameInstrumentation.cpu("still-features").use {
            val it = stale.iterator()
            while (it.hasNext()) {
                val key = it.nextLong()
                val list = owners.get(key)
                if (list == null) {
                    queuedStillBlockEntities.remove(key)
                    sections.remove(key)?.let { dropSlot(it, token) { lightSink.removeFeatureSection(key) } }
                    continue
                }
                textures.takeCompositeMisses()
                val origin = SectionPos.of(key).origin()
                val moving = if (key == recheck) sections.get(key)?.animated.orEmpty() else emptyList()
                val animated = ArrayList<BlockEntity>()
                stillStream.clear()
                for (be in list) {
                    if (capture.rendererOf(be) == null) continue
                    if (be in moving) {
                        animated += be; continue
                    }
                    probeStream0.clear()
                    capture.blockEntity(be, origin.x, origin.y, origin.z, 0f, probeStream0)
                    if (!probeStream0.blocks.isEmpty) {
                        animated += be; continue
                    }
                    probeStream1.clear()
                    capture.blockEntity(be, origin.x, origin.y, origin.z, 0.5f, probeStream1)
                    if (!probeStream0.builder.contentEquals(probeStream1.builder)) {
                        animated += be; continue
                    }
                    if (!probeStream0.builder.isEmpty) {
                        stillStream.startOwner(LightOwner.Kind.BLOCK_ENTITY, be.blockPos.asLong())
                        stillStream.builder.appendFrom(probeStream0.builder, stillStream.builder.ownerOrdinal)
                    }
                }
                val section = sections.get(key)?.also { it.animated = animated } ?: Section(animated).also { sections.put(key, it) }
                val awaited = textures.takeCompositeMisses()
                if (stillStream.builder.isEmpty) {
                    queuedStillBlockEntities.remove(key)
                    section.stillSnapshot = null
                    dropSlot(section, token) { lightSink.removeFeatureSection(key) }
                    stillTextures.attach(section, EMPTY_INT_SET, awaited)
                } else {
                    val emitters = emitterCollector.collect(origin) {
                        stillStream.builder.collectEmitters(this, feature = true, stillStream::ownerAt)
                    }
                    val mesh = stillStream.builder.build()
                    val prev = section.stillSnapshot
                    if (section.still != null && prev != null &&
                        prev.opaqueQuadCount == mesh.opaqueQuadCount && prev.opaqueTriCount == mesh.opaqueTriCount &&
                        prev.nonOpaqueQuadCount == mesh.nonOpaqueQuadCount && prev.nonOpaqueTriCount == mesh.nonOpaqueTriCount &&
                        prev.vertices.contentEquals(mesh.vertices) && prev.records.contentEquals(mesh.records) &&
                        section.awaited == awaited
                    ) {
                        continue
                    }
                    section.stillSnapshot = mesh
                    queuedStillBlockEntities.put(
                        key,
                        PendingStillMesh(section, key, false, mesh, emitters, collectUsedTextures(mesh), awaited, emptyList()),
                    )
                }
            }
            stale.clear()
        }
    }

    fun takeStillMeshes(): List<PendingStillMesh> {
        if (queuedStillBlockEntities.isEmpty() && dirtyEntitySections.isEmpty()) return emptyList()
        val token = context.lastSubmittedToken()
        val out = ArrayList<PendingStillMesh>(queuedStillBlockEntities.size + dirtyEntitySections.size)
        if (!queuedStillBlockEntities.isEmpty()) {
            out.addAll(queuedStillBlockEntities.values)
            queuedStillBlockEntities.clear()
        }
        if (!dirtyEntitySections.isEmpty()) FrameInstrumentation.cpu("still-entities").use {
            val it = dirtyEntitySections.iterator()
            while (it.hasNext()) {
                val key = it.nextLong()
                val section = staticEntities.get(key) ?: continue
                if (section.entities.isEmpty()) {
                    dropSlot(section, token) { lightSink.removeEntitySection(key) }
                    staticEntities.remove(key); continue
                }
                textures.takeCompositeMisses()
                val origin = SectionPos.of(key).origin()
                stillStream.clear()
                val included = ArrayList<CachedEntity>(section.entities.size)
                for (c in section.entities.values) {
                    capture.entity(c.entity, origin.x, origin.y, origin.z, partialTick = 1f, stillStream, viewer = false)
                    included += c
                }
                val emitters = if (stillStream.builder.isEmpty) SectionEmitters.EMPTY
                else emitterCollector.collect(origin) {
                    stillStream.builder.collectEmitters(this, feature = true, stillStream::ownerAt)
                }
                val mesh = stillStream.builder.build()
                val awaited = textures.takeCompositeMisses()
                if (mesh.triangleCount == 0) {
                    dropSlot(section, token) { lightSink.removeEntitySection(key) }
                    for (c in included) c.inStillBlas = true
                    stillTextures.attach(section, EMPTY_INT_SET, awaited)
                } else {
                    out += PendingStillMesh(section, key, true, mesh, emitters, collectUsedTextures(mesh), awaited, included)
                }
            }
            dirtyEntitySections.clear()
        }
        stillInBuild = out
        return out
    }

    fun landStillBatch(pending: List<PendingStillMesh>, blases: List<StaticBlas>) {
        val replaced = context.lastSubmittedToken()
        stillInBuild = emptyList()
        for (i in pending.indices) {
            val item = pending[i]
            val blas = blases[i]
            if (!item.isCurrent) {
                blas.retired = true; blas.close()
                continue
            }
            val liveSlot = item.slot
            val hadPrev = liveSlot.still != null
            stillTextures.attach(liveSlot, item.textures, item.awaited)
            liveSlot.still?.let { blasManager.retire(replaced, it) }
            val lightBase = if (item.isEntity) lightSink.putEntitySection(item.key, item.emitters)
            else lightSink.putFeatureSection(item.key, item.emitters)
            blas.lightBase = lightBase
            blas.ownerKey = item.key
            liveSlot.still = blas
            for (c in item.includedEntities) c.inStillBlas = true
            if (!hadPrev) {
                stillCount++
                stillTopologyRevision++
            }
            stillRevision++
        }
    }

    fun recordDynamic(cmd: VkCommandBuffer, arenas: UploadArenas): List<DynamicBlasHandle> {
        val requests = ArrayList<DynamicBuildRequest>(MAX_DYNAMIC_SLOTS)
        val requestSlots = ArrayList<DynamicSlot>(MAX_DYNAMIC_SLOTS)
        var copiedDirect = false
        FrameInstrumentation.cpu("feature-upload").use {
            for (slot in dynamicSlots) {
                if (!slot.dirty) continue
                if (slot.triangleCount == 0) {
                    slot.blas?.let { unsealedDynamicRetires += it }
                    slot.blas = null
                    continue
                }
                val mask = maskOf(slot)
                val light = lightBaseOf(slot)
                val stream = slot.streams.current
                val (item, records) = when (slot.part) {
                    SlotPart.PARTICLES -> stageParticlesSlot(cmd, arenas, stream, mask)
                    SlotPart.MODELS -> stageDynamicSlot(cmd, arenas, stream.builder, stream, light, mask)
                    SlotPart.BLOCKS -> stageDynamicSlot(cmd, arenas, stream.blocks, null, light, mask)
                }
                if (slot.part == SlotPart.BLOCKS || slot.part == SlotPart.MODELS && !stream.builder.isEmpty) copiedDirect = true
                requests += DynamicBuildRequest(item, records)
                requestSlots += slot
                slot.recordMeta(preparedAnchor, light, mask)
            }
        }
        for (streams in listOf(worldStreams, viewerStreams)) if (dynamicSlots.any { it.dirty && it.streams === streams }) streams.swap()
        dynamicSlots.forEach { it.dirty = false }

        if (requests.isNotEmpty()) {
            if (poser.hasWork) {
                FrameInstrumentation.gpu(cmd, "feature-pose").use { poser.flush(cmd, arenas) }
            } else if (copiedDirect) {
                cmd.barrierAfterTransfer()
            }
            val builtBlases = FrameInstrumentation.gpu(cmd, "feature-blas").use {
                blasManager.buildDynamicBatch(cmd, arenas, requests)
            }
            for ((slot, blas) in requestSlots.zip(builtBlases)) {
                slot.blas?.let { unsealedDynamicRetires += it }
                slot.blas = blas
            }
        }
        return activeDynamicHandles()
    }

    fun activeDynamicHandles(): List<DynamicBlasHandle> {
        activeHandles.clear()
        for (slot in dynamicSlots) slot.blas?.let { activeHandles += it.handle }
        return activeHandles
    }

    private fun maskOf(slot: DynamicSlot): Int = if (slot.streams.viewer) preparedViewerMask else TerrainLayout.INSTANCE_MASK_OPAQUE

    private fun lightBaseOf(slot: DynamicSlot): Int = if (slot.part == SlotPart.PARTICLES) 0 else preparedLightBase

    private fun stillOnTheWay() = queuedStillBlockEntities.values.asSequence() + stillInBuild

    private fun refreshTextures(changed: IntArray) {
        fun redrawn(user: TextureUser) = changed.any { user.textures.contains(it) }
        fun outdated(user: TextureUser) = redrawn(user) || user.awaited.any(textures::isCompositeReady)
        if (changed.isNotEmpty()) capture.forgetTextures(changed)
        if (changed.isNotEmpty() || entityTextures.waiting > 0) {
            dynamicEntityCache.values.removeIf { entry -> outdated(entry).also { if (it) entityTextures.release(entry) } }
        }
        if (changed.isEmpty() && stillTextures.waiting == 0) return
        for (e in sections.long2ObjectEntrySet()) if (outdated(e.value)) stale.add(e.longKey)
        for (e in staticEntities.long2ObjectEntrySet()) if (outdated(e.value)) dirtyEntitySections.add(e.longKey)
        for (item in stillOnTheWay()) if (redrawn(item)) (if (item.isEntity) dirtyEntitySections else stale).add(item.key)
    }

    private fun itemKey(stack: ItemStack) = if (stack.isEmpty) null else ItemKey(stack.item, stack.count, stack.componentsPatch)

    private fun staticKey(entity: Entity, level: ClientLevel, partialTick: Float, textMode: FloatingTextMode): Any? {
        if (entity !is Display && entity !is ItemFrame && entity !is Painting && entity !is ArmorStand) return null
        if (entity.isPassenger || entity.x != entity.xo || entity.y != entity.yo || entity.z != entity.zo) return null
        val fire = if (entity.isOnFire) 1 else 0
        return when (entity) {
            is Display -> {
                if (entity.billboardConstraints != Display.BillboardConstraints.FIXED ||
                    entity.yRot != entity.yRotO || entity.xRot != entity.xRotO ||
                    entity.calculateInterpolationProgress(partialTick) < 1f
                ) return null
                val rs = entity.renderState() ?: return null
                val sub: Any = when (entity) {
                    is Display.BlockDisplay -> entity.blockRenderState() ?: return null
                    is Display.TextDisplay -> entity.textRenderState() ?: return null
                    is Display.ItemDisplay -> entity.itemRenderState()?.let { it.itemTransform() to itemKey(it.itemStack()) } ?: return null
                    else -> return null
                }
                EntityStateKey(entity.x, entity.y, entity.z, entity.yRot, entity.xRot, fire or (if (entity.isCurrentlyGlowing) 2 else 0), rs, sub)
            }
            is ItemFrame -> if (entity.hasCustomName() && textMode == FloatingTextMode.RAYTRACED) null
            else EntityStateKey(entity.x, entity.y, entity.z, 0f, 0f, fire or (if (entity.isInvisible) 2 else 0) or (entity.rotation shl 2), entity.direction, itemKey(entity.item))
            is Painting -> EntityStateKey(entity.x, entity.y, entity.z, 0f, 0f, fire, entity.direction, entity.variant)
            is ArmorStand -> {
                if (entity.yBodyRot != entity.yBodyRotO || entity.yHeadRot != entity.yHeadRotO ||
                    entity.hurtTime != 0 || (level.gameTime - entity.lastHit) <= ArmorStand.WOBBLE_TIME ||
                    (entity.isCustomNameVisible && entity.hasCustomName() && textMode == FloatingTextMode.RAYTRACED)
                ) return null
                val flags = fire or (if (entity.isSmall) 2 else 0) or (if (entity.showArms()) 4 else 0) or
                    (if (entity.showBasePlate()) 8 else 0) or (if (entity.isInvisible) 16 else 0) or (if (entity.isMarker) 32 else 0)
                ArmorStandKey(
                    entity.x, entity.y, entity.z, entity.yBodyRot, entity.yHeadRot, flags,
                    entity.headPose, entity.bodyPose, entity.leftArmPose, entity.rightArmPose, entity.leftLegPose, entity.rightLegPose,
                    itemKey(entity.getItemBySlot(EquipmentSlot.MAINHAND)),
                    itemKey(entity.getItemBySlot(EquipmentSlot.OFFHAND)),
                    itemKey(entity.getItemBySlot(EquipmentSlot.FEET)),
                    itemKey(entity.getItemBySlot(EquipmentSlot.LEGS)),
                    itemKey(entity.getItemBySlot(EquipmentSlot.CHEST)),
                    itemKey(entity.getItemBySlot(EquipmentSlot.HEAD)),
                )
            }
            else -> null
        }
    }

    private fun restingEntity(entity: Entity): CachedEntity? {
        val section = entitySectionById.get(entity.id)
        return if (section == NO_SECTION) null else staticEntities.get(section)?.entities?.get(entity.id)
    }

    private fun captureDynamicEntity(
        entity: Entity, anchor: BlockPos, partialTick: Float, tick: Int, epoch: Int, frame: Int, camQ: Quaternionfc,
    ) {
        val id = entity.id
        val existing = dynamicEntityCache.get(id)
        if (existing != null && existing.state == EntityCacheState.TIME_CONSTANT &&
            existing.entity === entity && existing.checkedTick == tick && existing.checkedEpoch == epoch &&
            existing.anchorX == anchor.x && existing.anchorY == anchor.y && existing.anchorZ == anchor.z &&
            existing.sameCamera(camQ)
        ) {
            existing.seenFrame = frame
            existing.appendTo(dynamicStream, id.toLong())
            return
        }
        if (entity.tickCount == 0 || entity.isPassenger || (entity as? Leashable)?.leashHolder != null) {
            if (existing != null) {
                dynamicEntityCache.remove(id)
                entityTextures.release(existing)
            }
            capture.entity(entity, anchor.x, anchor.y, anchor.z, partialTick, dynamicStream, false)
            return
        }
        val dataVer = (entity.entityData as VersionedEntityData).`lumina$version`()
        val pktVer = if (entityMutationVersions.isEmpty()) 0 else entityMutationVersions.get(id)
        val sameState = existing != null && existing.matches(entity, anchor, dataVer, pktVer, camQ)
        if (sameState) {
            existing.seenFrame = frame
            existing.checkedTick = tick
            existing.checkedEpoch = epoch
            when (existing.state) {
                EntityCacheState.TIME_CONSTANT -> {
                    existing.appendTo(dynamicStream, id.toLong())
                    return
                }
                EntityCacheState.PROBING_TICK, EntityCacheState.TICK_ANIMATED -> {
                    if (existing.capturedTick == tick) {
                        existing.appendTo(dynamicStream, id.toLong())
                        return
                    }
                }
                EntityCacheState.PROBING_SUBTICK -> {
                    if (existing.capturedTick == tick && existing.capturedPartialTick == partialTick) {
                        existing.appendTo(dynamicStream, id.toLong())
                        return
                    }
                }
                EntityCacheState.SUBTICK_ANIMATED -> {
                    capture.entity(entity, anchor.x, anchor.y, anchor.z, partialTick, dynamicStream, false)
                    return
                }
            }
        }
        textures.takeCompositeMisses()
        entityScratchStream.clear()
        capture.entity(entity, anchor.x, anchor.y, anchor.z, partialTick, entityScratchStream, false)
        val awaited = textures.takeCompositeMisses()
        val camDep = capture.lastCaptureCameraDependent ||
            (entity is Display && entity.billboardConstraints != Display.BillboardConstraints.FIXED)
        if (!sameState) {
            val entry = existing ?: CachedDynamicEntity().also { dynamicEntityCache.put(id, it) }
            entry.copyFrom(entityScratchStream)
            entityTextures.attach(entry, collectStreamTextures(entityScratchStream), awaited)
            entry.record(entity, anchor, dataVer, pktVer, tick, partialTick, camDep, camQ)
            entry.state = EntityCacheState.PROBING_SUBTICK
            entry.seenFrame = frame
            entry.checkedTick = tick
            entry.checkedEpoch = epoch
        } else {
            val entry = checkNotNull(existing)
            val identical = entry.contentEquals(entityScratchStream)
            when (entry.state) {
                EntityCacheState.PROBING_SUBTICK -> {
                    if (identical) {
                        entry.state = if (entry.capturedTick != tick) EntityCacheState.TIME_CONSTANT else EntityCacheState.PROBING_TICK
                    } else {
                        entry.state = EntityCacheState.SUBTICK_ANIMATED
                        entry.clearGeometry()
                        entityTextures.release(entry)
                    }
                }
                EntityCacheState.PROBING_TICK, EntityCacheState.TICK_ANIMATED -> {
                    if (identical) {
                        entry.state = EntityCacheState.TIME_CONSTANT
                    } else {
                        entry.copyFrom(entityScratchStream)
                        entityTextures.attach(entry, collectStreamTextures(entityScratchStream), awaited)
                        entry.state = EntityCacheState.TICK_ANIMATED
                    }
                }
                else -> Unit
            }
            entry.capturedTick = tick
            entry.capturedPartialTick = partialTick
            entry.checkedTick = tick
            entry.checkedEpoch = epoch
            entry.cameraDependent = camDep
            if (camDep) {
                entry.camQx = camQ.x(); entry.camQy = camQ.y(); entry.camQz = camQ.z(); entry.camQw = camQ.w()
            }
        }
        dynamicStream.appendFrom(entityScratchStream, LightOwner.Kind.ENTITY, id.toLong())
    }

    private fun captureEntities(level: ClientLevel, cameraPos: Vec3, anchor: BlockPos) {
        val mc = Minecraft.getInstance()
        val camera = mc.gameRenderer.mainCamera()
        val camQ = camera.rotation()
        val viewer = camera.entity().takeUnless { camera.isDetached }
        val textMode = LuminaConfig.floatingTextMode
        if (textMode != lastFloatingTextMode) {
            lastFloatingTextMode = textMode
            dirtyEntitySections.addAll(staticEntities.keys)
            clearDynamicEntityCache()
        }
        val frame = ++entityFrame
        val tick = mc.gui.hud.guiTicks
        val epoch = VersionedEntityData.clientEpoch()
        val pruneTick = tick != lastAnimatedPruneTick
        if (pruneTick) {
            lastAnimatedPruneTick = tick
            if (!animatedEntities.isEmpty()) {
                val ait = animatedEntities.iterator()
                while (ait.hasNext()) if (level.getEntity(ait.nextInt()) == null) ait.remove()
            }
            if (!entityMutationVersions.isEmpty()) {
                val mit = entityMutationVersions.int2IntEntrySet().fastIterator()
                while (mit.hasNext()) if (level.getEntity(mit.next().intKey) == null) mit.remove()
            }
        }
        for (entity in level.entitiesForRendering()) {
            val isViewer = entity === viewer
            if (isViewer && LuminaConfig.selfMode == SelfMode.HIDDEN || entity is LocalPlayer && entity !== camera.entity()) continue
            if (!isViewer && !entity.shouldRender(cameraPos.x, cameraPos.y, cameraPos.z)) continue
            if (entity is Display.TextDisplay && textMode == FloatingTextMode.RASTERIZED) continue
            val partialTick = mc.deltaTracker.getGameTimeDeltaPartialTick(!level.tickRateManager().isEntityFrozen(entity))
            if (isViewer) {
                capture.entity(entity, anchor.x, anchor.y, anchor.z, partialTick, viewerStream, true)
                continue
            }
            if (animatedEntities.contains(entity.id)) {
                captureDynamicEntity(entity, anchor, partialTick, tick, epoch, frame, camQ)
                continue
            }
            val resting = restingEntity(entity)
            if (resting != null && resting.entity === entity && resting.checkedTick == tick) {
                resting.seenFrame = frame
                if (!resting.inStillBlas) captureDynamicEntity(entity, anchor, partialTick, tick, epoch, frame, camQ)
                continue
            }
            val key = staticKey(entity, level, partialTick, textMode)
            if (key != null) {
                val id = entity.id
                val secKey = SectionPos.asLong(entity.blockPosition())
                val prevSecKey = entitySectionById.get(id)
                val existing = if (prevSecKey == secKey) staticEntities.get(secKey)?.entities?.get(id) else null
                if (existing != null && existing.key == key) {
                    existing.entity = entity; existing.seenFrame = frame; existing.checkedTick = tick
                    if (!existing.inStillBlas) captureDynamicEntity(entity, anchor, partialTick, tick, epoch, frame, camQ)
                    continue
                }
                if (prevSecKey != NO_SECTION) {
                    staticEntities.get(prevSecKey)?.entities?.remove(id)
                    entitySectionById.remove(id)
                    dirtyEntitySections.add(prevSecKey)
                    animatedEntities.add(id)
                    captureDynamicEntity(entity, anchor, partialTick, tick, epoch, frame, camQ)
                    continue
                }
                val sec = staticEntities.get(secKey) ?: EntitySection().also { staticEntities.put(secKey, it) }
                sec.entities.put(id, CachedEntity(entity, key, frame, tick, inStillBlas = false))
                entitySectionById.put(id, secKey); dirtyEntitySections.add(secKey)
                captureDynamicEntity(entity, anchor, partialTick, tick, epoch, frame, camQ)
                continue
            }
            val id = entity.id
            if (!entitySectionById.isEmpty()) {
                val prevSecKey = entitySectionById.remove(id)
                if (prevSecKey != NO_SECTION) {
                    staticEntities.get(prevSecKey)?.entities?.remove(id); dirtyEntitySections.add(prevSecKey)
                    animatedEntities.add(id)
                }
            }
            captureDynamicEntity(entity, anchor, partialTick, tick, epoch, frame, camQ)
        }
        if (!entitySectionById.isEmpty()) {
            val it = entitySectionById.int2LongEntrySet().fastIterator()
            while (it.hasNext()) {
                val e = it.next()
                val secKey = e.longValue
                val sec = staticEntities.get(secKey)
                if (sec?.entities?.get(e.intKey)?.seenFrame != frame) {
                    sec?.entities?.remove(e.intKey); dirtyEntitySections.add(secKey); it.remove()
                }
            }
        }
        if (pruneTick && !dynamicEntityCache.isEmpty()) {
            val dit = dynamicEntityCache.int2ObjectEntrySet().fastIterator()
            while (dit.hasNext()) {
                val entry = dit.next().value
                if (entry.seenFrame != frame) {
                    entityTextures.release(entry)
                    dit.remove()
                }
            }
        }
    }

    private fun captureAnimated(cameraPos: Vec3, anchor: BlockPos, partialTick: Float) {
        for (section in sections.values) for (be in section.animated) {
            if (capture.rendererOf(be)?.shouldRender(be, cameraPos) == true) {
                capture.blockEntity(be, anchor.x, anchor.y, anchor.z, partialTick, dynamicStream)
            }
        }
    }

    private fun stageParticlesSlot(
        cmd: VkCommandBuffer,
        arenas: UploadArenas,
        posed: FeatureStream,
        mask: Int,
    ): Pair<DynamicBlasItem, GpuBufferPool.Slice> {
        val count = posed.particleCount
        val triangles = count * 2
        val positions = arenas.scratch.allocate(triangles * TerrainLayout.TRIANGLE_VERTEX_BYTES, 16L)
        val recordsSlice = blasManager.allocateDynamicRecords(count * TriangleRecord.BYTES.toLong())
        val recordsAddr = recordsSlice.deviceAddress()
        poser.queueParticles(cmd, arenas, posed, positions.address, recordsAddr)
        val geom = BlasGeometry(triangles, false, count, true)
        return DynamicBlasItem(listOf(geom), positions.address, recordsAddr, 0, mask, preparedAnchor.x, preparedAnchor.y, preparedAnchor.z) to recordsSlice
    }

    /** Per geometry: captured quads, posed quads, then loose triangles; the shared records need quads first. */
    private fun stageDynamicSlot(
        cmd: VkCommandBuffer,
        arenas: UploadArenas,
        mesh: MeshBucketBuilder,
        posed: FeatureStream?,
        lightBase: Int,
        mask: Int,
    ): Pair<DynamicBlasItem, GpuBufferPool.Slice> {
        val feature = posed != null
        val solidGpuQuads = posed?.opaque?.faces ?: 0
        val otherGpuQuads = posed?.nonOpaque?.faces ?: 0
        val solid = BlasGeometry(mesh.opaqueTriCount + solidGpuQuads * 2, true, mesh.opaqueQuadCount + solidGpuQuads, feature)
        val other = BlasGeometry(mesh.nonOpaqueTriCount + otherGpuQuads * 2, false, mesh.nonOpaqueQuadCount + otherGpuQuads, feature)
        val triangles = solid.triangleCount + other.triangleCount
        val positions = arenas.scratch.allocate(triangles * TerrainLayout.TRIANGLE_VERTEX_BYTES, 16L)
        val recordsSlice = blasManager.allocateDynamicRecords((triangles - solid.quadCount - other.quadCount) * TriangleRecord.BYTES.toLong())
        val recordsAddr = recordsSlice.deviceAddress()

        if (mesh.triangleCount > 0) {
            val positionStage = arenas.staging.allocate(mesh.triangleCount * TerrainLayout.TRIANGLE_VERTEX_BYTES, 16L)
            val recordStage = arenas.staging.allocate(mesh.recordCount * TriangleRecord.BYTES.toLong(), 32L)
            mesh.writePositions(positionStage.mapped().order(ByteOrder.LITTLE_ENDIAN))
            mesh.writeRecords(recordStage.mapped().order(ByteOrder.LITTLE_ENDIAN))
            fun copy(fromTriangle: Int, fromRecord: Int, toTriangle: Int, toRecord: Int, triangleCount: Int, recordCount: Int) {
                if (triangleCount == 0) return
                cmd.copyBuffer(
                    positionStage.buffer.handle(), positions.buffer.handle(), triangleCount * TerrainLayout.TRIANGLE_VERTEX_BYTES,
                    positionStage.offset + fromTriangle * TerrainLayout.TRIANGLE_VERTEX_BYTES,
                    positions.offset + toTriangle * TerrainLayout.TRIANGLE_VERTEX_BYTES,
                )
                cmd.copyBuffer(
                    recordStage.buffer.handle(), recordsSlice.handle, recordCount * TriangleRecord.BYTES.toLong(),
                    recordStage.offset + fromRecord * TriangleRecord.BYTES, toRecord.toLong() * TriangleRecord.BYTES,
                )
            }
            fun copyGeometry(fromTriangle: Int, toTriangle: Int, fromRecord: Int, toRecord: Int, quads: Int, all: Int, gpuQuads: Int) {
                copy(fromTriangle, fromRecord, toTriangle, toRecord, quads * 2, quads)
                val loose = all - quads * 2
                copy(fromTriangle + quads * 2, fromRecord + quads, toTriangle + (quads + gpuQuads) * 2, toRecord + quads + gpuQuads, loose, loose)
            }
            copyGeometry(0, 0, 0, 0, mesh.opaqueQuadCount, mesh.opaqueTriCount, solidGpuQuads)
            copyGeometry(
                mesh.opaqueTriCount, solid.triangleCount, mesh.opaqueTriCount - mesh.opaqueQuadCount, solid.triangleCount - solid.quadCount,
                mesh.nonOpaqueQuadCount, mesh.nonOpaqueTriCount, otherGpuQuads,
            )
        }
        if (posed != null) {
            fun positionAt(triangle: Int) = positions.address + triangle * TerrainLayout.TRIANGLE_VERTEX_BYTES
            fun recordAt(record: Int) = recordsAddr + record * TriangleRecord.BYTES.toLong()
            poser.queue(posed.opaque, positionAt(mesh.opaqueQuadCount * 2), recordAt(mesh.opaqueQuadCount))
            val otherRecords = solid.triangleCount - solid.quadCount + mesh.nonOpaqueQuadCount
            val otherTriangles = solid.triangleCount + mesh.nonOpaqueQuadCount * 2
            poser.queue(posed.nonOpaque, positionAt(otherTriangles), recordAt(otherRecords))
        }
        val geoms = if (solid.triangleCount > 0 && other.triangleCount > 0) listOf(solid, other)
        else if (solid.triangleCount > 0) listOf(solid) else listOf(other)
        return DynamicBlasItem(geoms, positions.address, recordsAddr, lightBase, mask, preparedAnchor.x, preparedAnchor.y, preparedAnchor.z) to recordsSlice
    }

    fun forEachStill(action: (Long, StaticBlas) -> Unit) {
        for (e in sections.long2ObjectEntrySet()) e.value.still?.let { action(e.longKey, it) }
        for (e in staticEntities.long2ObjectEntrySet()) e.value.still?.let { action(e.longKey, it) }
    }

    fun seal(token: CompletionToken) {
        poser.seal(token)
        if (unsealedDynamicRetires.isNotEmpty()) {
            for (old in unsealedDynamicRetires) blasManager.retire(token, old)
            unsealedDynamicRetires.clear()
        }
    }

    fun clear(token: CompletionToken) {
        sections.values.forEach { s -> s.still?.let { blasManager.retire(token, it) } }
        staticEntities.values.forEach { s -> s.still?.let { blasManager.retire(token, it) } }
        for (slot in dynamicSlots) {
            slot.blas?.let { blasManager.retire(token, it) }
            slot.blas = null; slot.dirty = false
        }
        for (old in unsealedDynamicRetires) blasManager.retire(token, old)
        unsealedDynamicRetires.clear()
        sections.clear(); staticEntities.clear(); entitySectionById.clear(); animatedEntities.clear(); dirtyEntitySections.clear()
        clearDynamicEntityCache(); entityMutationVersions.clear(); pendingBlockEventSections.clear()
        lastMovingLights = emptyList()
        stillTextures.clear(); owners.clear(); stale.clear(); queuedStillBlockEntities.clear(); stillInBuild = emptyList(); stillCount = 0; stillRevision++; stillTopologyRevision++
        dynamicRevision++; needsDynamicGpu = false
        capture.forgetMaterials(); shapes.clear(); poser.forgetShapes()
        lightSink.clearFeatures()
    }

    override fun close() {
        sections.values.forEach { it.still?.close() }
        staticEntities.values.forEach { it.still?.close() }
        for (slot in dynamicSlots) {
            slot.blas?.close(); slot.blas = null
        }
        unsealedDynamicRetires.forEach(CachedDynamicBlas::close); unsealedDynamicRetires.clear()
        sections.clear(); staticEntities.clear(); entitySectionById.clear(); animatedEntities.clear(); dirtyEntitySections.clear()
        stillTextures.clear(); queuedStillBlockEntities.clear(); stillInBuild = emptyList()
        poser.close()
    }

    companion object {
        const val MAX_DYNAMIC_SLOTS = 5
        private const val NO_SECTION = Long.MIN_VALUE
        private val EMPTY_INT_SET = IntOpenHashSet(0)
    }
}
