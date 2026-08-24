package me.snowmii.lumina

import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.commands.RenderPass
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import com.mojang.renderpearl.api.textures.FilterMode
import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.api.textures.GpuTextureView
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
private const val SECTION_TAG_BYTES = 16
private const val SCENE_SECTION_RADIUS = 3
private const val SECTION_PAGE_SIZE = 64
private const val SECTION_PAGES_PER_ROW = 32
private const val SECTION_PAGE_ROWS = 16
private const val VOXEL_ATLAS_WIDTH = SECTION_PAGE_SIZE * SECTION_PAGES_PER_ROW
private const val VOXEL_ATLAS_HEIGHT = SECTION_PAGE_SIZE * SECTION_PAGE_ROWS
private const val INITIAL_MAX_SECTION_TRIANGLES = 2048
/**
 * Hard cap so triangle atlas height stays ≤ 16384 (common GL/Vulkan max).
 * pageH = cap * 6 / 256; atlasH = pageH * 128 → cap 4096 ⇒ atlasH 12288.
 */
private const val SECTION_TRIANGLE_PAGE_CAPACITY = 4096
private const val TRIANGLE_TEXELS = 6
private const val TRIANGLE_PAGE_WIDTH = 256
private const val TRIANGLE_PAGES_PER_ROW = 4
private const val TRIANGLE_ATLAS_WIDTH = TRIANGLE_PAGE_WIDTH * TRIANGLE_PAGES_PER_ROW
private const val SECTION_PAGE_SLOTS =
    SCENE_SECTION_DIAMETER * SCENE_SECTION_DIAMETER * SCENE_SECTION_DIAMETER
// Per-section emissive (start,count); shader samples ±1 section neighborhood only.
private const val MAX_EMISSIVE_TRIANGLES = 8192
private const val EMISSIVE_TRIANGLE_GPU_FLOATS = Triangle.GPU_FLOATS
private const val EMISSIVE_ATLAS_WIDTH = 1024
private const val EMISSIVE_ATLAS_HEIGHT = MAX_EMISSIVE_TRIANGLES * TRIANGLE_TEXELS / EMISSIVE_ATLAS_WIDTH
private const val EMISSIVE_RANGE_BYTES = 16

class RayScene : AutoCloseable {
    private val cachedSections = ConcurrentHashMap<Long, SectionUpdate>()
    private val dirtySections = ConcurrentLinkedQueue<Long>()
    private val recaptureQueue = ConcurrentLinkedQueue<Long>()
    private val queuedRecaptures = ConcurrentHashMap.newKeySet<Long>()
    private val capacityLock = Any()
    private val nextRevision = AtomicInteger()
    @Volatile
    var maxSectionTriangles: Int = INITIAL_MAX_SECTION_TRIANGLES
        private set
    @Volatile
    private var triangleAtlasGeneration = 0
    @Volatile
    private var hwAccelRevision = 0L
    @Volatile
    private var accelInvalidate = false
    private var uploadedAtlasGeneration = -1
    private var level: Any? = null
    private var cameraSection = Long.MIN_VALUE
    private var voxels: SceneTexture? = null
    private var sectionTags: SceneTexture? = null
    private var triangles: SceneTexture? = null
    private var triangleRanges: SceneTexture? = null
    private var emissives: SceneTexture? = null
    private var emissiveRanges: SceneTexture? = null
    var emissiveCount: Int = 0
        private set

    private var emissiveUploadFloats: FloatArray? = null
    private var emissiveRangeScratch: IntArray? = null
    private var emissiveUploadBuffer: java.nio.ByteBuffer? = null
    private var emissiveRangeBuffer: java.nio.ByteBuffer? = null
    private var triangleUploadPage: java.nio.ByteBuffer? = null
    private val accelInputScratch = ArrayList<SectionAccelInput>(512)
    /** Per-worker scratch — SectionCompiler captures on ForkJoin threads. */
    private val captureScratch = ThreadLocal.withInitial { CaptureScratch() }
    val trianglePageHeight: Int
        get() = maxSectionTriangles * TRIANGLE_TEXELS / TRIANGLE_PAGE_WIDTH

    private class CaptureScratch {
        val builder = PackedTrianglesBuilder()
        val cells = ByteArray(SECTION_VOLUME)
        val occupied = ByteArray(SECTION_VOLUME)
        val emission = FloatArray(SECTION_VOLUME)
        val quadVertices = FloatArray(12)
        val quadUvs = FloatArray(8)
    }
    private fun triangleAtlasHeight(): Int =
        trianglePageHeight * SECTION_PAGE_SLOTS / TRIANGLE_PAGES_PER_ROW

    private fun trianglePageBytes(): Int = TRIANGLE_PAGE_WIDTH * trianglePageHeight * 16

    private fun ensureTriangleCapacity(needed: Int) {
        if (needed <= maxSectionTriangles) return
        synchronized(capacityLock) {
            while (needed > maxSectionTriangles && maxSectionTriangles < SECTION_TRIANGLE_PAGE_CAPACITY) {
                maxSectionTriangles =
                    (maxSectionTriangles * 2).coerceAtMost(SECTION_TRIANGLE_PAGE_CAPACITY)
                triangleAtlasGeneration++
            }
        }
    }

    fun capture(sectionPos: SectionPos, region: RenderSectionRegion, results: SectionCompiler.Results) {
        val camera = Minecraft.getInstance().gameRenderer.mainCamera().position()
        val cameraX = SectionPos.blockToSectionCoord(camera.x)
        val cameraY = SectionPos.blockToSectionCoord(camera.y)
        val cameraZ = SectionPos.blockToSectionCoord(camera.z)
        val radius = keepRadius()
        // Do not retain full-RD mesh copies — that was multi-GB host RAM.
        if (!inKeepRange(sectionPos.x(), sectionPos.y(), sectionPos.z(), cameraX, cameraY, cameraZ, radius)) {
            return
        }
        val captureRevision = nextRevision.incrementAndGet()
        val origin = sectionPos.origin()
        val scratch = captureScratch.get()
        val cells = scanSection(scratch, region, origin)
        val (packed, emissives) = capturePackedMeshes(scratch, results)
        val sw = packSwScene(packed, cells)
        // Expand/classify/inset once on SectionCompiler worker. Do not retain packed HW input.
        val accel = packAccelInput(packed, sectionPos)
        val key = sectionPos.asLong()
        val update = SectionUpdate(
            Minecraft.getInstance().level,
            sectionPos.x(), sectionPos.y(), sectionPos.z(),
            accel, emissives, sw,
            captureRevision,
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
        dirtySections += key
        hwAccelRevision++
    }

    fun hwAccelRevision(): Long = hwAccelRevision

    fun consumeAccelInvalidate(): Boolean {
        if (!accelInvalidate) return false
        accelInvalidate = false
        return true
    }

    /** Drop host HW meshes once their BLAS lives on the GPU. */
    fun releaseHwCpuAfterAccel(accelerated: Collection<SectionAccelBuild>) {
        for (built in accelerated) {
            val update = cachedSections[built.key] ?: continue
            if (update.revision == built.revision) {
                update.accel = SectionAccelArrays.EMPTY
                update.hwUploadPending = false
            }
        }
    }

    /** Recapture a culled BLAS only while its section remains in the CPU keep cache. */
    fun requestHwRecapture(culledKeys: Collection<Long>) {
        for (key in culledKeys) {
            val update = cachedSections[key] ?: continue
            if (!update.hwUploadPending) queueRecapture(key)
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
            if (update == null || !update.hwUploadPending) queueRecapture(key)
        }
    }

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

    /**
     * CPU meshes that still need a GPU BLAS upload.
     * Sections already uploaded (empty hwTriangles) are owned by the GPU and omitted.
     */
    fun pendingHwUploads(cameraX: Int, cameraY: Int, cameraZ: Int): List<SectionAccelInput> {
        val radius = Lumina.hwAccelSectionRadius.coerceIn(1, 16)
        accelInputScratch.clear()
        for (update in cachedSections.values) {
            if (!update.hwUploadPending) continue
            if (!update.isInHwAccelRange(cameraX, cameraY, cameraZ, radius)) continue
            accelInputScratch += SectionAccelInput(
                key = SectionPos.asLong(update.x, update.y, update.z),
                sectionX = update.x,
                sectionY = update.y,
                sectionZ = update.z,
                accel = update.accel,
                revision = update.revision,
            )
        }
        val dx = { input: SectionAccelInput -> input.sectionX - cameraX }
        accelInputScratch.sortWith(compareBy<SectionAccelInput>({
            val x = dx(it); val y = it.sectionY - cameraY; val z = it.sectionZ - cameraZ
            x.toLong() * x + y.toLong() * y + z.toLong() * z
        }, { it.key }))
        return accelInputScratch
    }

    private fun keepRadius(): Int =
        maxOf(SCENE_SECTION_RADIUS, Lumina.hwAccelSectionRadius.coerceIn(1, 16))

    private fun inKeepRange(
        x: Int, y: Int, z: Int,
        cameraX: Int, cameraY: Int, cameraZ: Int,
        radius: Int,
    ): Boolean =
        kotlin.math.abs(x - cameraX) <= radius &&
            kotlin.math.abs(y - cameraY) <= radius &&
            kotlin.math.abs(z - cameraZ) <= radius

    fun upload() {
        val currentLevel = Minecraft.getInstance().level ?: return
        if (level !== currentLevel) {
            closeTextures()
            level = currentLevel
            cameraSection = Long.MIN_VALUE
            cachedSections.entries.removeIf { it.value.level !== currentLevel }
            dirtySections.clear()
            recaptureQueue.clear()
            queuedRecaptures.clear()
            hwAccelRevision++
            accelInvalidate = true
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

        // Drop sections that left the keep cube — Triangle caches were the 10GB RAM hog.
        val evicted = cachedSections.entries.removeIf { (_, update) ->
            !inKeepRange(update.x, update.y, update.z, cameraX, cameraY, cameraZ, radius)
        }
        if (evicted) hwAccelRevision++

        if (cameraMoved) {
            val previous = cameraSection
            cameraSection = newCameraSection
            // Only clear vacated hash slots and upload newly entered sections.
            // Re-uploading every nearby section on each boundary cross tore the atlas mid-frame
            // (HW compute raced texture writes) and flashed huge black shadows.
            if (previous == Long.MIN_VALUE) {
                cachedSections.forEach { (key, update) ->
                    if (update.isNear(cameraX, cameraY, cameraZ)) dirtySections += key
                }
            } else {
                val previousX = SectionPos.x(previous)
                val previousY = SectionPos.y(previous)
                val previousZ = SectionPos.z(previous)
                cachedSections.forEach { (key, update) ->
                    val wasNear = update.isNear(previousX, previousY, previousZ)
                    val nearNow = update.isNear(cameraX, cameraY, cameraZ)
                    if (wasNear && !nearNow) {
                        clearSectionTag(update.x, update.y, update.z)
                    } else if (!wasNear && nearNow) {
                        dirtySections += key
                        // SW triangle CPU was freed after atlas upload — force recompile to refill.
                        if (update.sw.triangles.isEmpty()) queueRecapture(key)
                    }
                }
                // Sections skipped/evicted while far need vanilla recompile to re-capture.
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

        val rebuildEmissives = cameraMoved || dirtySections.isNotEmpty()
        if (dirtySections.isNotEmpty() || uploadedAtlasGeneration != triangleAtlasGeneration) {
            synchronized(capacityLock) {
                if (uploadedAtlasGeneration != triangleAtlasGeneration) {
                    triangles?.close()
                    triangles = null
                    uploadedAtlasGeneration = triangleAtlasGeneration
                    cachedSections.forEach { (key, update) ->
                        if (update.isNear(cameraX, cameraY, cameraZ)) dirtySections += key
                    }
                }
                ensureTextures()
                val pageHeight = trianglePageHeight
                val pageBytes = trianglePageBytes()
                val encoder = RenderSystem.getDevice().createCommandEncoder()
                val trianglePage = ensureTriangleUploadPage(pageBytes)
                try {
                    MemoryStack.stackPush().use { stack ->
                        val source = stack.malloc(SECTION_SIZE * SECTION_SIZE)
                        val rangeSource = stack.malloc(SECTION_SIZE * SECTION_SIZE * 16)
                        val tag = stack.malloc(SECTION_TAG_BYTES)
                        while (true) {
                            val update = cachedSections[dirtySections.poll() ?: break] ?: continue
                            if (update.level !== currentLevel || !update.isNear(cameraX, cameraY, cameraZ)) continue
                            if (update.sw.cells.size != SECTION_VOLUME) continue
                            if (update.sw.triangles.isEmpty()) continue

                            val slotX = Math.floorMod(update.x, SCENE_SECTION_DIAMETER)
                            val slotY = Math.floorMod(update.y, SCENE_SECTION_DIAMETER)
                            val slotZ = Math.floorMod(update.z, SCENE_SECTION_DIAMETER)
                            val page = slotX + slotY * SCENE_SECTION_DIAMETER + slotZ * SCENE_SECTION_DIAMETER * SCENE_SECTION_DIAMETER
                            val pageX = page % SECTION_PAGES_PER_ROW
                            val pageY = page / SECTION_PAGES_PER_ROW
                            for (z in 0 until SECTION_SIZE) {
                                source.clear()
                                source.put(update.sw.cells, z * SECTION_SIZE * SECTION_SIZE, SECTION_SIZE * SECTION_SIZE).flip()
                                encoder.writeToTexture(
                                    voxels!!.texture, source, 0, 0,
                                    pageX * SECTION_PAGE_SIZE, pageY * SECTION_PAGE_SIZE + z * 4, SECTION_PAGE_SIZE, 4
                                )

                                rangeSource.clear()
                                for (cell in z * SECTION_SIZE * SECTION_SIZE until (z + 1) * SECTION_SIZE * SECTION_SIZE) {
                                    rangeSource
                                        .putInt(update.sw.triangleRanges[cell * 2])
                                        .putInt(update.sw.triangleRanges[cell * 2 + 1])
                                        .putLong(0L)
                                }
                                rangeSource.flip()
                                encoder.writeToTexture(
                                    triangleRanges!!.texture, rangeSource, 0, 0,
                                    pageX * SECTION_PAGE_SIZE, pageY * SECTION_PAGE_SIZE + z * 4, SECTION_PAGE_SIZE, 4
                                )
                            }

                            trianglePage.clear()
                            if (update.sw.triangles.isNotEmpty()) {
                                update.sw.triangles.forEach { trianglePage.putFloat(it) }
                            }
                            while (trianglePage.hasRemaining()) {
                                trianglePage.putFloat(0.0f)
                            }
                            trianglePage.position(0).limit(pageBytes)
                            encoder.writeToTexture(
                                triangles!!.texture, trianglePage, 0, 0,
                                page % TRIANGLE_PAGES_PER_ROW * TRIANGLE_PAGE_WIDTH,
                                page / TRIANGLE_PAGES_PER_ROW * pageHeight,
                                TRIANGLE_PAGE_WIDTH, pageHeight
                            )

                            tag.clear()
                            val triCount = update.sw.triangles.size / Triangle.GPU_FLOATS
                            update.sw.uploadedTriangleCount = triCount
                            tag
                                .putInt(update.x).putInt(update.y).putInt(update.z)
                                .putInt(triCount + 1)
                                .flip()
                            encoder.writeToTexture(
                                sectionTags!!.texture, tag, 0, 0,
                                page % SECTION_PAGES_PER_ROW, page / SECTION_PAGES_PER_ROW, 1, 1
                            )
                            // Triangle atlas is on the GPU now — free the host copy.
                            update.sw.releaseTriangleCpu()
                        }
                    }
                } finally {
                    // triangleUploadPage is reused
                }
            }
        }

        if (rebuildEmissives) uploadEmissiveList(cameraX, cameraY, cameraZ)
    }

    fun bind(pass: RenderPass) {
        val sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)
        pass.setUniform("SceneVoxels", voxels!!.view, sampler)
        pass.setUniform("SceneSections", sectionTags!!.view, sampler)
        pass.setUniform("SceneTriangles", triangles!!.view, sampler)
        pass.setUniform("SceneTriangleRanges", triangleRanges!!.view, sampler)
    }

    fun sceneBindings(): RaySceneBindings? {
        if (level == null) return null
        ensureTextures()
        return RaySceneBindings(
            voxels = voxels!!.view,
            sectionTags = sectionTags!!.view,
            triangles = triangles!!.view,
            triangleRanges = triangleRanges!!.view,
            emissives = emissives!!.view,
            emissiveRanges = emissiveRanges!!.view,
        )
    }

    fun bindEmissives(pass: RenderPass) {
        val sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)
        pass.setUniform("EmissiveLights", emissives!!.view, sampler)
        pass.setUniform("EmissiveRanges", emissiveRanges!!.view, sampler)
    }

    private fun uploadEmissiveList(cameraX: Int, cameraY: Int, cameraZ: Int) {
        ensureTextures()
        val floatCount = MAX_EMISSIVE_TRIANGLES * EMISSIVE_TRIANGLE_GPU_FLOATS
        val packed = emissiveUploadFloats?.takeIf { it.size == floatCount } ?: FloatArray(floatCount).also {
            emissiveUploadFloats = it
        }
        packed.fill(0f)
        val ranges = emissiveRangeScratch?.takeIf { it.size == SECTION_PAGE_SLOTS * 4 }
            ?: IntArray(SECTION_PAGE_SLOTS * 4).also { emissiveRangeScratch = it }
        ranges.fill(0)
        var count = 0
        for (update in cachedSections.values) {
            if (!update.isNear(cameraX, cameraY, cameraZ)) continue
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
                    packedTris, i, packed, count * EMISSIVE_TRIANGLE_GPU_FLOATS,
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
            EMISSIVE_ATLAS_WIDTH, EMISSIVE_ATLAS_HEIGHT
        )
        rangeBuffer.asIntBuffer().put(ranges).flip()
        rangeBuffer.limit(rangeBytes)
        encoder.writeToTexture(
            emissiveRanges!!.texture, rangeBuffer, 0, 0, 0, 0,
            SECTION_PAGES_PER_ROW, SECTION_PAGE_ROWS
        )
    }

    private fun ensureTriangleUploadPage(pageBytes: Int): java.nio.ByteBuffer {
        val existing = triangleUploadPage
        if (existing != null && existing.capacity() >= pageBytes) {
            return existing.clear()
        }
        existing?.let { MemoryUtil.memFree(it) }
        return MemoryUtil.memAlloc(pageBytes).also { triangleUploadPage = it }
    }

    private fun ensureEmissiveUploadBuffer(bytes: Int): java.nio.ByteBuffer {
        val existing = emissiveUploadBuffer
        if (existing != null && existing.capacity() >= bytes) {
            return existing.clear()
        }
        existing?.let { MemoryUtil.memFree(it) }
        return MemoryUtil.memAlloc(bytes).also { emissiveUploadBuffer = it }
    }

    private fun ensureEmissiveRangeBuffer(bytes: Int): java.nio.ByteBuffer {
        val existing = emissiveRangeBuffer
        if (existing != null && existing.capacity() >= bytes) {
            return existing.clear()
        }
        existing?.let { MemoryUtil.memFree(it) }
        return MemoryUtil.memAlloc(bytes).also { emissiveRangeBuffer = it }
    }


    private fun clearSectionTag(sectionX: Int, sectionY: Int, sectionZ: Int) {
        ensureTextures()
        val encoder = RenderSystem.getDevice().createCommandEncoder()
        MemoryStack.stackPush().use { stack ->
            val emptyTag = stack.calloc(SECTION_TAG_BYTES)
            val page = Math.floorMod(sectionX, SCENE_SECTION_DIAMETER) +
                Math.floorMod(sectionY, SCENE_SECTION_DIAMETER) * SCENE_SECTION_DIAMETER +
                Math.floorMod(sectionZ, SCENE_SECTION_DIAMETER) * SCENE_SECTION_DIAMETER * SCENE_SECTION_DIAMETER
            encoder.writeToTexture(
                sectionTags!!.texture, emptyTag, 0, 0,
                page % SECTION_PAGES_PER_ROW, page / SECTION_PAGES_PER_ROW, 1, 1,
            )
        }
    }

    private fun ensureTextures() {
        if (voxels == null) {
            voxels = SceneTexture("Ray voxels", GpuFormat.R8_UINT, VOXEL_ATLAS_WIDTH, VOXEL_ATLAS_HEIGHT)
            sectionTags = SceneTexture("Ray section tags", GpuFormat.RGBA32_SINT, SECTION_PAGES_PER_ROW, SECTION_PAGE_ROWS)
            triangleRanges = SceneTexture("Ray triangle ranges", GpuFormat.RGBA32_SINT, VOXEL_ATLAS_WIDTH, VOXEL_ATLAS_HEIGHT)
            emissives = SceneTexture(
                "Ray emissive triangles", GpuFormat.RGBA32_FLOAT,
                EMISSIVE_ATLAS_WIDTH, EMISSIVE_ATLAS_HEIGHT
            )
            emissiveRanges = SceneTexture(
                "Ray emissive ranges", GpuFormat.RGBA32_SINT,
                SECTION_PAGES_PER_ROW, SECTION_PAGE_ROWS
            )
            val encoder = RenderSystem.getDevice().createCommandEncoder()
            MemoryStack.stackPush().use { stack ->
                val emptyTags = stack.calloc(SECTION_PAGES_PER_ROW * SECTION_PAGE_ROWS * SECTION_TAG_BYTES)
                encoder.writeToTexture(
                    sectionTags!!.texture, emptyTags, 0, 0, 0, 0,
                    SECTION_PAGES_PER_ROW, SECTION_PAGE_ROWS
                )
                encoder.writeToTexture(
                    emissiveRanges!!.texture, emptyTags, 0, 0, 0, 0,
                    SECTION_PAGES_PER_ROW, SECTION_PAGE_ROWS
                )
            }
        }
        if (triangles == null) {
            triangles = SceneTexture(
                "Ray triangles", GpuFormat.RGBA32_FLOAT,
                TRIANGLE_ATLAS_WIDTH, triangleAtlasHeight()
            )
            if (uploadedAtlasGeneration < 0) uploadedAtlasGeneration = triangleAtlasGeneration
        }
    }

    override fun close() {
        closeTextures()
        cachedSections.clear()
        dirtySections.clear()
        recaptureQueue.clear()
        queuedRecaptures.clear()
        level = null
        emissiveCount = 0
        maxSectionTriangles = INITIAL_MAX_SECTION_TRIANGLES
        triangleAtlasGeneration = 0
        uploadedAtlasGeneration = -1
        accelInvalidate = true
        emissiveUploadFloats = null
        triangleUploadPage?.let { MemoryUtil.memFree(it) }; triangleUploadPage = null
        emissiveUploadBuffer?.let { MemoryUtil.memFree(it) }; emissiveUploadBuffer = null
        emissiveRangeBuffer?.let { MemoryUtil.memFree(it) }; emissiveRangeBuffer = null
    }

    private fun closeTextures() {
        voxels?.close()
        sectionTags?.close()
        triangles?.close()
        triangleRanges?.close()
        emissives?.close()
        emissiveRanges?.close()
        voxels = null
        sectionTags = null
        triangles = null
        triangleRanges = null
        emissives = null
        emissiveRanges = null
        uploadedAtlasGeneration = -1
    }

    private fun scanSection(
        scratch: CaptureScratch,
        region: RenderSectionRegion,
        origin: BlockPos,
    ): ByteArray {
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
                    if (state.isSolidRender) {
                        cells[cell] = 1
                    }
                    if (!state.isAir) occupied[cell] = 1
                    emissionLevels[cell] = state.lightEmission.toFloat()
                }
            }
        }
        return cells
    }

    private fun capturePackedMeshes(
        scratch: CaptureScratch,
        results: SectionCompiler.Results,
    ): Pair<PackedTriangles, PackedTriangles> {
        val builder = scratch.builder
        val solid = scratch.cells
        val occupied = scratch.occupied
        val emissionLevels = scratch.emission
        builder.reset()
        walkMeshQuads(scratch, results) { opaque, vertices, uvs ->
            val cellIndex = Triangle.emissiveCellIndex(
                vertices, opaque, solid, occupied, emissionLevels,
            )
            val lightLevel = emissionLevels[cellIndex]
            builder.appendTri(vertices, uvs, 0, 1, 2, opaque, lightLevel, cellIndex)
            builder.appendTri(vertices, uvs, 2, 3, 0, opaque, lightLevel, cellIndex)
        }
        return builder.buildHw() to builder.buildEmissive()
    }

    private fun packAccelInput(packed: PackedTriangles, sectionPos: SectionPos): SectionAccelArrays {
        if (packed.isEmpty()) return SectionAccelArrays.EMPTY
        var opaqueCount = 0
        var nonOpaqueCount = 0
        for (i in 0 until packed.count) {
            val light = packed.posUvLight[i * PackedTriangles.FLOATS_PER_TRI + 15]
            if (PackedTriangles.opaque(packed.meta[i]) && light <= 0f) opaqueCount++ else nonOpaqueCount++
        }
        val vertices = FloatArray((opaqueCount + nonOpaqueCount) * 9)
        val attrs = FloatArray(nonOpaqueCount * SceneAcceleration.NON_OPAQUE_ATTR_FLOATS)
        val ox = sectionPos.x() * SECTION_SIZE.toFloat()
        val oy = sectionPos.y() * SECTION_SIZE.toFloat()
        val oz = sectionPos.z() * SECTION_SIZE.toFloat()
        var opaqueIndex = 0
        var nonOpaqueIndex = opaqueCount
        var attrIndex = 0
        for (i in 0 until packed.count) {
            val base = i * PackedTriangles.FLOATS_PER_TRI
            val d = packed.posUvLight
            val light = d[base + 15]
            val opaque = PackedTriangles.opaque(packed.meta[i]) && light <= 0f
            val out = if (opaque) opaqueIndex++ else nonOpaqueIndex++
            val dst = out * 9
            var ax = d[base] + ox; var ay = d[base + 1] + oy; var az = d[base + 2] + oz
            var bx = d[base + 3] + ox; var by = d[base + 4] + oy; var bz = d[base + 5] + oz
            var cx = d[base + 6] + ox; var cy = d[base + 7] + oy; var cz = d[base + 8] + oz
            vertices[dst] = ax; vertices[dst + 1] = ay; vertices[dst + 2] = az
            vertices[dst + 3] = bx; vertices[dst + 4] = by; vertices[dst + 5] = bz
            vertices[dst + 6] = cx; vertices[dst + 7] = cy; vertices[dst + 8] = cz
            if (!opaque) {
                val a = attrIndex * SceneAcceleration.NON_OPAQUE_ATTR_FLOATS
                attrs[a + 1] = light
                attrs[a + 2] = d[base + 9]; attrs[a + 3] = d[base + 10]
                attrs[a + 4] = d[base + 11]; attrs[a + 5] = d[base + 12]
                attrs[a + 6] = d[base + 13]; attrs[a + 7] = d[base + 14]
                attrIndex++
            }
        }
        return SectionAccelArrays(vertices, attrs, opaqueCount, nonOpaqueCount)
    }

    private fun packSwScene(hwTriangles: PackedTriangles, cells: ByteArray): SwSectionCapture {
        // Own a copy — capture scratch is reused on this worker thread.
        val cellsCopy = cells.copyOf()
        if (hwTriangles.isEmpty()) {
            return SwSectionCapture(cellsCopy, FloatArray(0), IntArray(SECTION_VOLUME * 2))
        }
        val count = hwTriangles.count
        val meta = hwTriangles.meta
        require(meta.size >= count) { "PackedTriangles meta shorter than count" }
        var filtered = 0
        for (i in 0 until count) {
            val cellIndex = PackedTriangles.cellIndex(meta[i])
            if (cellsCopy[cellIndex].toInt() != 0) continue
            filtered++
            if (filtered >= maxSectionTriangles) break
        }
        ensureTriangleCapacity(filtered)
        val triCount = filtered.coerceAtMost(maxSectionTriangles)
        val order = ArrayList<Int>(triCount)
        for (i in 0 until count) {
            if (order.size >= triCount) break
            val cellIndex = PackedTriangles.cellIndex(meta[i])
            if (cellsCopy[cellIndex].toInt() != 0) continue
            order += i
        }
        order.sortBy { PackedTriangles.cellIndex(meta[it]) }
        val packed = FloatArray(order.size * Triangle.GPU_FLOATS)
        val ranges = IntArray(SECTION_VOLUME * 2)
        for (index in order.indices) {
            val srcTri = order[index]
            writePackedLocalGpu(hwTriangles, srcTri, packed, index * Triangle.GPU_FLOATS)
            val cellIndex = PackedTriangles.cellIndex(meta[srcTri])
            val range = cellIndex * 2
            if (ranges[range + 1] == 0) ranges[range] = index
            ranges[range + 1]++
        }
        return SwSectionCapture(cellsCopy, packed, ranges)
    }

    private fun writePackedLocalGpu(src: PackedTriangles, tri: Int, dest: FloatArray, destOffset: Int) {
        writePackedWorldGpu(src, tri, dest, destOffset, 0, 0, 0)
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
        val atlas = LuminaAtlas.BLOCK.ordinal.toFloat()
        fun corner(destCorner: Int, posOff: Int, uvOff: Int, writeOpaque: Boolean, writeLight: Float) {
            val o = destOffset + destCorner * Triangle.CORNER_FLOATS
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

    private inline fun walkMeshQuads(
        scratch: CaptureScratch,
        results: SectionCompiler.Results,
        block: (opaque: Boolean, vertices: FloatArray, uvs: FloatArray) -> Unit,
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
                block(opaque, vertices, uvs)
            }
        }
    }
}

/** Software-only section data: voxel bits + cell-sorted triangle atlas. */
private class SwSectionCapture(
    val cells: ByteArray,
    var triangles: FloatArray,
    val triangleRanges: IntArray,
    var uploadedTriangleCount: Int = triangles.size / Triangle.GPU_FLOATS,
) {
    fun releaseTriangleCpu() {
        if (triangles.isEmpty()) return
        uploadedTriangleCount = triangles.size / Triangle.GPU_FLOATS
        triangles = FloatArray(0)
    }
}

private class SectionUpdate(
    val level: Any?,
    val x: Int,
    val y: Int,
    val z: Int,
    var accel: SectionAccelArrays,
    val emissives: PackedTriangles,
    val sw: SwSectionCapture,
    val revision: Int,
    var hwUploadPending: Boolean = true,
) {
    fun isNear(cameraX: Int, cameraY: Int, cameraZ: Int): Boolean =
        kotlin.math.abs(x - cameraX) <= SCENE_SECTION_RADIUS &&
            kotlin.math.abs(y - cameraY) <= SCENE_SECTION_RADIUS &&
            kotlin.math.abs(z - cameraZ) <= SCENE_SECTION_RADIUS

    /** Chebyshev radius in section coords for HW BLAS inclusion. */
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
        1
    )
    val view: GpuTextureView = RenderSystem.getDevice().createTextureView(texture)

    override fun close() {
        view.close()
        texture.close()
    }
}

/** HW BLAS input: compact packed section triangles. */
data class SectionAccelBuild(val key: Long, val revision: Int)

data class SectionAccelArrays(
    val vertices: FloatArray,
    val attrs: FloatArray,
    val opaqueTriCount: Int,
    val nonOpaqueTriCount: Int,
) {
    val triangleCount: Int get() = opaqueTriCount + nonOpaqueTriCount
    companion object { val EMPTY = SectionAccelArrays(FloatArray(0), FloatArray(0), 0, 0) }
}

data class SectionAccelInput(
    val key: Long,
    val sectionX: Int,
    val sectionY: Int,
    val sectionZ: Int,
    val accel: SectionAccelArrays,
    val revision: Int,
)
