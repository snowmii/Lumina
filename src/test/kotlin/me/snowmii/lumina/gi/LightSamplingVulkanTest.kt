package me.snowmii.lumina.gi

import me.snowmii.lumina.scene.EmitterFace
import me.snowmii.lumina.scene.EmissiveQuads
import me.snowmii.lumina.scene.LightOwner
import me.snowmii.lumina.scene.SectionEmitters
import me.snowmii.lumina.scene.SurfaceLight
import me.snowmii.lumina.scene.surfaceLight
import me.snowmii.lumina.textures.BindlessTextureRegistry
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.accel.AccelerationStructure
import me.snowmii.lumina.vk.accel.tlasSizes
import me.snowmii.lumina.vk.commands.GpuImage
import me.snowmii.lumina.vk.commands.ImageBinding
import me.snowmii.lumina.vk.commands.clearColorImage
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.commands.transitionToGeneral
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.pipeline.TextureTable
import me.snowmii.lumina.vk.withTestGpu
import net.minecraft.core.BlockPos
import org.joml.Quaternionf
import org.joml.Vector2f
import org.joml.Vector3d
import org.joml.Vector3f
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRAccelerationStructure.*
import org.lwjgl.vulkan.VK10.*
import kotlin.math.atan2
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LightSamplingVulkanTest {
    private fun lamp(owner: LightOwner, at: BlockPos) = surfaceLight(
        owner, at,
        listOf(
            EmitterFace(
                Vector3f(0f, 0f, 0f), Vector3f(1f, 0f, 0f), Vector3f(0f, 1f, 0f),
                Vector2f(0f, 0f), Vector2f(1f, 0f), Vector2f(0f, 1f),
                emission = 15f, tint = -1, texture = EmissiveQuads.TERRAIN_TEX, flags = 0,
            ),
        ),
    )

    private fun SceneLightSink.identity(): Pair<Int, Int> {
        val id = numbers.slots.active.getInt(0)
        return id to numbers.slots.generation(id)
    }

    @Test
    fun aLightIsStillItselfAfterMovingOrGoingDark() {
        val sink = SceneLightSink()
        val mob = LightOwner(LightOwner.Kind.ENTITY, 42L)
        fun show(vararg lights: SurfaceLight) = sink.putMoving(SectionEmitters(lights.toList()))
        assertTrue(show(lamp(mob, BlockPos(1, 2, 3))) > 0)
        val first = sink.identity()
        show(lamp(mob, BlockPos(2, 2, 3)))
        assertEquals(first, sink.identity())
        show()
        assertTrue(sink.numbers.slots.active.isEmpty)
        show(lamp(mob, BlockPos(9, 2, 3)))
        assertEquals(first, sink.identity())
    }

    @Test
    fun aPushedLampThatLandsIsStillTheSameLight() {
        val sink = SceneLightSink()
        val lamp = SectionEmitters(listOf(lamp(LightOwner(LightOwner.Kind.BLOCK, 7L), BlockPos.ZERO)))
        sink.putMoving(lamp)
        val pushed = sink.identity()
        sink.putTerrainSection(0L, lamp)
        sink.putMoving(SectionEmitters(emptyList()))
        assertEquals(pushed, sink.identity())
        assertEquals(1, sink.numbers.slots.active.size)
        assertTrue(sink.numbers.slots.drainDarkened().isEmpty())
        sink.removeTerrainSection(0L)
        assertTrue(sink.numbers.slots.active.isEmpty)
    }

    @Test
    fun sameFrameHandoffDoesNotDarkenOrReviveLight() {
        val sink = SceneLightSink()
        val owner = LightOwner(LightOwner.Kind.ENTITY, 99L)
        val emitter = SectionEmitters(listOf(lamp(owner, BlockPos(3, 4, 5))))
        sink.putEntitySection(0L, emitter)
        val id = sink.identity()
        sink.numbers.slots.drainDarkened()
        sink.numbers.slots.drainRevived()

        sink.removeEntitySection(0L)
        sink.putMoving(emitter)
        assertEquals(id, sink.identity())
        assertTrue(sink.numbers.slots.drainDarkened().isEmpty())
        assertTrue(!sink.numbers.slots.drainRevived())
    }

    @Test
    fun overlappingArenaHandoffReportsHandoffForSurvivingArena() {
        val sink = SceneLightSink()
        val owner = LightOwner(LightOwner.Kind.BLOCK, 123L)
        val movingLamp = SectionEmitters(listOf(lamp(owner, BlockPos(1, 2, 3))))
        val restingLamp = SectionEmitters(listOf(lamp(owner, BlockPos(2, 2, 3))))
        sink.putMoving(movingLamp)
        val id = sink.identity().first
        sink.putTerrainSection(0L, restingLamp)
        sink.putMoving(SectionEmitters(emptyList()))
        val handedOff = sink.numbers.slots.drainHandoff()
        assertTrue(id in handedOff)
        assertTrue(sink.numbers.slots.isActive(id))
        assertTrue(sink.numbers.slots.drainDarkened().isEmpty())
    }

    @Test
    fun aNumberGivenToAnotherLightIsNotMistakenForTheOldOne() {
        val sink = SceneLightSink()
        val seen = HashMap<Pair<Int, Int>, LightOwner>()
        for (i in 0L..<500L) {
            val owner = LightOwner(LightOwner.Kind.ENTITY, i)
            sink.putMoving(SectionEmitters(listOf(lamp(owner, BlockPos.ZERO))))
            assertEquals(owner, seen.getOrPut(sink.identity()) { owner })
        }
        assertTrue(sink.numbers.slots.end < 100)
    }

    @Test
    fun everyPickLandsOnAGlowingPartThatFacesTheSurface() = withTestGpu { gpu ->
        val lamps = mapOf(
            "cube" to box(Vector3f(), Vector3f(1f)),
            "flat item" to box(Vector3f(0f, 0f, 0.47f), Vector3f(1f, 1f, 0.53f)),
            "tilted cube" to box(Vector3f(0.2f), Vector3f(0.8f), Quaternionf().rotateXYZ(0.4f, 0.7f, 0.2f)),
            "beam" to listOf(face(Vector3f(), Vector3f(1f, 0f, 0f), Vector3f(0f, 4f, 0f), Vector2f(0f, 0f), Vector2f(1f, 4f), tiles = 4)),
            "sign text" to signText(),
        )
        val views = look(gpu.context, lamps.values.toList())
        lamps.entries.forEachIndexed { i, (name, faces) ->
            for (view in views[i]) {
                assertEquals(faces.sumOf { solidAngle(it, view.from) }.toFloat(), view.received, view.received * 0.05f, "$name from ${view.from}")
                assertTrue(view.received == 0f || view.missed < EDGE_ROUNDING, "$name from ${view.from} misses ${view.missed}")
                assertTrue(view.strayed < 0.05f, "$name from ${view.from}: rays end ${view.strayed} epsilons away from their place above the lamp")
                assertTrue(view.mismatch < 1e-3f, "$name from ${view.from} odds differ by ${view.mismatch}")
                assertTrue(view.glassMismatch < 1e-2f, "$name from ${view.from} odds behind glass differ by ${view.glassMismatch}")
            }
        }
    }

    @Test
    fun facesThatShadeEachOthersSideStillGiveTheRightAmountOfLight() = withTestGpu { gpu ->
        val turned = Quaternionf().rotateY(0.6f)
        val mob = box(Vector3f(0f, 0f, 0f), Vector3f(0.4f), turned) + box(Vector3f(0.6f, 0.5f, 0.2f), Vector3f(1f, 0.9f, 0.6f), turned)
        val swarm = List(12) { i ->
            val low = Vector3f(i % 4 * 0.25f, i / 4 * 0.3f, 0.2f)
            box(low, Vector3f(low).add(0.15f, 0.15f, 0.15f), Quaternionf().rotateY(i * 0.13f))
        }.flatten()
        val lamps = mapOf("mob" to mob, "loose triangles" to mob.flatMap(::halves), "swarm around a sign" to swarm + signText())
        val views = look(gpu.context, lamps.values.toList())
        lamps.entries.forEachIndexed { i, (name, faces) ->
            for (view in views[i]) {
                assertEquals(faces.sumOf { solidAngle(it, view.from) }.toFloat(), view.received, view.received * 0.05f, "$name from ${view.from}")
                assertTrue(view.mismatch < 1e-3f, "$name from ${view.from} odds differ by ${view.mismatch}")
            }
        }
    }

    @Test
    fun pushedMovingAndRotatedLightsStayAccurateAcrossArenaHandoffs() = withTestGpu { gpu ->
        val owner = LightOwner(LightOwner.Kind.BLOCK, 777L)
        val unitBox = box(Vector3f(0f, 0f, 0f), Vector3f(1f, 1f, 1f))
        val rotatedPose = box(Vector3f(0.1f, 0.1f, 0.1f), Vector3f(0.9f, 0.9f, 0.9f), Quaternionf().rotateXYZ(0.5f, 0.9f, 0.3f))
        val movingOrigin = BlockPos(-1, 0, 0)
        val restingOrigin = BlockPos(0, 0, 0)
        val movingLight = SectionEmitters(listOf(surfaceLight(owner, movingOrigin, unitBox)))
        val restingLight = SectionEmitters(listOf(surfaceLight(owner, restingOrigin, unitBox)))
        val rotatedLight = SectionEmitters(listOf(surfaceLight(owner, restingOrigin, rotatedPose)))
        val steps = listOf(
            Triple("moving at P (sec -1)", movingOrigin to unitBox) { sink: SceneLightSink -> sink.putMoving(movingLight); Unit },
            Triple("terrain at R (sec 0) while moving still at P", movingOrigin to unitBox) { sink: SceneLightSink -> sink.putTerrainSection(0L, restingLight); Unit },
            Triple("moving removed, terrain at R takes over", restingOrigin to unitBox) { sink: SceneLightSink -> sink.putMoving(SectionEmitters.EMPTY); Unit },
            Triple("rotated in place", restingOrigin to rotatedPose) { sink: SceneLightSink -> sink.putTerrainSection(0L, rotatedLight); Unit },
        )
        val random = Random(11)
        val from = generateSequence { Vector3f(random.nextFloat() * 8f - 4f, random.nextFloat() * 6f - 2.5f, random.nextFloat() * 6f - 2.5f) }
            .filter { it.distance(-0.5f, 0.5f, 0.5f) > 1.8f && it.distance(0.5f, 0.5f, 0.5f) > 1.8f }
            .take(VIEWPOINTS).toList()
        val ctx = gpu.context
        val bytes = VIEWPOINTS * VIEWPOINT_WORDS * 4L
        val storage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
        val sink = SceneLightSink()
        TextureTable(ctx, PathTraceLayout.PRESENT_BINDINGS.size, 128, 16).use { textures ->
            textures.resize(16, 0)
            PathTraceLayout.createDescriptorSet(ctx, textures.layout) { textures.set }.use { set ->
                val skyPipe = set.createCompute("assets/lumina/shaders/sky_cache_build.spv")
                val prepare = set.createCompute("assets/lumina/shaders/nee_at_prepare.spv")
                val sample = set.createCompute("light_sampling_test.spv")
                val lights = NeeAtLights(ctx)
                val skyBuf = DeviceBuffer.createDeviceLocal(ctx.vkDevice, PathTraceLayout.SKY_CACHE_BYTES, storage, false)
                val other = DeviceBuffer.createDeviceLocal(ctx.vkDevice, 256L, storage, false)
                val report = DeviceBuffer.createHostVisible(ctx.vkDevice, bytes, storage, preferCached = true)
                val usage = VK_IMAGE_USAGE_STORAGE_BIT or VK_IMAGE_USAGE_SAMPLED_BIT or VK_IMAGE_USAGE_TRANSFER_DST_BIT
                val (layered, white) = listOf(true, false).map {
                    GpuImage.create2D(ctx.vkDevice, TEXTURE_SIZE, TEXTURE_SIZE, VK_FORMAT_R16G16B16A16_SFLOAT, usage, arrayView = it)
                }
                val sizes = tlasSizes(ctx.vkDevice, 0, VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
                val tlasBuffer = DeviceBuffer.createDeviceLocal(
                    ctx.vkDevice, maxOf(256L, sizes.structure), storage or VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, true,
                )
                val tlas = AccelerationStructure.create(ctx.vkDevice, tlasBuffer, VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR, tlasBuffer.size())
                try {
                    textures.writeImage(LAMP_TEXTURE, white.view)
                    val packedSize = BindlessTextureRegistry.packSize(TEXTURE_SIZE, TEXTURE_SIZE)
                    val binding = ImageBinding(layered.view, layered.image, VK_FORMAT_R16G16B16A16_SFLOAT)
                    val flat = ImageBinding(white.view, white.image, VK_FORMAT_R16G16B16A16_SFLOAT)
                    val values = report.mapped().asFloatBuffer()
                    val written = VK_ACCESS_SHADER_READ_BIT or VK_ACCESS_SHADER_WRITE_BIT
                    var first = true
                    for ((label, expectedPair, mutate) in steps) {
                        val (expectedOrigin, expectedFaces) = expectedPair
                        mutate(sink)
                        val lightId = sink.numbers.slots.active.getInt(0)
                        from.forEachIndexed { i, p ->
                            val o = i * VIEWPOINT_WORDS
                            values.put(o, p.x).put(o + 1, p.y).put(o + 2, p.z).put(o + 3, Float.fromBits(lightId))
                        }
                        val cmd = ctx.allocateRecordingCommandBuffer()
                        if (first) {
                            for (image in listOf(layered, white)) {
                                cmd.transitionToGeneral(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, image.image)
                                cmd.clearColorImage(image.image, 1f)
                            }
                            cmd.memoryBarrier(VK_PIPELINE_STAGE_TRANSFER_BIT, ctx.shaderStages, VK_ACCESS_TRANSFER_WRITE_BIT, written)
                        }
                        val catalog = lights.prepare(cmd, sink, packedSize, { packedSize }, IntArray(0), sunOn = true, moonOn = false, skyChanged = first)
                        MemoryStack.stackPush().use { stack ->
                            val settings = stack.calloc(PathTraceDescriptorSet.SETTINGS_SIZE)
                            settings.putFloat(EXPOSURE_OFFSET, 1f)
                            settings.putFloat(208, 0f).putFloat(212, 0.7f).putFloat(216, 0.714f)
                            settings.putFloat(224, 1f).putFloat(228, 0f).putFloat(232, 0.00465f)
                            set.writeSettings(settings)
                        }
                        set.updateFrameBindings(
                            flat, tlas.handle(), other.handle(), listOf(binding, binding, flat),
                            PathTraceLayout.STORAGE_BINDINGS.associateWith {
                                StorageBufferBinding(
                                    when (it) {
                                        PathTraceLayout.NEE_AT_STORAGE_BINDING -> catalog
                                        PathTraceLayout.SKY_CACHE_BINDING -> skyBuf.handle()
                                        REPORT_BINDING -> report.handle()
                                        else -> other.handle()
                                    },
                                )
                            },
                            PathTraceLayout.STORAGE_IMAGE_BINDINGS.associateWith { binding },
                        )
                        if (first) {
                            set.dispatchGroups(cmd, skyPipe, PathTraceLayout.SKY_CACHE_GROUPS_X, PathTraceLayout.SKY_CACHE_GROUPS_Y)
                            cmd.memoryBarrier(ctx.shaderStages, ctx.shaderStages, written, written)
                            set.dispatchGroups(cmd, prepare, 8, 1, PHASE_ENV, PHASE_ENV)
                            cmd.memoryBarrier(ctx.shaderStages, ctx.shaderStages, written, written)
                            set.dispatchGroups(cmd, prepare, 1, 1, PHASE_ENV_TOTAL, PHASE_ENV_TOTAL)
                            cmd.memoryBarrier(ctx.shaderStages, ctx.shaderStages, written, written)
                            first = false
                        }
                        if (lights.tableCount > 0) {
                            set.dispatchGroups(cmd, prepare, lights.tableCount, 1, PHASE_BAKE, PHASE_BAKE)
                            cmd.memoryBarrier(ctx.shaderStages, ctx.shaderStages, written, written)
                        }
                        if (lights.dirtyLightCount > 0) {
                            set.dispatchGroups(cmd, prepare, neeAtGroups(lights.dirtyLightCount), 1, PHASE_FLUX, PHASE_FLUX)
                            cmd.memoryBarrier(ctx.shaderStages, ctx.shaderStages, written, written)
                        }
                        if (lights.weightsUpdateRequired) {
                            val g = neeAtGroups(lights.lightCount)
                            for ((ph, cnt) in listOf(PHASE_WEIGHT_SUMS to g, PHASE_GROUP_OFFSETS to 1, PHASE_WEIGHT_OFFSETS to g)) {
                                set.dispatchGroups(cmd, prepare, cnt, 1, ph, ph)
                                cmd.memoryBarrier(ctx.shaderStages, ctx.shaderStages, written, written)
                            }
                        }
                        if (lights.dirtySectionCount > 0) {
                            set.dispatchGroups(cmd, prepare, lights.dirtySectionCount, 1, PHASE_SECTION_WEIGHTS, PHASE_SECTION_WEIGHTS)
                            cmd.memoryBarrier(ctx.shaderStages, ctx.shaderStages, written, written)
                        }
                        set.dispatchGroups(cmd, sample, VIEWPOINTS, 1)
                        cmd.memoryBarrier(ctx.shaderStages, VK_PIPELINE_STAGE_HOST_BIT, VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT)
                        val token = ctx.enqueueOnEngineEncoder(cmd)
                        lights.submitted(token)
                        ctx.waitForDeviceIdle()
                        from.forEachIndexed { i, p ->
                            val o = i * VIEWPOINT_WORDS
                            val view = View(p, values.get(o + 4), values.get(o + 5), values.get(o + 6), values.get(o + 7), values.get(o + 8))
                            val localP = Vector3f(p).sub(expectedOrigin.x.toFloat(), expectedOrigin.y.toFloat(), expectedOrigin.z.toFloat())
                            val expected = expectedFaces.sumOf { solidAngle(it, localP) }.toFloat()
                            assertEquals(expected, view.received, maxOf(expected * 0.05f, 1e-4f), "$label from $p")
                            assertTrue(view.mismatch < 1e-3f, "$label from $p odds differ by ${view.mismatch}")
                        }
                    }
                } finally {
                    tlas.close(); tlasBuffer.close(); layered.close(); white.close(); report.close(); other.close(); skyBuf.close()
                    lights.close(); sample.close(); prepare.close(); skyPipe.close()
                }
            }
        }
    }

    private class View(val from: Vector3f, val missed: Float, val mismatch: Float, val received: Float, val strayed: Float, val glassMismatch: Float)

    private fun face(origin: Vector3f, e1: Vector3f, e2: Vector3f, from: Vector2f, to: Vector2f, tiles: Int = 1) = EmitterFace(
        origin, e1, e2, from, Vector2f(to.x - from.x, 0f), Vector2f(0f, to.y - from.y),
        emission = 1f, tint = -1, texture = LAMP_TEXTURE, flags = tiles - 1 shl EmissiveQuads.TILES_SHIFT,
    )

    private fun signText() = List(300) { i ->
        face(
            Vector3f(i % 30 / 30f, i / 30 / 10f, 0f), Vector3f(1 / 40f, 0f, 0f), Vector3f(0f, 1 / 15f, 0f),
            Vector2f(0.1f, 0.3f), Vector2f(0.2f, 0.45f),
        )
    }

    /** The two triangles of a face, one starting at a square corner and one at a sharp corner. */
    private fun halves(face: EmitterFace): List<EmitterFace> {
        val first = face.copy(flags = face.flags or EmissiveQuads.LONE)
        val second = first.copy(
            origin = Vector3f(face.origin).add(face.e1), e1 = Vector3f(face.e2), e2 = Vector3f(face.e2).sub(face.e1),
            uv = Vector2f(face.uv).add(face.uvE1), uvE1 = Vector2f(face.uvE2), uvE2 = Vector2f(face.uvE2).sub(face.uvE1),
        )
        return listOf(first, second)
    }

    private fun box(low: Vector3f, high: Vector3f, turn: Quaternionf = Quaternionf()): List<EmitterFace> {
        val size = Vector3f(high).sub(low)
        return (0..<3).flatMap { axis ->
            val u = Vector3f().setComponent((axis + 1) % 3, size[(axis + 1) % 3])
            val v = Vector3f().setComponent((axis + 2) % 3, size[(axis + 2) % 3])
            val across = Vector3f().setComponent(axis, size[axis])
            val shown = Vector2f(0.05f + 0.1f * axis, 0.15f) to Vector2f(0.6f, 0.55f + 0.1f * axis)
            listOf(Triple(Vector3f(low).add(across), u, v), Triple(low, v, u)).map { (o, a, b) ->
                face(turn.transform(Vector3f(o)), turn.transform(Vector3f(a)), turn.transform(Vector3f(b)), shown.first, shown.second)
            }
        }
    }

    private fun solidAngle(face: EmitterFace, from: Vector3f): Double {
        fun toCorner(s: Float, t: Float) = Vector3d(
            Vector3f(face.origin).fma(s, face.e1).fma(t, face.e2).sub(from),
        ).normalize()

        fun triangle(a: Vector3d, b: Vector3d, c: Vector3d) =
            2 * atan2(a.dot(b.cross(c, Vector3d())), 1 + a.dot(b) + b.dot(c) + c.dot(a))

        if (face.lone) return maxOf(0.0, -triangle(toCorner(0f, 0f), toCorner(1f, 0f), toCorner(0f, 1f)))
        val corners = listOf(toCorner(0f, 0f), toCorner(1f, 0f), toCorner(1f, 1f), toCorner(0f, 1f))
        return maxOf(0.0, -triangle(corners[0], corners[1], corners[2]) - triangle(corners[0], corners[2], corners[3]))
    }

    private fun viewpoints(): List<Vector3f> {
        val random = Random(7)
        return generateSequence { Vector3f(random.nextFloat() * 6f - 2.5f, random.nextFloat() * 6f - 2.5f, random.nextFloat() * 6f - 2.5f) }
            .filter { it.distance(0.5f, 0.5f, 0.5f) > 1.8f }.take(VIEWPOINTS).toList()
    }

    private fun look(ctx: VulkanContext, lamps: List<List<EmitterFace>>): List<List<View>> {
        val sink = SceneLightSink()
        sink.putMoving(
            SectionEmitters(lamps.mapIndexed { i, faces -> surfaceLight(LightOwner(LightOwner.Kind.ENTITY, i.toLong()), BlockPos.ZERO, faces) }),
        )
        val ids = sink.arenas.last().sections[0L].lightIds
        val from = viewpoints()
        val bytes = lamps.size * VIEWPOINTS * VIEWPOINT_WORDS * 4L
        val storage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
        TextureTable(ctx, PathTraceLayout.PRESENT_BINDINGS.size, 128, 16).use { textures ->
            textures.resize(16, 0)
            PathTraceLayout.createDescriptorSet(ctx, textures.layout) { textures.set }.use { set ->
                val prepare = set.createCompute("assets/lumina/shaders/nee_at_prepare.spv")
                val sample = set.createCompute("light_sampling_test.spv")
                val lights = NeeAtLights(ctx)
                val other = DeviceBuffer.createDeviceLocal(ctx.vkDevice, 256L, storage, false)
                val report = DeviceBuffer.createHostVisible(ctx.vkDevice, bytes, storage, preferCached = true)
                val usage = VK_IMAGE_USAGE_STORAGE_BIT or VK_IMAGE_USAGE_SAMPLED_BIT or VK_IMAGE_USAGE_TRANSFER_DST_BIT
                val (layered, white) = listOf(true, false).map {
                    GpuImage.create2D(ctx.vkDevice, TEXTURE_SIZE, TEXTURE_SIZE, VK_FORMAT_R16G16B16A16_SFLOAT, usage, arrayView = it)
                }
                val sizes = tlasSizes(ctx.vkDevice, 0, VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
                val tlasBuffer = DeviceBuffer.createDeviceLocal(
                    ctx.vkDevice, maxOf(256L, sizes.structure), storage or VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, true,
                )
                val tlas = AccelerationStructure.create(ctx.vkDevice, tlasBuffer, VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR, tlasBuffer.size())
                try {
                    val values = report.mapped().asFloatBuffer()
                    lamps.indices.forEach { lamp ->
                        from.forEachIndexed { i, p ->
                            val o = (lamp * VIEWPOINTS + i) * VIEWPOINT_WORDS
                            values.put(o, p.x).put(o + 1, p.y).put(o + 2, p.z).put(o + 3, Float.fromBits(ids[lamp]))
                        }
                    }
                    textures.writeImage(LAMP_TEXTURE, white.view)
                    val cmd = ctx.allocateRecordingCommandBuffer()
                    for (image in listOf(layered, white)) {
                        cmd.transitionToGeneral(VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, image.image)
                        cmd.clearColorImage(image.image, 1f)
                    }
                    val written = VK_ACCESS_SHADER_READ_BIT or VK_ACCESS_SHADER_WRITE_BIT
                    cmd.memoryBarrier(VK_PIPELINE_STAGE_TRANSFER_BIT, ctx.shaderStages, VK_ACCESS_TRANSFER_WRITE_BIT, written)
                    val packedSize = BindlessTextureRegistry.packSize(TEXTURE_SIZE, TEXTURE_SIZE)
                    val catalog = lights.prepare(cmd, sink, packedSize, { packedSize }, IntArray(0), sunOn = false, moonOn = false, skyChanged = false)
                    MemoryStack.stackPush().use { set.writeSettings(it.calloc(PathTraceDescriptorSet.SETTINGS_SIZE).putFloat(EXPOSURE_OFFSET, 1f)) }
                    val binding = ImageBinding(layered.view, layered.image, VK_FORMAT_R16G16B16A16_SFLOAT)
                    val flat = ImageBinding(white.view, white.image, VK_FORMAT_R16G16B16A16_SFLOAT)
                    set.updateFrameBindings(
                        flat, tlas.handle(), other.handle(), listOf(binding, binding, flat),
                        PathTraceLayout.STORAGE_BINDINGS.associateWith {
                            StorageBufferBinding(
                                when (it) {
                                    PathTraceLayout.NEE_AT_STORAGE_BINDING -> catalog
                                    REPORT_BINDING -> report.handle()
                                    else -> other.handle()
                                },
                            )
                        },
                        PathTraceLayout.STORAGE_IMAGE_BINDINGS.associateWith { binding },
                    )
                    for ((phase, groups) in listOf(PHASE_BAKE to lights.tableCount, PHASE_FLUX to 1)) {
                        set.dispatchGroups(cmd, prepare, groups, 1, phase, phase)
                        cmd.memoryBarrier(ctx.shaderStages, ctx.shaderStages, written, written)
                    }
                    set.dispatchGroups(cmd, sample, lamps.size * VIEWPOINTS, 1)
                    cmd.memoryBarrier(ctx.shaderStages, VK_PIPELINE_STAGE_HOST_BIT, VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT)
                    ctx.enqueueOnEngineEncoder(cmd)
                    ctx.waitForDeviceIdle()
                    return lamps.indices.map { lamp ->
                        from.mapIndexed { i, p ->
                            val o = (lamp * VIEWPOINTS + i) * VIEWPOINT_WORDS
                            View(p, values.get(o + 4), values.get(o + 5), values.get(o + 6), values.get(o + 7), values.get(o + 8))
                        }
                    }
                } finally {
                    tlas.close(); tlasBuffer.close(); layered.close(); white.close(); report.close(); other.close()
                    lights.close(); sample.close(); prepare.close()
                }
            }
        }
    }

    private companion object {
        const val VIEWPOINTS = 64
        const val VIEWPOINT_WORDS = 12
        const val REPORT_BINDING = 28
        const val EXPOSURE_OFFSET = 172
        const val LAMP_TEXTURE = 1
        const val TEXTURE_SIZE = 32
        const val PHASE_BAKE = 0
        const val PHASE_FLUX = 1
        const val PHASE_WEIGHT_SUMS = 2
        const val PHASE_GROUP_OFFSETS = 3
        const val PHASE_WEIGHT_OFFSETS = 4
        const val PHASE_ENV = 5
        const val PHASE_SECTION_WEIGHTS = 6
        const val PHASE_ENV_TOTAL = 7
        const val EDGE_ROUNDING = 1f / 256
    }
}
