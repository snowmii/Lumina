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
private const val TRIANGLE_FLOATS = 24
private const val TRIANGLE_TEXELS = 6
private const val TRIANGLE_PAGE_WIDTH = 256
private const val TRIANGLE_PAGES_PER_ROW = 4
private const val TRIANGLE_ATLAS_WIDTH = TRIANGLE_PAGE_WIDTH * TRIANGLE_PAGES_PER_ROW
private const val SECTION_PAGE_SLOTS =
    SCENE_SECTION_DIAMETER * SCENE_SECTION_DIAMETER * SCENE_SECTION_DIAMETER
// Per-section emissive (start,count); shader samples ±1 section neighborhood only.
private const val MAX_EMISSIVE_TRIANGLES = 8192
private const val EMISSIVE_TRIANGLE_FLOATS = TRIANGLE_FLOATS
private const val EMISSIVE_ATLAS_WIDTH = 1024
private const val EMISSIVE_ATLAS_HEIGHT = MAX_EMISSIVE_TRIANGLES * TRIANGLE_TEXELS / EMISSIVE_ATLAS_WIDTH
private const val EMISSIVE_RANGE_BYTES = 16

class RayScene : AutoCloseable {
    private val cachedSections = ConcurrentHashMap<Long, SectionUpdate>()
    private val dirtySections = ConcurrentLinkedQueue<Long>()
    private val capacityLock = Any()
    @Volatile
    var maxSectionTriangles: Int = INITIAL_MAX_SECTION_TRIANGLES
        private set
    @Volatile
    private var triangleAtlasGeneration = 0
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

    /** Rows per section page — must match CPU upload and EmissiveInfo.z / cameraBlockPosition.w. */
    val trianglePageHeight: Int
        get() = maxSectionTriangles * TRIANGLE_TEXELS / TRIANGLE_PAGE_WIDTH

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
        val cells = ByteArray(SECTION_VOLUME)
        val emissionLevels = FloatArray(SECTION_VOLUME)
        val origin = sectionPos.origin()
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
                    emissionLevels[cell] = state.lightEmission.toFloat()
                }
            }
        }

        val triangleCapture = captureTriangles(results, cells, emissionLevels, origin)
        val key = sectionPos.asLong()
        val previousRevision = cachedSections[key]?.revision ?: 0
        cachedSections[key] = SectionUpdate(
            Minecraft.getInstance().level,
            sectionPos.x(), sectionPos.y(), sectionPos.z(),
            cells, triangleCapture.data, triangleCapture.ranges,
            triangleCapture.emissives,
            previousRevision + 1,
        )
        dirtySections += key
    }

    fun upload() {
        val currentLevel = Minecraft.getInstance().level ?: return
        if (level !== currentLevel) {
            closeTextures()
            level = currentLevel
            cameraSection = Long.MIN_VALUE
            cachedSections.entries.removeIf { it.value.level !== currentLevel }
            dirtySections.clear()
        }
        ensureTextures()

        val camera = Minecraft.getInstance().gameRenderer.mainCamera().position()
        val cameraX = SectionPos.blockToSectionCoord(camera.x)
        val cameraY = SectionPos.blockToSectionCoord(camera.y)
        val cameraZ = SectionPos.blockToSectionCoord(camera.z)
        val newCameraSection = SectionPos.asLong(cameraX, cameraY, cameraZ)
        val cameraMoved = cameraSection != newCameraSection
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
                val trianglePage = MemoryUtil.memAlloc(pageBytes)
                try {
                    MemoryStack.stackPush().use { stack ->
                        val source = stack.malloc(SECTION_SIZE * SECTION_SIZE)
                        val rangeSource = stack.malloc(SECTION_SIZE * SECTION_SIZE * 16)
                        val tag = stack.malloc(SECTION_TAG_BYTES)
                        while (true) {
                            val update = cachedSections[dirtySections.poll() ?: break] ?: continue
                            if (update.level !== currentLevel || !update.isNear(cameraX, cameraY, cameraZ)) continue

                            val slotX = Math.floorMod(update.x, SCENE_SECTION_DIAMETER)
                            val slotY = Math.floorMod(update.y, SCENE_SECTION_DIAMETER)
                            val slotZ = Math.floorMod(update.z, SCENE_SECTION_DIAMETER)
                            val page = slotX + slotY * SCENE_SECTION_DIAMETER + slotZ * SCENE_SECTION_DIAMETER * SCENE_SECTION_DIAMETER
                            val pageX = page % SECTION_PAGES_PER_ROW
                            val pageY = page / SECTION_PAGES_PER_ROW
                            for (z in 0 until SECTION_SIZE) {
                                source.clear()
                                source.put(update.cells, z * SECTION_SIZE * SECTION_SIZE, SECTION_SIZE * SECTION_SIZE).flip()
                                encoder.writeToTexture(
                                    voxels!!.texture, source, 0, 0,
                                    pageX * SECTION_PAGE_SIZE, pageY * SECTION_PAGE_SIZE + z * 4, SECTION_PAGE_SIZE, 4
                                )

                                rangeSource.clear()
                                for (cell in z * SECTION_SIZE * SECTION_SIZE until (z + 1) * SECTION_SIZE * SECTION_SIZE) {
                                    rangeSource
                                        .putInt(update.triangleRanges[cell * 2])
                                        .putInt(update.triangleRanges[cell * 2 + 1])
                                        .putLong(0L)
                                }
                                rangeSource.flip()
                                encoder.writeToTexture(
                                    triangleRanges!!.texture, rangeSource, 0, 0,
                                    pageX * SECTION_PAGE_SIZE, pageY * SECTION_PAGE_SIZE + z * 4, SECTION_PAGE_SIZE, 4
                                )
                            }

                            trianglePage.clear()
                            if (update.triangles.isNotEmpty()) {
                                update.triangles.forEach { trianglePage.putFloat(it) }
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
                            tag
                                .putInt(update.x).putInt(update.y).putInt(update.z)
                                .putInt(update.triangles.size / TRIANGLE_FLOATS + 1)
                                .flip()
                            encoder.writeToTexture(
                                sectionTags!!.texture, tag, 0, 0,
                                page % SECTION_PAGES_PER_ROW, page / SECTION_PAGES_PER_ROW, 1, 1
                            )
                        }
                    }
                } finally {
                    MemoryUtil.memFree(trianglePage)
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

    fun accelInputs(cameraX: Int, cameraY: Int, cameraZ: Int): List<SectionAccelInput> {
        val out = ArrayList<SectionAccelInput>()
        for (update in cachedSections.values) {
            if (!update.isNear(cameraX, cameraY, cameraZ)) continue
            out += SectionAccelInput(
                key = SectionPos.asLong(update.x, update.y, update.z),
                sectionX = update.x,
                sectionY = update.y,
                sectionZ = update.z,
                cells = update.cells,
                triangles = update.triangles,
                revision = update.revision,
            )
        }
        return out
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
        val packed = FloatArray(MAX_EMISSIVE_TRIANGLES * EMISSIVE_TRIANGLE_FLOATS)
        val ranges = IntArray(SECTION_PAGE_SLOTS * 4)
        var count = 0
        for (update in cachedSections.values) {
            if (!update.isNear(cameraX, cameraY, cameraZ)) continue
            if (update.emissives.isEmpty()) continue
            val page = Math.floorMod(update.x, SCENE_SECTION_DIAMETER) +
                Math.floorMod(update.y, SCENE_SECTION_DIAMETER) * SCENE_SECTION_DIAMETER +
                Math.floorMod(update.z, SCENE_SECTION_DIAMETER) * SCENE_SECTION_DIAMETER * SCENE_SECTION_DIAMETER
            val start = count
            var offset = 0
            while (offset < update.emissives.size && count < MAX_EMISSIVE_TRIANGLES) {
                update.emissives.copyInto(
                    packed, count * EMISSIVE_TRIANGLE_FLOATS, offset, offset + EMISSIVE_TRIANGLE_FLOATS
                )
                offset += EMISSIVE_TRIANGLE_FLOATS
                count++
            }
            ranges[page * 4] = start
            ranges[page * 4 + 1] = count - start
            if (count >= MAX_EMISSIVE_TRIANGLES) break
        }
        emissiveCount = count
        val encoder = RenderSystem.getDevice().createCommandEncoder()
        val bytes = MAX_EMISSIVE_TRIANGLES * EMISSIVE_TRIANGLE_FLOATS * 4
        val buffer = MemoryUtil.memAlloc(bytes)
        val rangeBytes = SECTION_PAGE_SLOTS * EMISSIVE_RANGE_BYTES
        val rangeBuffer = MemoryUtil.memAlloc(rangeBytes)
        try {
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
        } finally {
            MemoryUtil.memFree(buffer)
            MemoryUtil.memFree(rangeBuffer)
        }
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
        level = null
        emissiveCount = 0
        maxSectionTriangles = INITIAL_MAX_SECTION_TRIANGLES
        triangleAtlasGeneration = 0
        uploadedAtlasGeneration = -1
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

    private fun captureTriangles(
        results: SectionCompiler.Results,
        cells: ByteArray,
        emissionLevels: FloatArray,
        sectionOrigin: BlockPos,
    ): TriangleCapture {
        val captured = ArrayList<CapturedTriangle>()
        val emissives = ArrayList<Float>()
        for (layer in arrayOf(ChunkSectionLayer.SOLID, ChunkSectionLayer.CUTOUT, ChunkSectionLayer.TRANSLUCENT)) {
            val mesh = results.renderedLayers[layer] ?: continue
            val draw = mesh.drawState()
            if (draw.primitiveTopology() != PrimitiveTopology.QUADS) continue
            val position = draw.format().getElement("Position") ?: continue
            val uv = draw.format().getElement("UV0") ?: continue
            val color = draw.format().getElement("Color") ?: continue
            val buffer = mesh.vertexBuffer().duplicate().order(ByteOrder.nativeOrder())
            val stride = draw.format().vertexSize
            val vertices = FloatArray(12)
            val uvs = FloatArray(8)
            val colors = IntArray(4)
            val material = when (layer) {
                ChunkSectionLayer.SOLID -> 0.0f
                ChunkSectionLayer.CUTOUT -> 1.0f
                ChunkSectionLayer.TRANSLUCENT -> 2.0f
            }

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
                    colors[vertex] = buffer.getInt(buffer.position() + color.offset() + vertexOffset)
                }
                val cell = triangleCell(vertices)
                val emission = emissionLevels[cell]
                if (emission > 0.0f && emissives.size / EMISSIVE_TRIANGLE_FLOATS + 2 <= MAX_EMISSIVE_TRIANGLES) {
                    captureTriangleValues(vertices, uvs, colors, emission, sectionOrigin, 0, 1, 2)
                        .forEach(emissives::add)
                    captureTriangleValues(vertices, uvs, colors, emission, sectionOrigin, 2, 3, 0)
                        .forEach(emissives::add)
                }
                if (cells[cell].toInt() == 0) {
                    ensureTriangleCapacity(captured.size + 2)
                    if (captured.size + 2 <= maxSectionTriangles) {
                        captured += captureTriangle(cell, vertices, uvs, colors, material, 0, 1, 2)
                        captured += captureTriangle(cell, vertices, uvs, colors, material, 2, 3, 0)
                    }
                }
            }
        }
        return buildTriangleCapture(captured, emissives.toFloatArray())
    }

    private fun triangleCell(vertices: FloatArray): Int {
        val edge1X = vertices[3] - vertices[0]
        val edge1Y = vertices[4] - vertices[1]
        val edge1Z = vertices[5] - vertices[2]
        val edge2X = vertices[6] - vertices[0]
        val edge2Y = vertices[7] - vertices[1]
        val edge2Z = vertices[8] - vertices[2]
        val normalX = edge1Y * edge2Z - edge1Z * edge2Y
        val normalY = edge1Z * edge2X - edge1X * edge2Z
        val normalZ = edge1X * edge2Y - edge1Y * edge2X
        val normalLength = kotlin.math.sqrt(normalX * normalX + normalY * normalY + normalZ * normalZ)
        val inward = if (normalLength > 0.000001f) 0.01f / normalLength else 0.0f
        val x = kotlin.math.floor((vertices[0] + vertices[3] + vertices[6] + vertices[9]) * 0.25f - normalX * inward).toInt().coerceIn(0, 15)
        val y = kotlin.math.floor((vertices[1] + vertices[4] + vertices[7] + vertices[10]) * 0.25f - normalY * inward).toInt().coerceIn(0, 15)
        val z = kotlin.math.floor((vertices[2] + vertices[5] + vertices[8] + vertices[11]) * 0.25f - normalZ * inward).toInt().coerceIn(0, 15)
        return x + y * SECTION_SIZE + z * SECTION_SIZE * SECTION_SIZE
    }

    private fun captureTriangle(
        cell: Int,
        vertices: FloatArray,
        uvs: FloatArray,
        colors: IntArray,
        material: Float,
        a: Int,
        b: Int,
        c: Int,
    ): CapturedTriangle {
        return CapturedTriangle(cell, captureTriangleValues(vertices, uvs, colors, material, null, a, b, c))
    }

    private fun captureTriangleValues(
        vertices: FloatArray,
        uvs: FloatArray,
        colors: IntArray,
        material: Float,
        sectionOrigin: BlockPos?,
        a: Int,
        b: Int,
        c: Int,
    ): FloatArray {
        val output = FloatArray(TRIANGLE_FLOATS)
        var target = 0
        for (vertex in intArrayOf(a, b, c)) {
            val color = colors[vertex]
            val u = uvs[vertex * 2]
            val v = uvs[vertex * 2 + 1]
            output[target++] = vertices[vertex * 3] + (sectionOrigin?.x ?: 0)
            output[target++] = vertices[vertex * 3 + 1] + (sectionOrigin?.y ?: 0)
            output[target++] = vertices[vertex * 3 + 2] + (sectionOrigin?.z ?: 0)
            output[target++] = u
            output[target++] = v
            output[target++] = (color and 0x00FFFFFF).toFloat()
            output[target++] = (color ushr 24) / 255.0f
            output[target++] = material
        }
        return output
    }

    private fun buildTriangleCapture(captured: MutableList<CapturedTriangle>, emissives: FloatArray): TriangleCapture {
        captured.sortBy { it.cell }
        val output = FloatArray(captured.size * TRIANGLE_FLOATS)
        val ranges = IntArray(SECTION_VOLUME * 2)
        captured.forEachIndexed { index, triangle ->
            val range = triangle.cell * 2
            if (ranges[range + 1] == 0) ranges[range] = index
            ranges[range + 1]++
            triangle.values.copyInto(output, index * TRIANGLE_FLOATS)
        }
        return TriangleCapture(output, ranges, emissives)
    }

}

private data class CapturedTriangle(val cell: Int, val values: FloatArray)
private data class TriangleCapture(val data: FloatArray, val ranges: IntArray, val emissives: FloatArray)

private class SectionUpdate(
    val level: Any?, val x: Int, val y: Int, val z: Int,
    val cells: ByteArray, val triangles: FloatArray, val triangleRanges: IntArray,
    val emissives: FloatArray,
    val revision: Int,
) {
    fun isNear(cameraX: Int, cameraY: Int, cameraZ: Int): Boolean =
        kotlin.math.abs(x - cameraX) <= SCENE_SECTION_RADIUS &&
            kotlin.math.abs(y - cameraY) <= SCENE_SECTION_RADIUS &&
            kotlin.math.abs(z - cameraZ) <= SCENE_SECTION_RADIUS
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

data class SectionAccelInput(
    val key: Long,
    val sectionX: Int,
    val sectionY: Int,
    val sectionZ: Int,
    val cells: ByteArray,
    val triangles: FloatArray,
    val revision: Int,
)
