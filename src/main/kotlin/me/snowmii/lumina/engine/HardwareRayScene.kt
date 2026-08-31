package me.snowmii.lumina.engine

import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.LuminaConfig
import me.snowmii.lumina.LuminaFrameProfiler
import net.minecraft.client.Minecraft
import net.minecraft.core.SectionPos
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import org.lwjgl.system.MemoryUtil
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

private const val SECTION_SIZE = 16
// Radius is configurable up to 16, so modulo atlas needs 33 slots per axis to avoid aliases.
private const val SCENE_SECTION_DIAMETER = 33
private const val SECTION_PAGE_SLOTS =
    SCENE_SECTION_DIAMETER * SCENE_SECTION_DIAMETER * SCENE_SECTION_DIAMETER
private const val SECTION_PAGES_PER_ROW = 32
private const val SECTION_PAGE_ROWS = (SECTION_PAGE_SLOTS + SECTION_PAGES_PER_ROW - 1) / SECTION_PAGES_PER_ROW
private const val MAX_EMISSIVE_TRIANGLES = 8192
private const val TRIANGLE_TEXELS = 6
private const val EMISSIVE_ATLAS_WIDTH = 1024
private const val EMISSIVE_ATLAS_HEIGHT = MAX_EMISSIVE_TRIANGLES * TRIANGLE_TEXELS / EMISSIVE_ATLAS_WIDTH
private const val EMISSIVE_RANGE_BYTES = 16
private const val EMISSIVE_RANGE_TEXTURE_BYTES = SECTION_PAGES_PER_ROW * SECTION_PAGE_ROWS * EMISSIVE_RANGE_BYTES

/** Maximum targeted source invalidation records consumed by one GI frame. */
internal const val GIVER_TAKER_SOURCE_CHANGE_CAPACITY = 256

/** Compact section-coordinate change batch shared by scene capture and GI maintenance. */
data class GiverTakerSourceChanges(
    val sectionKeys: LongArray,
    val overflow: Boolean = false,
) {
    val sections: LongArray get() = sectionKeys
    val isEmpty: Boolean get() = sectionKeys.isEmpty() && !overflow
}

internal class GiverTakerSourceChangeQueue {
    private val pending = ConcurrentLinkedQueue<Long>()

    fun offer(sectionKey: Long) {
        pending += sectionKey
    }

    fun drain(maxRecords: Int = GIVER_TAKER_SOURCE_CHANGE_CAPACITY): GiverTakerSourceChanges {
        require(maxRecords > 0)
        val records = LongArray(maxRecords)
        var count = 0
        var overflow = false
        while (true) {
            val key = pending.poll() ?: break
            if (count < maxRecords) records[count++] = key else overflow = true
        }
        return GiverTakerSourceChanges(records.copyOf(count), overflow)
    }
}

/** HW BLAS input: compact packed section triangles. */
data class SectionAccelBuild(val key: Long, val revision: Int, val epoch: Long)

data class SectionAccelArrays(
    val vertices: FloatArray,
    val attrs: FloatArray,
    val opaqueTriCount: Int,
    val nonOpaqueTriCount: Int,
) {
    val triangleCount: Int get() = opaqueTriCount + nonOpaqueTriCount
    companion object {
        val EMPTY = SectionAccelArrays(FloatArray(0), FloatArray(0), 0, 0)
    }
}

data class PreparedBlas(
    val vertices: FloatArray,
    val primitiveRefs: IntArray,
    val opaqueTriCount: Int,
    val geometryCounts: IntArray,
    val meshes: Map<MeshId, CanonicalMeshSnapshot>,
) {
    val triangleCount: Int get() = geometryCounts.sum()
    companion object { val EMPTY = PreparedBlas(FloatArray(0), IntArray(0), 0, IntArray(0), emptyMap()) }
}

internal fun prepareBlas(
    accel: SectionAccelArrays,
    geometry: SectionGeometry,
    meshes: Map<MeshId, CanonicalMeshSnapshot>,
): PreparedBlas {
    var opaqueCount = accel.opaqueTriCount
    var nonOpaqueCount = accel.nonOpaqueTriCount
    for (placement in geometry.placements) {
        val count = meshes.getValue(placement.meshId).mesh.primitiveCount
        if (canonicalLayerIsOpaque(placement.outputLayer)) opaqueCount += count else nonOpaqueCount += count
    }
    val total = opaqueCount + nonOpaqueCount
    val vertices = FloatArray(total * 9)
    val primitiveRefs = IntArray(total)
    var opaqueCursor = 0
    var nonOpaqueCursor = opaqueCount

    fun append(source: FloatArray, sourceOffset: Int, ref: Int, opaque: Boolean, tx: Float = 0f, ty: Float = 0f, tz: Float = 0f) {
        val destination = if (opaque) opaqueCursor++ else nonOpaqueCursor++
        val vertexOffset = destination * 9
        for (i in 0 until 9) {
            vertices[vertexOffset + i] = source[sourceOffset + i] + when (i % 3) {
                0 -> tx
                1 -> ty
                else -> tz
            }
        }
        primitiveRefs[destination] = ref
    }

    for (primitive in 0 until accel.opaqueTriCount) {
        append(accel.vertices, primitive * 9, SceneAcceleration.FALLBACK_PRIMITIVE_REF or primitive, true)
    }
    for (primitive in 0 until accel.nonOpaqueTriCount) {
        val sourcePrimitive = accel.opaqueTriCount + primitive
        append(accel.vertices, sourcePrimitive * 9, SceneAcceleration.FALLBACK_PRIMITIVE_REF or sourcePrimitive, false)
    }
    for ((placementIndex, placement) in geometry.placements.withIndex()) {
        val snapshot = meshes.getValue(placement.meshId)
        val opaque = canonicalLayerIsOpaque(placement.outputLayer)
        for (primitive in 0 until snapshot.mesh.primitiveCount) {
            check(primitive <= SceneAcceleration.CANONICAL_PRIMITIVE_MASK) {
                "mesh ${placement.meshId} has too many primitives for packed reference"
            }
            append(
                snapshot.vertices,
                primitive * 9,
                (placementIndex shl 16) or primitive,
                opaque,
                placement.localX,
                placement.localY,
                placement.localZ,
            )
        }
    }
    check(opaqueCursor == opaqueCount && nonOpaqueCursor == total) { "prepared BLAS counts do not match" }
    val geometryCounts = when {
        opaqueCount > 0 && nonOpaqueCount > 0 -> intArrayOf(opaqueCount, nonOpaqueCount)
        opaqueCount > 0 -> intArrayOf(opaqueCount)
        else -> intArrayOf(nonOpaqueCount)
    }
    return PreparedBlas(vertices, primitiveRefs, opaqueCount, geometryCounts, meshes)
}

data class SectionAccelInput(
    val key: Long,
    val epoch: Long,
    val sectionX: Int,
    val sectionY: Int,
    val sectionZ: Int,
    /** Expanded fallback payload for fluids and unsupported meshes. */
    val accel: SectionAccelArrays,
    val prepared: PreparedBlas,
    val sourceRevision: Long,
    val geometry: SectionGeometry = SectionGeometry(emptyArray(), FloatArray(0)),
    val revision: Int,
)

internal fun supersedes(
    currentSourceRevision: Long,
    currentRevision: Int,
    incomingSourceRevision: Long,
    incomingRevision: Int,
): Boolean = currentSourceRevision > incomingSourceRevision ||
    currentSourceRevision == incomingSourceRevision && currentRevision >= incomingRevision

data class HardwareEmissiveBindings(
    val emissives: GpuTextureView,
    val emissiveRanges: GpuTextureView,
)

/**
 * Host-side HW ray scene: section mesh capture → BLAS inputs + emissive NEE atlases.
 * Fully separate from [RayScene] (software texture-atlas path).
 */
class HardwareRayScene : AutoCloseable {
    private val cachedSections = ConcurrentHashMap<Long, HwSectionUpdate>()
    private val publicationLock = Any()

    internal fun <T> withStableUpdates(block: () -> T): T {
        val wait = LuminaFrameProfiler.cpu(LuminaFrameProfiler.Zone.ACCEL_WAIT)
        synchronized(publicationLock) {
            wait.close()
            return block()
        }
    }
    private val recaptureQueue = ConcurrentLinkedQueue<Long>()
    private val queuedRecaptures = ConcurrentHashMap.newKeySet<Long>()
    private val giverTakerSourceChanges = GiverTakerSourceChangeQueue()
    private val nextRevision = AtomicInteger()
    private val inputScratch = ArrayList<SectionAccelInput>(512)

    @Volatile private var revision = 0L
    @Volatile private var invalidate = false
    /** Emissive atlas contents are camera-relative; only repack when inputs or range change. */
    @Volatile private var emissivesDirty = true
    private var uploadedEmissiveRadius = -1

    private var level: Any? = null
    private var cameraSection = Long.MIN_VALUE
    private var emissives: SceneTexture? = null
    private var emissiveRanges: SceneTexture? = null
    private var emissiveUploadFloats: FloatArray? = null
    private var emissiveRangeScratch: IntArray? = null
    private var emissiveUploadBuffer: java.nio.ByteBuffer? = null
    private var emissiveRangeBuffer: java.nio.ByteBuffer? = null

    var emissiveCount: Int = 0
        private set

    fun revision(): Long = revision

    fun consumeInvalidate(): Boolean {
        if (!invalidate) return false
        invalidate = false
        return true
    }

    /** Whether this section is inside the BLAS keep cube and worth scanning. */
    fun wantsSection(sectionPos: SectionPos): Boolean {
        val camera = Minecraft.getInstance().gameRenderer.mainCamera().position()
        return inKeepRange(
            sectionPos.x(), sectionPos.y(), sectionPos.z(),
            SectionPos.blockToSectionCoord(camera.x),
            SectionPos.blockToSectionCoord(camera.y),
            SectionPos.blockToSectionCoord(camera.z),
            keepRadius(),
        )
    }

    internal fun capture(sectionPos: SectionPos, capture: SectionCapture) {
        val key = sectionPos.asLong()
        val fallbackSignature = packedTrianglesSignature(capture.fallback)
        val geometry = capture.canonical.geometry
        val alreadyCurrent = synchronized(publicationLock) {
            val observed = cachedSections[key] ?: return@synchronized false
            if (capture.canonical.sourceRevision != Long.MIN_VALUE && observed.sourceRevision >= capture.canonical.sourceRevision) {
                return@synchronized true
            }
            val identical = observed.epoch == capture.epoch &&
                observed.fallbackSignature == fallbackSignature &&
                observed.geometry.placements.contentEquals(geometry.placements) &&
                observed.geometry.shading.contentEquals(geometry.shading) &&
                observed.geometry.emissives.contentEquals(geometry.emissives)
            if (identical) observed.sourceRevision = maxOf(observed.sourceRevision, capture.canonical.sourceRevision)
            identical
        }
        if (alreadyCurrent) return

        val captureRevision = nextRevision.incrementAndGet()
        val meshes = GeometryStore.snapshots(capture.epoch, geometry.placements.map { it.meshId }) ?: return
        val accel = packHwSectionAccel(capture.fallback)
        stampTriangleRevisions(accel.attrs, captureRevision)
        val prepared = prepareBlas(accel, geometry, meshes)
        val update = HwSectionUpdate(
            capture.epoch,
            Minecraft.getInstance().level,
            sectionPos.x(), sectionPos.y(), sectionPos.z(),
            accel, prepared, geometry, capture.emissives, fallbackSignature, capture.canonical.sourceRevision, captureRevision,
        )
        var emissiveChanged = false
        val published = synchronized(publicationLock) {
            val accepted = GeometryStore.withCurrentEpoch(capture.epoch) {
                var changed = false
                cachedSections.compute(key) { _, current ->
                    if (current != null && supersedes(
                        current.sourceRevision, current.revision, update.sourceRevision, captureRevision,
                    )) return@compute current
                    changed = true
                    emissiveChanged = emissiveGeometryChanged(current?.geometry, current?.emissives, update.geometry, update.emissives)
                    update
                }
                changed
            } ?: false
            if (accepted) {
                queuedRecaptures.remove(key)
                if (emissiveChanged) emissivesDirty = true
                revision++
            }
            accepted
        }
        if (!published) return
    }

    fun upload() {
        val currentLevel = Minecraft.getInstance().level ?: return
        if (level !== currentLevel) {
            closeTextures()
            level = currentLevel
            cameraSection = Long.MIN_VALUE
            cachedSections.entries.removeIf { it.value.level !== currentLevel }
            recaptureQueue.clear()
            queuedRecaptures.clear()
            giverTakerSourceChanges.drain()
            invalidate = true
            emissivesDirty = true
            revision++
        }
        ensureTextures()
        drainRecaptures(currentLevel)

        val camera = Minecraft.getInstance().gameRenderer.mainCamera().position()
        val cameraX = SectionPos.blockToSectionCoord(camera.x)
        val cameraY = SectionPos.blockToSectionCoord(camera.y)
        val cameraZ = SectionPos.blockToSectionCoord(camera.z)
        val radius = keepRadius()
        val newCameraSection = SectionPos.asLong(cameraX, cameraY, cameraZ)
        val cameraMoved = cameraSection != newCameraSection

        val evicted = cachedSections.entries.removeIf { (_, update) ->
            !inKeepRange(update.x, update.y, update.z, cameraX, cameraY, cameraZ, radius)
        }
        if (evicted) {
            revision++
            emissivesDirty = true
        }

        if (cameraMoved) {
            val previous = cameraSection
            cameraSection = newCameraSection
            if (previous != Long.MIN_VALUE) {
                val previousX = SectionPos.x(previous)
                val previousY = SectionPos.y(previous)
                val previousZ = SectionPos.z(previous)
                for (dx in -radius..radius) {
                    for (dy in -radius..radius) {
                        for (dz in -radius..radius) {
                            val sx = cameraX + dx
                            val sy = cameraY + dy
                            val sz = cameraZ + dz
                            if (inKeepRange(sx, sy, sz, previousX, previousY, previousZ, radius)) continue
                            val key = SectionPos.asLong(sx, sy, sz)
                            if (!cachedSections.containsKey(key)) queueRecapture(key)
                        }
                    }
                }
            }
        }

        // Range selection is camera- and radius-relative, so either moving invalidates the atlas.
        if (cameraMoved || uploadedEmissiveRadius != radius) emissivesDirty = true
        if (emissivesDirty) {
            uploadEmissiveList(cameraX, cameraY, cameraZ)
            uploadedEmissiveRadius = radius
            emissivesDirty = false
        }
    }

    fun pendingUploads(cameraX: Int, cameraY: Int, cameraZ: Int): List<SectionAccelInput> {
        val radius = LuminaConfig.accelSectionRadius
        inputScratch.clear()
        for (update in cachedSections.values) {
            if (!update.uploadPending) continue
            if (update.epoch != GeometryStore.epoch()) continue
            if (!update.isInHwAccelRange(cameraX, cameraY, cameraZ, radius)) continue
            inputScratch += SectionAccelInput(
                key = SectionPos.asLong(update.x, update.y, update.z),
                epoch = update.epoch,
                sectionX = update.x,
                sectionY = update.y,
                sectionZ = update.z,
                accel = update.accel,
                prepared = update.prepared,
                sourceRevision = update.sourceRevision,
                geometry = update.geometry,
                revision = update.revision,
            )
        }
        inputScratch.sortWith(
            compareBy(
                {
                    val x = it.sectionX - cameraX
                    val y = it.sectionY - cameraY
                    val z = it.sectionZ - cameraZ
                    x.toLong() * x + y.toLong() * y + z.toLong() * z
                },
                { it.key },
            ),
        )
        return inputScratch
    }

    /** Drop captures when model/atlas epoch changes; old MeshIds must never cross epochs. */
    fun invalidateGeometryEpoch() {
        cachedSections.clear()
        recaptureQueue.clear()
        queuedRecaptures.clear()
        giverTakerSourceChanges.drain()
        emissiveCount = 0
        emissivesDirty = true
        invalidate = true
        revision++
    }

    fun releaseCpuAfterAccel(accelerated: Collection<SectionAccelBuild>) {
        for (built in accelerated) {
            val update = cachedSections[built.key] ?: continue
            if (update.epoch == built.epoch && update.revision == built.revision) {
                // Invalidate giver sources only after matching BLAS/TLAS publication succeeds.
                giverTakerSourceChanges.offer(built.key)
                update.accel = SectionAccelArrays.EMPTY
                update.prepared = PreparedBlas.EMPTY.copy(meshes = update.prepared.meshes)
                update.uploadPending = false
            }
        }
    }

    fun requestRecapture(culledKeys: Collection<Long>) {
        for (key in culledKeys) {
            // Culls become visible to giver maintenance only after acceleration commit.
            giverTakerSourceChanges.offer(key)
            val update = cachedSections[key] ?: continue
            if (!update.uploadPending) queueRecapture(key)
        }
    }

    /** Drain section changes since last GI frame; overflow is a hard-invalidation request. */
    fun drainGiverTakerSourceChanges(): GiverTakerSourceChanges = giverTakerSourceChanges.drain()

    fun refreshAccelRadius() {
        val camera = Minecraft.getInstance().gameRenderer.mainCamera().position()
        val cameraX = SectionPos.blockToSectionCoord(camera.x)
        val cameraY = SectionPos.blockToSectionCoord(camera.y)
        val cameraZ = SectionPos.blockToSectionCoord(camera.z)
        val radius = keepRadius()
        for (dx in -radius..radius) for (dy in -radius..radius) for (dz in -radius..radius) {
            val key = SectionPos.asLong(cameraX + dx, cameraY + dy, cameraZ + dz)
            val update = cachedSections[key]
            if (update == null || !update.uploadPending) queueRecapture(key)
        }
    }

    fun emissiveBindings(): HardwareEmissiveBindings? {
        if (level == null) return null
        ensureTextures()
        return HardwareEmissiveBindings(emissives!!.view, emissiveRanges!!.view)
    }

    override fun close() {
        closeTextures()
        cachedSections.clear()
        recaptureQueue.clear()
        queuedRecaptures.clear()
        giverTakerSourceChanges.drain()
        level = null
        emissiveCount = 0
        invalidate = true
        emissivesDirty = true
        uploadedEmissiveRadius = -1
        revision++
        emissiveUploadFloats = null
        emissiveUploadBuffer?.let { MemoryUtil.memFree(it) }; emissiveUploadBuffer = null
        emissiveRangeBuffer?.let { MemoryUtil.memFree(it) }; emissiveRangeBuffer = null
    }

    private fun keepRadius(): Int = LuminaConfig.accelSectionRadius

    private fun inKeepRange(
        x: Int, y: Int, z: Int,
        cameraX: Int, cameraY: Int, cameraZ: Int,
        radius: Int,
    ): Boolean =
        kotlin.math.abs(x - cameraX) <= radius &&
            kotlin.math.abs(y - cameraY) <= radius &&
            kotlin.math.abs(z - cameraZ) <= radius

    private fun queueRecapture(key: Long) {
        if (queuedRecaptures.add(key)) recaptureQueue += key
    }

    private fun drainRecaptures(level: net.minecraft.client.multiplayer.ClientLevel) {
        val camera = Minecraft.getInstance().gameRenderer.mainCamera().position()
        val cameraX = SectionPos.blockToSectionCoord(camera.x)
        val cameraY = SectionPos.blockToSectionCoord(camera.y)
        val cameraZ = SectionPos.blockToSectionCoord(camera.z)
        val radius = keepRadius()
        var submitted = 0
        while (submitted < 8) {
            val key = recaptureQueue.poll() ?: return
            if (!queuedRecaptures.remove(key)) continue
            val x = SectionPos.x(key); val y = SectionPos.y(key); val z = SectionPos.z(key)
            if (!inKeepRange(x, y, z, cameraX, cameraY, cameraZ, radius)) continue
            level.setSectionRangeDirty(x, y, z, x, y, z)
            submitted++
        }
    }

    private fun uploadEmissiveList(cameraX: Int, cameraY: Int, cameraZ: Int) {
        ensureTextures()
        val floatCount = MAX_EMISSIVE_TRIANGLES * GPU_FLOATS
        val packed = emissiveUploadFloats?.takeIf { it.size == floatCount } ?: FloatArray(floatCount).also {
            emissiveUploadFloats = it
        }
        packed.fill(0f)
        val rangeInts = EMISSIVE_RANGE_TEXTURE_BYTES / Int.SIZE_BYTES
        val ranges = emissiveRangeScratch?.takeIf { it.size == rangeInts }
            ?: IntArray(rangeInts).also { emissiveRangeScratch = it }
        ranges.fill(0)
        var count = 0
        val radius = keepRadius()
        for (update in cachedSections.values) {
            if (!update.isInHwAccelRange(cameraX, cameraY, cameraZ, radius)) continue
            if (update.emissives.isEmpty() && update.geometry.emissives.isEmpty()) continue
            val page = Math.floorMod(update.x, SCENE_SECTION_DIAMETER) +
                Math.floorMod(update.y, SCENE_SECTION_DIAMETER) * SCENE_SECTION_DIAMETER +
                Math.floorMod(update.z, SCENE_SECTION_DIAMETER) * SCENE_SECTION_DIAMETER * SCENE_SECTION_DIAMETER
            val start = count
            val worldX = update.x * SECTION_SIZE
            val worldY = update.y * SECTION_SIZE
            val worldZ = update.z * SECTION_SIZE
            for (ref in update.geometry.emissives) {
                if (count >= MAX_EMISSIVE_TRIANGLES) break
                writeCanonicalWorldGpu(update.geometry, update.prepared.meshes, ref, packed, count * GPU_FLOATS, worldX, worldY, worldZ)
                count++
            }
            val packedTris = update.emissives
            for (i in 0 until packedTris.count) {
                if (count >= MAX_EMISSIVE_TRIANGLES) break
                writePackedWorldGpu(packedTris, i, packed, count * GPU_FLOATS, worldX, worldY, worldZ)
                count++
            }
            if (count > start) {
                ranges[page * 4] = start
                ranges[page * 4 + 1] = count - start
            }
            if (count >= MAX_EMISSIVE_TRIANGLES) break
        }
        emissiveCount = count
        val encoder = RenderSystem.getDevice().createCommandEncoder()
        val bytes = floatCount * 4
        val buffer = ensureEmissiveUploadBuffer(bytes)
        val rangeBytes = EMISSIVE_RANGE_TEXTURE_BYTES
        val rangeBuffer = ensureEmissiveRangeBuffer(rangeBytes)
        buffer.asFloatBuffer().put(packed).flip()
        buffer.limit(bytes)
        encoder.writeToTexture(
            emissives!!.texture, buffer, 0, 0, 0, 0,
            EMISSIVE_ATLAS_WIDTH, EMISSIVE_ATLAS_HEIGHT,
        )
        rangeBuffer.asIntBuffer().put(ranges).flip()
        rangeBuffer.limit(rangeBytes)
        encoder.writeToTexture(
            emissiveRanges!!.texture, rangeBuffer, 0, 0, 0, 0,
            SECTION_PAGES_PER_ROW, SECTION_PAGE_ROWS,
        )
    }

    private fun writeCanonicalWorldGpu(
        geometry: SectionGeometry,
        meshes: Map<MeshId, CanonicalMeshSnapshot>,
        ref: EmissivePrimitive,
        dest: FloatArray,
        destOffset: Int,
        worldX: Int,
        worldY: Int,
        worldZ: Int,
    ) {
        val placement = geometry.placements[ref.placementIndex]
        val snapshot = meshes.getValue(placement.meshId)
        val vertices = snapshot.vertices
        val attrs = snapshot.attributes
        val primitive = ref.primitiveIndex
        val vp = primitive * 9
        val ap = primitive * CANONICAL_ATTRIBUTE_FLOATS
        val light = geometry.shading[placement.shadingOffset + (primitive shr 1) * CANONICAL_SHADING_FLOATS]
        val opaque = placement.outputLayer == ChunkSectionLayer.SOLID
        fun corner(corner: Int, position: Int, uv: Int, writeLight: Boolean) {
            val o = destOffset + corner * CORNER_FLOATS
            dest[o] = vertices[vp + position * 3] + worldX + placement.localX
            dest[o + 1] = vertices[vp + position * 3 + 1] + worldY + placement.localY
            dest[o + 2] = vertices[vp + position * 3 + 2] + worldZ + placement.localZ
            dest[o + 3] = attrs[ap + 2 + uv * 2]
            dest[o + 4] = attrs[ap + 3 + uv * 2]
            dest[o + 5] = if (opaque) 1f else 0f
            dest[o + 6] = LuminaAtlas.BLOCKS.ordinal.toFloat()
            dest[o + 7] = if (writeLight) light else if (corner == 1) ref.sourceArea else 0f
        }
        corner(0, 0, 0, true); corner(1, 1, 1, false); corner(2, 2, 2, false)
    }

    private fun writePackedWorldGpu(
        src: PackedTriangles,
        tri: Int,
        dest: FloatArray,
        destOffset: Int,
        worldX: Int,
        worldY: Int,
        worldZ: Int,
    ) {
        val base = tri * PackedTriangles.FLOATS_PER_TRI
        val d = src.posUvLight
        val opaque = PackedTriangles.opaque(src.meta[tri])
        val light = d[base + 15]
        val atlas = LuminaAtlas.BLOCKS.ordinal.toFloat()
        fun corner(destCorner: Int, posOff: Int, uvOff: Int, writeOpaque: Boolean, writeLight: Float) {
            val o = destOffset + destCorner * CORNER_FLOATS
            dest[o] = d[base + posOff] + worldX
            dest[o + 1] = d[base + posOff + 1] + worldY
            dest[o + 2] = d[base + posOff + 2] + worldZ
            dest[o + 3] = d[base + uvOff]
            dest[o + 4] = d[base + uvOff + 1]
            dest[o + 5] = if (writeOpaque) 1f else 0f
            dest[o + 6] = atlas
            dest[o + 7] = writeLight
        }
        corner(0, 0, 9, opaque, light)
        corner(1, 3, 11, false, d[base + 19])
        corner(2, 6, 13, false, 0f)
    }

    private fun ensureTextures() {
        if (emissives != null) return
        emissives = SceneTexture(
            "HW emissive triangles", GpuFormat.RGBA32_FLOAT,
            EMISSIVE_ATLAS_WIDTH, EMISSIVE_ATLAS_HEIGHT,
        )
        emissiveRanges = SceneTexture(
            "HW emissive ranges", GpuFormat.RGBA32_SINT,
            SECTION_PAGES_PER_ROW, SECTION_PAGE_ROWS,
        )
        val encoder = RenderSystem.getDevice().createCommandEncoder()
        val bytes = EMISSIVE_RANGE_TEXTURE_BYTES
        val emptyTags = ensureEmissiveRangeBuffer(bytes)
        MemoryUtil.memSet(MemoryUtil.memAddress(emptyTags), 0, bytes.toLong())
        emptyTags.limit(bytes)
        encoder.writeToTexture(
            emissiveRanges!!.texture, emptyTags, 0, 0, 0, 0,
            SECTION_PAGES_PER_ROW, SECTION_PAGE_ROWS,
        )
    }

    private fun closeTextures() {
        emissives?.close(); emissives = null
        emissiveRanges?.close(); emissiveRanges = null
    }

    private fun ensureEmissiveUploadBuffer(bytes: Int): java.nio.ByteBuffer {
        val existing = emissiveUploadBuffer
        if (existing != null && existing.capacity() >= bytes) return existing.clear()
        existing?.let { MemoryUtil.memFree(it) }
        return MemoryUtil.memAlloc(bytes).also { emissiveUploadBuffer = it }
    }

    private fun ensureEmissiveRangeBuffer(bytes: Int): java.nio.ByteBuffer {
        val existing = emissiveRangeBuffer
        if (existing != null && existing.capacity() >= bytes) return existing.clear()
        existing?.let { MemoryUtil.memFree(it) }
        return MemoryUtil.memAlloc(bytes).also { emissiveRangeBuffer = it }
    }

    private class HwSectionUpdate(
        val epoch: Long,
        val level: Any?,
        val x: Int,
        val y: Int,
        val z: Int,
        var accel: SectionAccelArrays,
        var prepared: PreparedBlas,
        val geometry: SectionGeometry,
        val emissives: PackedTriangles,
        val fallbackSignature: PackedTrianglesSignature,
        var sourceRevision: Long,
        val revision: Int,
        var uploadPending: Boolean = true,
    ) {
        fun isInHwAccelRange(cameraX: Int, cameraY: Int, cameraZ: Int, radius: Int): Boolean =
            kotlin.math.abs(x - cameraX) <= radius &&
                kotlin.math.abs(y - cameraY) <= radius &&
                kotlin.math.abs(z - cameraZ) <= radius
    }

    private class SceneTexture(label: String, format: GpuFormat, width: Int, height: Int) : AutoCloseable {
        val texture: GpuTexture = RenderSystem.getDevice().createTexture(
            "Lumina $label",
            GpuTexture.USAGE_TEXTURE_BINDING or GpuTexture.USAGE_COPY_DST,
            format,
            width,
            height,
            1,
            1,
        )
        val view: GpuTextureView = RenderSystem.getDevice().createTextureView(texture)
        override fun close() {
            view.close()
            texture.close()
        }
    }
}

// ponytail: compact hashes avoid retaining fallback CPU triangles; use a full digest if collisions ever reproduce.
internal data class PackedTrianglesSignature(val count: Int, val dataHash: Int, val metaHash: Int)

internal fun packedTrianglesSignature(triangles: PackedTriangles) = PackedTrianglesSignature(
    triangles.count,
    triangles.posUvLight.contentHashCode(),
    triangles.meta.contentHashCode(),
)

/** Compare only published emissive payload; recapture revision alone is not a source change. */
internal fun emissiveGeometryChanged(
    previousGeometry: SectionGeometry?, previous: PackedTriangles?,
    currentGeometry: SectionGeometry, current: PackedTriangles,
): Boolean {
    if (previousGeometry == null ||
        !previousGeometry.placements.contentEquals(currentGeometry.placements) ||
        !previousGeometry.shading.contentEquals(currentGeometry.shading) ||
        !previousGeometry.emissives.contentEquals(currentGeometry.emissives)) return true
    return emissiveGeometryChanged(previous, current)
}

internal fun emissiveGeometryChanged(previous: PackedTriangles?, current: PackedTriangles): Boolean {
    if (previous == null) return current.isNotEmpty()
    if (previous.count != current.count) return true
    for (index in 0 until current.count) {
        if (previous.meta[index] != current.meta[index]) return true
    }
    val floatCount = current.count * PackedTriangles.FLOATS_PER_TRI
    for (index in 0 until floatCount) {
        if (previous.posUvLight[index] != current.posUvLight[index]) return true
    }
    return false
}

internal fun stampTriangleRevisions(attrs: FloatArray, revision: Int) {
    for (index in 18 until attrs.size step SceneAcceleration.NON_OPAQUE_ATTR_FLOATS) {
        attrs[index] = revision.toFloat()
    }
}

/** Expand packed section tris into section-local BLAS verts + non-opaque attrs. */
internal fun packHwSectionAccel(packed: PackedTriangles): SectionAccelArrays {
    if (packed.isEmpty()) return SectionAccelArrays.EMPTY
    var opaqueCount = 0
    var nonOpaqueCount = 0
    for (i in 0 until packed.count) {
        if (PackedTriangles.opaque(packed.meta[i])) opaqueCount++ else nonOpaqueCount++
    }
    val vertices = FloatArray((opaqueCount + nonOpaqueCount) * 9)
    val attrs = FloatArray((opaqueCount + nonOpaqueCount) * SceneAcceleration.NON_OPAQUE_ATTR_FLOATS)
    var opaqueIndex = 0
    var nonOpaqueIndex = opaqueCount
    for (i in 0 until packed.count) {
        val base = i * PackedTriangles.FLOATS_PER_TRI
        val d = packed.posUvLight
        val opaque = PackedTriangles.opaque(packed.meta[i])
        val out = if (opaque) opaqueIndex++ else nonOpaqueIndex++
        val dst = out * 9
        val p0x = d[base]
        val p0y = d[base + 1]
        val p0z = d[base + 2]
        val p1x = d[base + 3]
        val p1y = d[base + 4]
        val p1z = d[base + 5]
        val p2x = d[base + 6]
        val p2y = d[base + 7]
        val p2z = d[base + 8]
        vertices[dst] = p0x
        vertices[dst + 1] = p0y
        vertices[dst + 2] = p0z
        vertices[dst + 3] = p1x
        vertices[dst + 4] = p1y
        vertices[dst + 5] = p1z
        vertices[dst + 6] = p2x
        vertices[dst + 7] = p2y
        vertices[dst + 8] = p2z
        writeTriangleAttrs(
            attrs,
            out * SceneAcceleration.NON_OPAQUE_ATTR_FLOATS,
            if (PackedTriangles.translucent(packed.meta[i])) 1f else 0f,
            d[base + 15],
            d[base + 9], d[base + 10],
            d[base + 11], d[base + 12],
            d[base + 13], d[base + 14],
            p0x, p0y, p0z,
            p1x, p1y, p1z,
            p2x, p2y, p2z,
            d[base + 16], d[base + 17], d[base + 18],
        )
    }
    return SectionAccelArrays(vertices, attrs, opaqueCount, nonOpaqueCount)
}

/**
 * Attr layout (19 floats): translucent, light, UV0..UV2, geometric normal,
 * tangent, handedness, RGB vertex tint, BLAS capture revision.
 */
internal fun writeTriangleAttrs(
    attrs: FloatArray,
    a: Int,
    translucent: Float,
    lightLevel: Float,
    u0: Float, v0: Float,
    u1: Float, v1: Float,
    u2: Float, v2: Float,
    p0x: Float, p0y: Float, p0z: Float,
    p1x: Float, p1y: Float, p1z: Float,
    p2x: Float, p2y: Float, p2z: Float,
    tintR: Float, tintG: Float, tintB: Float,
) {
    attrs[a] = translucent
    attrs[a + 1] = lightLevel
    attrs[a + 2] = u0
    attrs[a + 3] = v0
    attrs[a + 4] = u1
    attrs[a + 5] = v1
    attrs[a + 6] = u2
    attrs[a + 7] = v2

    val e1x = p1x - p0x
    val e1y = p1y - p0y
    val e1z = p1z - p0z
    val e2x = p2x - p0x
    val e2y = p2y - p0y
    val e2z = p2z - p0z
    var nx = e1y * e2z - e1z * e2y
    var ny = e1z * e2x - e1x * e2z
    var nz = e1x * e2y - e1y * e2x
    val nLen = kotlin.math.sqrt(nx * nx + ny * ny + nz * nz)
    if (nLen > 1e-8f) {
        nx /= nLen
        ny /= nLen
        nz /= nLen
    } else {
        nx = 0f
        ny = 1f
        nz = 0f
    }

    val duv1x = u1 - u0
    val duv1y = v1 - v0
    val duv2x = u2 - u0
    val duv2y = v2 - v0
    val det = duv1x * duv2y - duv2x * duv1y
    var tx: Float
    var ty: Float
    var tz: Float
    var handedness = 1f
    if (kotlin.math.abs(det) > 1e-12f) {
        val r = 1f / det
        tx = (e1x * duv2y - e2x * duv1y) * r
        ty = (e1y * duv2y - e2y * duv1y) * r
        tz = (e1z * duv2y - e2z * duv1y) * r
        val ndt = nx * tx + ny * ty + nz * tz
        tx -= nx * ndt
        ty -= ny * ndt
        tz -= nz * ndt
        val tLen = kotlin.math.sqrt(tx * tx + ty * ty + tz * tz)
        if (tLen > 1e-8f) {
            tx /= tLen
            ty /= tLen
            tz /= tLen
            val bx = (-e1x * duv2x + e2x * duv1x) * r
            val by = (-e1y * duv2x + e2y * duv1x) * r
            val bz = (-e1z * duv2x + e2z * duv1x) * r
            val cx = ny * tz - nz * ty
            val cy = nz * tx - nx * tz
            val cz = nx * ty - ny * tx
            handedness = if (cx * bx + cy * by + cz * bz < 0f) -1f else 1f
        } else {
            val basis = orphanTangent(nx, ny, nz)
            tx = basis[0]
            ty = basis[1]
            tz = basis[2]
        }
    } else {
        val basis = orphanTangent(nx, ny, nz)
        tx = basis[0]
        ty = basis[1]
        tz = basis[2]
    }

    attrs[a + 8] = nx
    attrs[a + 9] = ny
    attrs[a + 10] = nz
    attrs[a + 11] = tx
    attrs[a + 12] = ty
    attrs[a + 13] = tz
    attrs[a + 14] = handedness
    attrs[a + 15] = tintR
    attrs[a + 16] = tintG
    attrs[a + 17] = tintB
    attrs[a + 18] = 0f
}

private fun orphanTangent(nx: Float, ny: Float, nz: Float): FloatArray {
    val tx: Float
    val ty: Float
    val tz: Float
    if (kotlin.math.abs(ny) < 0.999f) {
        // cross((0,1,0), n)
        tx = nz
        ty = 0f
        tz = -nx
    } else {
        // cross((1,0,0), n)
        tx = 0f
        ty = -nz
        tz = ny
    }
    val tLen = kotlin.math.sqrt(tx * tx + ty * ty + tz * tz)
    return if (tLen > 1e-8f) floatArrayOf(tx / tLen, ty / tLen, tz / tLen) else floatArrayOf(1f, 0f, 0f)
}
