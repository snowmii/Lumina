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
    internal class PendingStillMesh(
        val slot: StillSlot,
        val key: Long,
        val isEntity: Boolean,
        val mesh: MeshBucket,
        val emitters: SectionEmitters,
        val usedTextures: IntOpenHashSet,
        val awaited: List<Any>,
        val includedEntities: List<CachedEntity>,
    )

    internal open class StillSlot {
        var still: StaticBlas? = null
        var textures: IntOpenHashSet = EMPTY_INT_SET
        var awaited: List<Any> = emptyList()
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

    private class DynamicSlotCache {
        var blas: CachedDynamicBlas? = null
        var anchorX = 0
        var anchorY = 0
        var anchorZ = 0
        var lightBase = 0
        var mask = 0
        var dirty = false
        var nonEmpty = false
        var hasSnapshot = false

        fun matches(
            srcMesh: MeshBucketBuilder?, prevMesh: MeshBucketBuilder?,
            srcPosed: FeatureStream?, prevPosed: FeatureStream?, particlesOnly: Boolean,
            ax: Int, ay: Int, az: Int, light: Int, m: Int,
        ): Boolean {
            if (blas == null || !hasSnapshot) return false
            if (anchorX != ax || anchorY != ay || anchorZ != az || lightBase != light || mask != m) return false
            if (particlesOnly) {
                return srcPosed != null && prevPosed != null && prevPosed.particlesEqual(srcPosed)
            }
            if (srcMesh != null && prevMesh != null && !prevMesh.contentEquals(srcMesh)) return false
            if (srcPosed != null && prevPosed != null) {
                if (!prevPosed.opaque.contentEquals(srcPosed.opaque)) return false
                if (!prevPosed.nonOpaque.contentEquals(srcPosed.nonOpaque)) return false
            }
            return true
        }

        fun recordMeta(ax: Int, ay: Int, az: Int, light: Int, m: Int) {
            anchorX = ax; anchorY = ay; anchorZ = az; lightBase = light; mask = m; hasSnapshot = true
        }
    }

    private enum class EntityCacheState { PROBING_SUBTICK, PROBING_TICK, TICK_ANIMATED, TIME_CONSTANT, SUBTICK_ANIMATED }

    private class CachedDynamicEntity {
        val opaque = Placements()
        val nonOpaque = Placements()
        var builder: MeshBucketBuilder? = null
        var blocks: MeshBucketBuilder? = null
        var textures: IntOpenHashSet = EMPTY_INT_SET
        var awaited: List<Any> = emptyList()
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
    private var dynamicStream = FeatureStream(posesOnGpu = true)
    private var prevDynamicStream = FeatureStream(posesOnGpu = true)
    private var viewerStream = FeatureStream(posesOnGpu = true)
    private var prevViewerStream = FeatureStream(posesOnGpu = true)
    private val entityScratchStream = FeatureStream(posesOnGpu = true)
    private val stillStream = FeatureStream(posesOnGpu = false)
    private val probeStream0 = FeatureStream(posesOnGpu = false)
    private val probeStream1 = FeatureStream(posesOnGpu = false)
    private val emitterCollector = EmitterCollector()
    private var lastMovingLights: List<SurfaceLight> = emptyList()
    private val dynamicSlots = Array(MAX_DYNAMIC_SLOTS) { DynamicSlotCache() }
    private val activeHandles = ArrayList<DynamicBlasHandle>(MAX_DYNAMIC_SLOTS)
    private val unsealedDynamicRetires = ArrayList<CachedDynamicBlas>(MAX_DYNAMIC_SLOTS)
    private val queuedStillBlockEntities = Long2ObjectOpenHashMap<PendingStillMesh>()
    private val owners = Long2ObjectOpenHashMap<List<BlockEntity>>()
    private val sections = Long2ObjectOpenHashMap<Section>()
    private val staticEntities = Long2ObjectOpenHashMap<EntitySection>()
    private val entitySectionById = Int2LongOpenHashMap().apply { defaultReturnValue(NO_SECTION) }
    private val animatedEntities = IntOpenHashSet()
    private val dynamicEntityCache = Int2ObjectOpenHashMap<CachedDynamicEntity>()
    private val cachedEntityTextureRefs = Int2IntOpenHashMap()
    private var cachedEntityAwaited = 0
    private val entityMutationVersions = Int2IntOpenHashMap()
    private var lastAnimatedPruneTick = Int.MIN_VALUE
    private val dirtyEntitySections = LongOpenHashSet()
    private val stillTextureRefs = Int2IntOpenHashMap()
    private val stale = LongOpenHashSet()
    private val sectionsToRecheck = LongArrayList()
    private val pendingBlockEventSections = LongOpenHashSet()
    private var pendingBlockEventTick = Int.MIN_VALUE
    private var awaitedSlots = 0
    private var entityFrame = 0
    private var lastFloatingTextMode = LuminaConfig.floatingTextMode
    private var preparedAnchorX = 0
    private var preparedAnchorY = 0
    private var preparedAnchorZ = 0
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

    private fun releaseSlotMeta(slot: StillSlot) {
        if (slot.textures.isNotEmpty()) {
            val it = slot.textures.iterator()
            while (it.hasNext()) {
                val idx = it.nextInt()
                if (stillTextureRefs.addTo(idx, -1) <= 1) stillTextureRefs.remove(idx)
            }
            slot.textures = EMPTY_INT_SET
        }
        if (slot.awaited.isNotEmpty()) {
            awaitedSlots--
            slot.awaited = emptyList()
        }
    }

    private fun dropSlot(slot: StillSlot, token: CompletionToken, removeLights: (() -> Unit)?) {
        releaseSlotMeta(slot)
        slot.still?.let {
            blasManager.retire(token, it); removeLights?.invoke(); slot.still = null; stillCount--; stillRevision++
            if (removeLights != null) stillTopologyRevision++
        }
    }

    private fun releaseCachedEntityMeta(entry: CachedDynamicEntity) {
        if (entry.textures.isNotEmpty()) {
            val it = entry.textures.iterator()
            while (it.hasNext()) {
                val idx = it.nextInt()
                if (cachedEntityTextureRefs.addTo(idx, -1) <= 1) cachedEntityTextureRefs.remove(idx)
            }
            entry.textures = EMPTY_INT_SET
        }
        if (entry.awaited.isNotEmpty()) {
            cachedEntityAwaited--
            entry.awaited = emptyList()
        }
    }

    private fun attachCachedEntityMeta(entry: CachedDynamicEntity, stream: FeatureStream, awaited: List<Any>) {
        releaseCachedEntityMeta(entry)
        val used = collectStreamTextures(stream)
        entry.textures = used
        if (used.isNotEmpty()) {
            val it = used.iterator()
            while (it.hasNext()) cachedEntityTextureRefs.addTo(it.nextInt(), 1)
        }
        entry.awaited = awaited
        if (awaited.isNotEmpty()) cachedEntityAwaited++
    }

    private fun clearDynamicEntityCache() {
        dynamicEntityCache.clear()
        cachedEntityTextureRefs.clear()
        cachedEntityAwaited = 0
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
            stillTextureRefs.get(index) > 0 || cachedEntityTextureRefs.get(index) > 0
        }
        refreshTextures(if (retired.isEmpty()) changedTextures else changedTextures + retired)
        val tick = Minecraft.getInstance().gui.hud.guiTicks
        if (!pendingBlockEventSections.isEmpty() && tick != pendingBlockEventTick) {
            stale.addAll(pendingBlockEventSections)
            pendingBlockEventSections.clear()
        }
        val recheck = nextSectionToRecheck(cameraPos)
        classifyStaleBlockEntities(level, if (recheck != NO_SECTION && stale.add(recheck)) recheck else NO_SECTION)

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
        preparedAnchorX = anchor.x; preparedAnchorY = anchor.y; preparedAnchorZ = anchor.z

        var anyGpu = false
        var anyRevisionChange = false
        FrameInstrumentation.cpu("dynamic-diff").use {
            for (slotIdx in 0..<MAX_DYNAMIC_SLOTS) {
                val slot = dynamicSlots[slotIdx]
                val particlesOnly = slotIdx == PARTICLE_SLOT
                val srcMesh = slotMesh(slotIdx, current = true)
                val prevMesh = slotMesh(slotIdx, current = false)
                val srcPosed = slotPosed(slotIdx, current = true)
                val prevPosed = slotPosed(slotIdx, current = false)
                val mask = slotMask(slotIdx)
                val light = if (particlesOnly) 0 else preparedLightBase
                val triCount = if (particlesOnly) {
                    (srcPosed?.particleCount ?: 0) * 2
                } else {
                    (srcMesh?.triangleCount ?: 0) + (srcPosed?.let { (it.opaque.faces + it.nonOpaque.faces) * 2 } ?: 0)
                }
                slot.nonEmpty = triCount > 0
                if (triCount == 0) {
                    slot.dirty = slot.blas != null
                    if (slot.dirty) anyRevisionChange = true
                } else {
                    val unchanged = slot.matches(
                        srcMesh, prevMesh, srcPosed, prevPosed, particlesOnly,
                        preparedAnchorX, preparedAnchorY, preparedAnchorZ, light, mask,
                    )
                    slot.dirty = !unchanged
                    if (!unchanged) {
                        anyGpu = true
                        anyRevisionChange = true
                    }
                }
            }
        }
        needsDynamicGpu = anyGpu
        if (anyRevisionChange) dynamicRevision++
    }

    /** A block entity can start to move with no word from the game, so the sections in sight are looked at again in turn, one per frame. */
    private fun nextSectionToRecheck(cameraPos: Vec3): Long {
        if (sectionsToRecheck.isEmpty) for (e in owners.long2ObjectEntrySet()) {
            if (e.value.any { capture.rendererOf(it)?.shouldRender(it, cameraPos) == true }) sectionsToRecheck.add(e.longKey)
        }
        return if (sectionsToRecheck.isEmpty) NO_SECTION else sectionsToRecheck.popLong()
    }

    /** In the [recheck] section nothing goes from moving to still: its still mesh lands frames later, so it would blink. */
    private fun classifyStaleBlockEntities(level: ClientLevel, recheck: Long = NO_SECTION) {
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
                    if (awaited.isNotEmpty()) {
                        awaitedSlots++; section.awaited = awaited
                    }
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

    fun drainPendingStill(level: ClientLevel): List<PendingStillMesh> {
        classifyStaleBlockEntities(level)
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
                    if (awaited.isNotEmpty()) {
                        awaitedSlots++; section.awaited = awaited
                    }
                } else {
                    out += PendingStillMesh(section, key, true, mesh, emitters, collectUsedTextures(mesh), awaited, included)
                }
            }
            dirtyEntitySections.clear()
        }
        return out
    }

    fun landStillBatch(pending: List<PendingStillMesh>, blases: List<StaticBlas>) {
        val replaced = context.lastSubmittedToken()
        for (i in pending.indices) {
            val item = pending[i]
            val blas = blases[i]
            val liveSlot: StillSlot? = if (item.isEntity) staticEntities.get(item.key) else sections.get(item.key)
            if (liveSlot !== item.slot) {
                blas.retired = true; blas.close()
                continue
            }
            val hadPrev = liveSlot.still != null
            releaseSlotMeta(liveSlot)
            liveSlot.still?.let { blasManager.retire(replaced, it) }
            val lightBase = if (item.isEntity) lightSink.putEntitySection(item.key, item.emitters)
            else lightSink.putFeatureSection(item.key, item.emitters)
            blas.lightBase = lightBase
            blas.ownerKey = item.key
            liveSlot.still = blas
            liveSlot.textures = item.usedTextures
            if (item.usedTextures.isNotEmpty()) {
                val tit = item.usedTextures.iterator()
                while (tit.hasNext()) stillTextureRefs.addTo(tit.nextInt(), 1)
            }
            liveSlot.awaited = item.awaited
            if (item.awaited.isNotEmpty()) awaitedSlots++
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
        val requestSlots = IntArray(MAX_DYNAMIC_SLOTS)
        var reqCount = 0
        var copiedDirect = false

        var dynamicChanged = false
        var viewerChanged = false
        FrameInstrumentation.cpu("feature-upload").use {
            for (slotIdx in 0..<MAX_DYNAMIC_SLOTS) {
                val slot = dynamicSlots[slotIdx]
                if (!slot.dirty) continue
                val particlesOnly = slotIdx == PARTICLE_SLOT
                if (slotIdx < 2 || particlesOnly) dynamicChanged = true else viewerChanged = true
                if (!slot.nonEmpty) {
                    slot.blas?.let { unsealedDynamicRetires += it }
                    slot.blas = null
                    slot.hasSnapshot = false
                    slot.dirty = false
                    continue
                }
                val mask = slotMask(slotIdx)
                val light = if (particlesOnly) 0 else preparedLightBase
                val built = if (particlesOnly) {
                    stageParticlesSlot(cmd, arenas, checkNotNull(slotPosed(slotIdx, current = true)), mask)
                } else {
                    val srcMesh = checkNotNull(slotMesh(slotIdx, current = true))
                    val srcPosed = slotPosed(slotIdx, current = true)
                    if (srcMesh.triangleCount > 0) copiedDirect = true
                    stageDynamicSlot(cmd, arenas, srcMesh, srcPosed, light, mask)
                }
                if (built != null) {
                    requests += DynamicBuildRequest(built.first, built.second)
                    requestSlots[reqCount++] = slotIdx
                    slot.recordMeta(preparedAnchorX, preparedAnchorY, preparedAnchorZ, light, mask)
                }
                slot.dirty = false
            }
        }
        if (dynamicChanged) {
            val tmp = dynamicStream; dynamicStream = prevDynamicStream; prevDynamicStream = tmp
            if (!dynamicSlots[0].nonEmpty) dynamicSlots[0].hasSnapshot = false
            if (!dynamicSlots[1].nonEmpty) dynamicSlots[1].hasSnapshot = false
            if (!dynamicSlots[PARTICLE_SLOT].nonEmpty) dynamicSlots[PARTICLE_SLOT].hasSnapshot = false
        }
        if (viewerChanged) {
            val tmp = viewerStream; viewerStream = prevViewerStream; prevViewerStream = tmp
            if (!dynamicSlots[2].nonEmpty) dynamicSlots[2].hasSnapshot = false
            if (!dynamicSlots[3].nonEmpty) dynamicSlots[3].hasSnapshot = false
        }

        if (requests.isNotEmpty()) {
            if (poser.hasWork) {
                FrameInstrumentation.gpu(cmd, "feature-pose").use { poser.flush(cmd, arenas) }
            } else if (copiedDirect) {
                cmd.barrierAfterTransfer()
            }
            val builtBlases = FrameInstrumentation.gpu(cmd, "feature-blas").use {
                blasManager.buildDynamicBatch(cmd, arenas, requests)
            }
            for (i in 0..<reqCount) {
                val slot = dynamicSlots[requestSlots[i]]
                slot.blas?.let { unsealedDynamicRetires += it }
                slot.blas = builtBlases[i]
            }
        }
        return activeDynamicHandles()
    }

    fun activeDynamicHandles(): List<DynamicBlasHandle> {
        activeHandles.clear()
        for (slot in dynamicSlots) slot.blas?.let { activeHandles += it.handle }
        return activeHandles
    }

    private fun slotMesh(slotIdx: Int, current: Boolean): MeshBucketBuilder? = when (slotIdx) {
        0 -> if (current) dynamicStream.builder else prevDynamicStream.builder
        1 -> if (current) dynamicStream.blocks else prevDynamicStream.blocks
        2 -> if (current) viewerStream.builder else prevViewerStream.builder
        3 -> if (current) viewerStream.blocks else prevViewerStream.blocks
        else -> null
    }

    private fun slotPosed(slotIdx: Int, current: Boolean): FeatureStream? = when (slotIdx) {
        0, PARTICLE_SLOT -> if (current) dynamicStream else prevDynamicStream
        2 -> if (current) viewerStream else prevViewerStream
        else -> null
    }

    private fun slotMask(slotIdx: Int): Int = when (slotIdx) {
        2, 3 -> preparedViewerMask
        else -> TerrainLayout.INSTANCE_MASK_OPAQUE
    }

    private fun refreshTextures(changed: IntArray) {
        if (changed.isNotEmpty()) capture.forgetTextures(changed)
        if ((changed.isNotEmpty() || cachedEntityAwaited > 0) && !dynamicEntityCache.isEmpty()) {
            val dit = dynamicEntityCache.int2ObjectEntrySet().fastIterator()
            while (dit.hasNext()) {
                val entry = dit.next().value
                var hit = false
                if (changed.isNotEmpty() && !entry.textures.isEmpty()) {
                    for (idx in changed) if (entry.textures.contains(idx)) {
                        hit = true; break
                    }
                }
                if (!hit && entry.awaited.isNotEmpty()) {
                    for (a in entry.awaited) if (textures.isCompositeReady(a)) {
                        hit = true; break
                    }
                }
                if (hit) {
                    releaseCachedEntityMeta(entry)
                    dit.remove()
                }
            }
        }
        if (changed.isEmpty() && awaitedSlots <= 0) return
        fun check(map: Long2ObjectOpenHashMap<out StillSlot>, dirty: LongOpenHashSet) {
            val it = map.long2ObjectEntrySet().fastIterator()
            while (it.hasNext()) {
                val e = it.next()
                val s = e.value
                var hit = false
                if (changed.isNotEmpty() && !s.textures.isEmpty()) {
                    for (idx in changed) if (s.textures.contains(idx)) {
                        hit = true; break
                    }
                }
                if (!hit && s.awaited.isNotEmpty()) {
                    for (a in s.awaited) if (textures.isCompositeReady(a)) {
                        hit = true; break
                    }
                }
                if (hit) dirty.add(e.longKey)
            }
        }
        check(sections, stale); check(staticEntities, dirtyEntitySections)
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
                releaseCachedEntityMeta(existing)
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
            attachCachedEntityMeta(entry, entityScratchStream, awaited)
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
                        releaseCachedEntityMeta(entry)
                    }
                }
                EntityCacheState.PROBING_TICK, EntityCacheState.TICK_ANIMATED -> {
                    if (identical) {
                        entry.state = EntityCacheState.TIME_CONSTANT
                    } else {
                        entry.copyFrom(entityScratchStream)
                        attachCachedEntityMeta(entry, entityScratchStream, awaited)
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
                val sec = staticEntities.get(e.longValue)
                if (sec?.entities?.get(e.intKey)?.seenFrame != frame) {
                    sec?.entities?.remove(e.intKey); it.remove(); dirtyEntitySections.add(e.longValue)
                }
            }
        }
        if (pruneTick && !dynamicEntityCache.isEmpty()) {
            val dit = dynamicEntityCache.int2ObjectEntrySet().fastIterator()
            while (dit.hasNext()) {
                val entry = dit.next().value
                if (entry.seenFrame != frame) {
                    releaseCachedEntityMeta(entry)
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
    ): Pair<DynamicBlasItem, me.snowmii.lumina.vk.memory.GpuBufferPool.Slice>? {
        val count = posed.particleCount
        if (count == 0) return null
        val triangles = count * 2
        val positions = arenas.scratch.allocate(triangles * TerrainLayout.TRIANGLE_VERTEX_BYTES, 16L)
        val recordsSlice = blasManager.allocateDynamicRecords(count * TriangleRecord.BYTES.toLong())
        val recordsAddr = recordsSlice.deviceAddress()
        poser.queueParticles(cmd, arenas, posed, positions.address, recordsAddr)
        val geom = BlasGeometry(triangles, false, count, true)
        return DynamicBlasItem(listOf(geom), positions.address, recordsAddr, 0, mask, preparedAnchorX, preparedAnchorY, preparedAnchorZ) to recordsSlice
    }

    /** Per geometry: captured quads, posed quads, then loose triangles; the shared records need quads first. */
    private fun stageDynamicSlot(
        cmd: VkCommandBuffer,
        arenas: UploadArenas,
        mesh: MeshBucketBuilder,
        posed: FeatureStream?,
        lightBase: Int,
        mask: Int,
    ): Pair<DynamicBlasItem, me.snowmii.lumina.vk.memory.GpuBufferPool.Slice>? {
        val feature = posed != null
        val solidGpuQuads = posed?.opaque?.faces ?: 0
        val otherGpuQuads = posed?.nonOpaque?.faces ?: 0
        val solid = BlasGeometry(mesh.opaqueTriCount + solidGpuQuads * 2, true, mesh.opaqueQuadCount + solidGpuQuads, feature)
        val other = BlasGeometry(mesh.nonOpaqueTriCount + otherGpuQuads * 2, false, mesh.nonOpaqueQuadCount + otherGpuQuads, feature)
        val triangles = solid.triangleCount + other.triangleCount
        if (triangles == 0) return null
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
            poser.queue(cmd, arenas, posed.opaque, positionAt(mesh.opaqueQuadCount * 2), recordAt(mesh.opaqueQuadCount))
            val otherRecords = solid.triangleCount - solid.quadCount + mesh.nonOpaqueQuadCount
            val otherTriangles = solid.triangleCount + mesh.nonOpaqueQuadCount * 2
            poser.queue(cmd, arenas, posed.nonOpaque, positionAt(otherTriangles), recordAt(otherRecords))
        }
        val geoms = if (solid.triangleCount > 0 && other.triangleCount > 0) listOf(solid, other)
        else if (solid.triangleCount > 0) listOf(solid) else listOf(other)
        return DynamicBlasItem(geoms, positions.address, recordsAddr, lightBase, mask, preparedAnchorX, preparedAnchorY, preparedAnchorZ) to recordsSlice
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
            slot.blas = null; slot.dirty = false; slot.nonEmpty = false; slot.hasSnapshot = false
        }
        for (old in unsealedDynamicRetires) blasManager.retire(token, old)
        unsealedDynamicRetires.clear()
        sections.clear(); staticEntities.clear(); entitySectionById.clear(); animatedEntities.clear(); dirtyEntitySections.clear()
        clearDynamicEntityCache(); entityMutationVersions.clear(); pendingBlockEventSections.clear()
        lastMovingLights = emptyList()
        stillTextureRefs.clear(); owners.clear(); stale.clear(); queuedStillBlockEntities.clear(); awaitedSlots = 0; stillCount = 0; stillRevision++; stillTopologyRevision++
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
        stillTextureRefs.clear(); queuedStillBlockEntities.clear(); awaitedSlots = 0
        poser.close()
    }

    companion object {
        const val MAX_DYNAMIC_SLOTS = 5
        private const val PARTICLE_SLOT = 4
        private const val NO_SECTION = Long.MIN_VALUE
        private val EMPTY_INT_SET = IntOpenHashSet(0)
    }
}
