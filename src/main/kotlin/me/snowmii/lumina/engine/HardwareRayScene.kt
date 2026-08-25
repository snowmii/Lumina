package me.snowmii.lumina.engine

import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.LuminaConfig
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.RenderSectionRegion
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

private const val SECTION_SIZE = 16
private const val SECTION_VOLUME = SECTION_SIZE * SECTION_SIZE * SECTION_SIZE
private const val SCENE_SECTION_DIAMETER = 8
private const val SECTION_PAGE_SLOTS =
    SCENE_SECTION_DIAMETER * SCENE_SECTION_DIAMETER * SCENE_SECTION_DIAMETER
private const val SECTION_PAGES_PER_ROW = 32
private const val SECTION_PAGE_ROWS = 16
private const val SECTION_TAG_BYTES = 16
private const val MAX_EMISSIVE_TRIANGLES = 8192
private const val TRIANGLE_TEXELS = 6
private const val EMISSIVE_ATLAS_WIDTH = 1024
private const val EMISSIVE_ATLAS_HEIGHT = MAX_EMISSIVE_TRIANGLES * TRIANGLE_TEXELS / EMISSIVE_ATLAS_WIDTH
private const val EMISSIVE_RANGE_BYTES = 16

/** HW BLAS input: compact packed section triangles. */
data class SectionAccelBuild(val key: Long, val revision: Int)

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

data class SectionAccelInput(
    val key: Long,
    val sectionX: Int,
    val sectionY: Int,
    val sectionZ: Int,
    val accel: SectionAccelArrays,
    val revision: Int,
)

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
    private val recaptureQueue = ConcurrentLinkedQueue<Long>()
    private val queuedRecaptures = ConcurrentHashMap.newKeySet<Long>()
    private val nextRevision = AtomicInteger()
    private val inputScratch = ArrayList<SectionAccelInput>(512)
    private val captureScratch = ThreadLocal.withInitial { CaptureScratch() }

    @Volatile private var revision = 0L
    @Volatile private var invalidate = false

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

    fun capture(sectionPos: SectionPos, region: RenderSectionRegion, results: SectionCompiler.Results) {
        val camera = Minecraft.getInstance().gameRenderer.mainCamera().position()
        val cameraX = SectionPos.blockToSectionCoord(camera.x)
        val cameraY = SectionPos.blockToSectionCoord(camera.y)
        val cameraZ = SectionPos.blockToSectionCoord(camera.z)
        val radius = keepRadius()
        if (!inKeepRange(sectionPos.x(), sectionPos.y(), sectionPos.z(), cameraX, cameraY, cameraZ, radius)) {
            return
        }
        val captureRevision = nextRevision.incrementAndGet()
        val scratch = captureScratch.get()
        scanSection(scratch, region, sectionPos.origin())
        val (packed, emissivePacked) = capturePackedMeshes(scratch, results)
        val accel = packHwSectionAccel(packed, sectionPos)
        val key = sectionPos.asLong()
        val update = HwSectionUpdate(
            Minecraft.getInstance().level,
            sectionPos.x(), sectionPos.y(), sectionPos.z(),
            accel, emissivePacked, captureRevision,
        )
        var published = false
        cachedSections.compute(key) { _, current ->
            if (current == null || current.revision < update.revision) {
                published = true
                update
            } else current
        }
        if (!published) return
        queuedRecaptures.remove(key)
        revision++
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
            invalidate = true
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
        if (evicted) revision++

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

        if (cameraMoved || cachedSections.values.any { it.emissives.isNotEmpty() }) {
            uploadEmissiveList(cameraX, cameraY, cameraZ)
        }
    }

    fun pendingUploads(cameraX: Int, cameraY: Int, cameraZ: Int): List<SectionAccelInput> {
        val radius = LuminaConfig.hwAccelSectionRadius.coerceIn(1, 16)
        inputScratch.clear()
        for (update in cachedSections.values) {
            if (!update.uploadPending) continue
            if (!update.isInHwAccelRange(cameraX, cameraY, cameraZ, radius)) continue
            inputScratch += SectionAccelInput(
                key = SectionPos.asLong(update.x, update.y, update.z),
                sectionX = update.x,
                sectionY = update.y,
                sectionZ = update.z,
                accel = update.accel,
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

    fun releaseCpuAfterAccel(accelerated: Collection<SectionAccelBuild>) {
        for (built in accelerated) {
            val update = cachedSections[built.key] ?: continue
            if (update.revision == built.revision) {
                update.accel = SectionAccelArrays.EMPTY
                update.uploadPending = false
            }
        }
    }

    fun requestRecapture(culledKeys: Collection<Long>) {
        for (key in culledKeys) {
            val update = cachedSections[key] ?: continue
            if (!update.uploadPending) queueRecapture(key)
        }
    }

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
        level = null
        emissiveCount = 0
        invalidate = true
        revision++
        emissiveUploadFloats = null
        emissiveUploadBuffer?.let { MemoryUtil.memFree(it) }; emissiveUploadBuffer = null
        emissiveRangeBuffer?.let { MemoryUtil.memFree(it) }; emissiveRangeBuffer = null
    }

    private fun keepRadius(): Int = LuminaConfig.hwAccelSectionRadius.coerceIn(1, 16)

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

    private fun scanSection(scratch: CaptureScratch, region: RenderSectionRegion, origin: BlockPos) {
        val cells = scratch.cells
        val occupied = scratch.occupied
        val emissionLevels = scratch.emission
        cells.fill(0)
        occupied.fill(0)
        emissionLevels.fill(0f)
        val pos = BlockPos.MutableBlockPos()
        for (z in 0 until SECTION_SIZE) {
            for (y in 0 until SECTION_SIZE) {
                for (x in 0 until SECTION_SIZE) {
                    pos.setWithOffset(origin, x, y, z)
                    val state = region.getBlockState(pos)
                    val cell = x + y * SECTION_SIZE + z * SECTION_SIZE * SECTION_SIZE
                    if (state.isSolidRender) cells[cell] = 1
                    if (!state.isAir) occupied[cell] = 1
                    emissionLevels[cell] = state.lightEmission.toFloat()
                }
            }
        }
    }

    private fun capturePackedMeshes(
        scratch: CaptureScratch,
        results: SectionCompiler.Results,
    ): Pair<PackedTriangles, PackedTriangles> {
        val builder = scratch.builder
        builder.reset()
        walkMeshQuads(scratch, results) { opaque, translucent, vertices, uvs ->
            val cellIndex = Triangle.emissiveCellIndex(
                vertices, opaque, translucent, scratch.cells, scratch.occupied, scratch.emission,
            )
            val lightLevel = scratch.emission[cellIndex]
            builder.appendTri(vertices, uvs, 0, 1, 2, opaque, translucent, lightLevel, cellIndex)
            builder.appendTri(vertices, uvs, 2, 3, 0, opaque, translucent, lightLevel, cellIndex)
        }
        return builder.buildHw() to builder.buildEmissive()
    }

    private inline fun walkMeshQuads(
        scratch: CaptureScratch,
        results: SectionCompiler.Results,
        block: (opaque: Boolean, translucent: Boolean, vertices: FloatArray, uvs: FloatArray) -> Unit,
    ) {
        for (layer in arrayOf(ChunkSectionLayer.SOLID, ChunkSectionLayer.CUTOUT, ChunkSectionLayer.TRANSLUCENT)) {
            val mesh = results.renderedLayers[layer] ?: continue
            val draw = mesh.drawState()
            if (draw.primitiveTopology() != PrimitiveTopology.QUADS) continue
            val position = draw.format().getElement("Position") ?: continue
            val uv = draw.format().getElement("UV0") ?: continue
            val buffer = mesh.vertexBuffer().duplicate().order(ByteOrder.nativeOrder())
            val stride = draw.format().vertexSize
            val vertices = scratch.quadVertices
            val uvs = scratch.quadUvs
            val opaque = layer == ChunkSectionLayer.SOLID
            val translucent = layer == ChunkSectionLayer.TRANSLUCENT
            for (quad in 0 until draw.vertexCount() / 4) {
                for (vertex in 0 until 4) {
                    val vertexOffset = (quad * 4 + vertex) * stride
                    val positionOffset = buffer.position() + position.offset() + vertexOffset
                    vertices[vertex * 3] = buffer.getFloat(positionOffset)
                    vertices[vertex * 3 + 1] = buffer.getFloat(positionOffset + 4)
                    vertices[vertex * 3 + 2] = buffer.getFloat(positionOffset + 8)
                    val uvOffset = buffer.position() + uv.offset() + vertexOffset
                    uvs[vertex * 2] = buffer.getFloat(uvOffset)
                    uvs[vertex * 2 + 1] = buffer.getFloat(uvOffset + 4)
                }
                block(opaque, translucent, vertices, uvs)
            }
        }
    }

    private fun uploadEmissiveList(cameraX: Int, cameraY: Int, cameraZ: Int) {
        ensureTextures()
        val floatCount = MAX_EMISSIVE_TRIANGLES * GPU_FLOATS
        val packed = emissiveUploadFloats?.takeIf { it.size == floatCount } ?: FloatArray(floatCount).also {
            emissiveUploadFloats = it
        }
        packed.fill(0f)
        val ranges = emissiveRangeScratch?.takeIf { it.size == SECTION_PAGE_SLOTS * 4 }
            ?: IntArray(SECTION_PAGE_SLOTS * 4).also { emissiveRangeScratch = it }
        ranges.fill(0)
        var count = 0
        val radius = keepRadius()
        for (update in cachedSections.values) {
            if (!update.isInHwAccelRange(cameraX, cameraY, cameraZ, radius)) continue
            if (update.emissives.isEmpty()) continue
            val page = Math.floorMod(update.x, SCENE_SECTION_DIAMETER) +
                Math.floorMod(update.y, SCENE_SECTION_DIAMETER) * SCENE_SECTION_DIAMETER +
                Math.floorMod(update.z, SCENE_SECTION_DIAMETER) * SCENE_SECTION_DIAMETER * SCENE_SECTION_DIAMETER
            val start = count
            val worldX = update.x * SECTION_SIZE
            val worldY = update.y * SECTION_SIZE
            val worldZ = update.z * SECTION_SIZE
            val packedTris = update.emissives
            for (i in 0 until packedTris.count) {
                if (count >= MAX_EMISSIVE_TRIANGLES) break
                writePackedWorldGpu(
                    packedTris, i, packed, count * GPU_FLOATS,
                    worldX, worldY, worldZ,
                )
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
        val rangeBytes = SECTION_PAGE_SLOTS * EMISSIVE_RANGE_BYTES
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
        corner(1, 3, 11, false, 0f)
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
        MemoryStack.stackPush().use { stack ->
            val emptyTags = stack.calloc(SECTION_PAGES_PER_ROW * SECTION_PAGE_ROWS * SECTION_TAG_BYTES)
            encoder.writeToTexture(
                emissiveRanges!!.texture, emptyTags, 0, 0, 0, 0,
                SECTION_PAGES_PER_ROW, SECTION_PAGE_ROWS,
            )
        }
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

    private class CaptureScratch {
        val builder = PackedTrianglesBuilder()
        val cells = ByteArray(SECTION_VOLUME)
        val occupied = ByteArray(SECTION_VOLUME)
        val emission = FloatArray(SECTION_VOLUME)
        val quadVertices = FloatArray(12)
        val quadUvs = FloatArray(8)
    }

    private class HwSectionUpdate(
        val level: Any?,
        val x: Int,
        val y: Int,
        val z: Int,
        var accel: SectionAccelArrays,
        val emissives: PackedTriangles,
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

/** Expand packed section tris into world-space BLAS verts + non-opaque attrs. */
internal fun packHwSectionAccel(packed: PackedTriangles, sectionPos: SectionPos): SectionAccelArrays {
    if (packed.isEmpty()) return SectionAccelArrays.EMPTY
    var opaqueCount = 0
    var nonOpaqueCount = 0
    for (i in 0 until packed.count) {
        if (PackedTriangles.opaque(packed.meta[i])) opaqueCount++ else nonOpaqueCount++
    }
    val vertices = FloatArray((opaqueCount + nonOpaqueCount) * 9)
    val attrs = FloatArray((opaqueCount + nonOpaqueCount) * SceneAcceleration.NON_OPAQUE_ATTR_FLOATS)
    val ox = sectionPos.x() * SECTION_SIZE.toFloat()
    val oy = sectionPos.y() * SECTION_SIZE.toFloat()
    val oz = sectionPos.z() * SECTION_SIZE.toFloat()
    var opaqueIndex = 0
    var nonOpaqueIndex = opaqueCount
    for (i in 0 until packed.count) {
        val base = i * PackedTriangles.FLOATS_PER_TRI
        val d = packed.posUvLight
        val opaque = PackedTriangles.opaque(packed.meta[i])
        val out = if (opaque) opaqueIndex++ else nonOpaqueIndex++
        val dst = out * 9
        vertices[dst] = d[base] + ox
        vertices[dst + 1] = d[base + 1] + oy
        vertices[dst + 2] = d[base + 2] + oz
        vertices[dst + 3] = d[base + 3] + ox
        vertices[dst + 4] = d[base + 4] + oy
        vertices[dst + 5] = d[base + 5] + oz
        vertices[dst + 6] = d[base + 6] + ox
        vertices[dst + 7] = d[base + 7] + oy
        vertices[dst + 8] = d[base + 8] + oz
        val a = out * SceneAcceleration.NON_OPAQUE_ATTR_FLOATS
        attrs[a] = if (PackedTriangles.translucent(packed.meta[i])) 1f else 0f
        attrs[a + 1] = d[base + 15]
        attrs[a + 2] = d[base + 9]
        attrs[a + 3] = d[base + 10]
        attrs[a + 4] = d[base + 11]
        attrs[a + 5] = d[base + 12]
        attrs[a + 6] = d[base + 13]
        attrs[a + 7] = d[base + 14]
    }
    return SectionAccelArrays(vertices, attrs, opaqueCount, nonOpaqueCount)
}
