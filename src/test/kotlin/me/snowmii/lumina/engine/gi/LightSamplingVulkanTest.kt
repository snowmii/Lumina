package me.snowmii.lumina.engine.gi

import com.mojang.blaze3d.buffers.Std140Builder
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import me.snowmii.lumina.gi.PathTraceDescriptorSet
import me.snowmii.lumina.gi.StorageBufferBinding
import me.snowmii.lumina.vk.commands.ResizableImage
import me.snowmii.lumina.vk.pipeline.ComputePipeline
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.textures.BindlessTextureRegistry
import me.snowmii.lumina.engine.accel.RasterInputs
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.accel.AccelerationStructure
import me.snowmii.lumina.vk.accel.tlasSizes
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.memory.VulkanMemory
import me.snowmii.lumina.vk.withTestGpu
import net.minecraft.core.SectionPos
import org.joml.Matrix4f
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.KHRAccelerationStructure
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkCommandBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LightSamplingVulkanTest {
    private data class MockLight(val id: Int, val bx: Int, val by: Int, val bz: Int, val flux: Float)

    private fun pcgHash(seed: Int): Int {
        val state = seed.toUInt() * 747796405u + 2891336453u
        val word = ((state shr ((state shr 28).toInt() + 4)) xor state) * 277803737u
        return ((word shr 22) xor word).toInt()
    }

    private fun buildNeeBuffer(
        context: VulkanContext,
        cleanup: ArrayDeque<() -> Unit>,
        lights: List<MockLight>,
    ): Triple<DeviceBuffer, Int, Int> {
        val device = context.vkDevice
        val staticLights = lights.filter { it.id >= FIRST_STATIC_LIGHT }
        val maxStaticOffset = (staticLights.maxOfOrNull { it.id - FIRST_STATIC_LIGHT + 1 } ?: 0).coerceAtLeast(1)
        val lightCount = lights.size
        val groups = neeAtGroups(lightCount).coerceAtLeast(1)

        val grouped = Long2ObjectOpenHashMap<ArrayList<MockLight>>()
        for (l in lights) {
            val secKey = SectionPos.asLong(l.bx shr 4, l.by shr 4, l.bz shr 4)
            grouped.computeIfAbsent(secKey) { ArrayList() }.add(l)
        }
        val sectionCount = grouped.size
        val sectionWords = IntArray(sectionCount * 4)
        val sectionLights = IntArray(lightCount)
        val halo = Long2LongOpenHashMap()
        var secIdx = 0
        var lightOffset = 0
        val secIter = grouped.long2ObjectEntrySet().fastIterator()
        while (secIter.hasNext()) {
            val entry = secIter.next()
            val key = entry.longKey
            val list = entry.value
            sectionWords[secIdx * 4] = lightOffset
            sectionWords[secIdx * 4 + 1] = list.size
            for (l in list) sectionLights[lightOffset++] = l.id

            val sx = SectionPos.x(key)
            val sy = SectionPos.y(key)
            val sz = SectionPos.z(key)
            val selfPrev = halo.get(key)
            halo.put(key, (selfPrev and 0xFFFF_FFFFL) or ((secIdx + 1).toLong() shl 32))
            for (oy in -1..1) {
                val dyBit = (1 - oy) * 9
                for (oz in -1..1) {
                    val dzBit = dyBit + (1 - oz) * 3
                    for (ox in -1..1) {
                        val bit = 1L shl (dzBit + (1 - ox))
                        val obsKey = SectionPos.asLong(sx + ox, sy + oy, sz + oz)
                        halo.put(obsKey, halo.get(obsKey) or bit)
                    }
                }
            }
            secIdx++
        }
        val hashSize = VulkanMemory.nextPowerOfTwo(maxOf(64L, halo.size.toLong() * 2L)).toInt()
        val hashMask = hashSize - 1
        val hashWords = IntArray(hashSize * 4)
        val haloIter = halo.long2LongEntrySet().fastIterator()
        while (haloIter.hasNext()) {
            val entry = haloIter.next()
            val key = entry.longKey
            val packed = entry.longValue
            val sx = SectionPos.x(key)
            val sy = SectionPos.y(key)
            val sz = SectionPos.z(key)
            val keyLo = ((sx and 0x3FFFFF) shl 10) or ((sy and 0x1FF) shl 1) or 1
            val keyHi = ((sz and 0x3FFFFF) shl 3) or ((sy ushr 9) and 0x7)
            var slot = pcgHash(keyLo xor pcgHash(keyHi)) and hashMask
            while (hashWords[slot * 4] != 0) slot = (slot + 1) and hashMask
            hashWords[slot * 4] = keyLo
            hashWords[slot * 4 + 1] = keyHi
            hashWords[slot * 4 + 2] = packed.toInt()
            hashWords[slot * 4 + 3] = (packed ushr 32).toInt()
        }

        val skyWords = 10 + 256 * 2 + 1
        val sizes = intArrayOf(
            maxStaticOffset * GPU_LIGHT_WORDS,
            GPU_LIGHT_WORDS,
            16,
            16,
            16,
            lightCount.coerceAtLeast(1),
            1,
            lightCount.coerceAtLeast(1),
            groups,
            skyWords,
            1,
            hashSize * 4,
            sectionCount.coerceAtLeast(1) * 4,
            lightCount.coerceAtLeast(1),
            lightCount.coerceAtLeast(1),
        )
        val offsets = IntArray(sizes.size)
        var cursor = 24
        for (i in sizes.indices) {
            cursor = (cursor + 3) and -4
            offsets[i] = cursor
            cursor += sizes[i]
        }

        val words = IntArray(cursor)
        for (i in offsets.indices) words[i] = offsets[i]
        words[15] = lightCount
        words[18] = FIRST_STATIC_LIGHT + maxStaticOffset
        words[19] = sectionCount
        words[20] = hashMask

        for (i in lights.indices) {
            val l = lights[i]
            val base = offsets[0] + (l.id - FIRST_STATIC_LIGHT) * GPU_LIGHT_WORDS
            words[base] = l.bx
            words[base + 1] = l.by
            words[base + 2] = l.bz
            words[base + 3] = 0
            words[base + 4] = 1 shl 16
            words[base + 5] = l.flux.toRawBits()
            words[base + 6] = l.flux.toDouble().pow(0.8).toFloat().toRawBits()
            words[offsets[5] + i] = l.id
        }
        hashWords.copyInto(words, offsets[11])
        sectionWords.copyInto(words, offsets[12])
        sectionLights.copyInto(words, offsets[13])

        val bytes = words.size * 4L
        val buffer = DeviceBuffer.createDeviceLocal(
            device, bytes,
            VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK_BUFFER_USAGE_TRANSFER_DST_BIT, false,
        ).also { cleanup.addFirst { it.close() } }
        val staging = DeviceBuffer.createHostVisible(device, bytes, VK_BUFFER_USAGE_TRANSFER_SRC_BIT)
            .also { cleanup.addFirst { it.close() } }
        val host = MemoryUtil.memAlloc(words.size * 4).order(ByteOrder.nativeOrder())
        try {
            for (w in words) host.putInt(w)
            host.flip()
            staging.write(host)
        } finally {
            MemoryUtil.memFree(host)
        }
        val cmd = context.allocateRecordingCommandBuffer()
        MemoryStack.stackPush().use { stack ->
            vkCmdCopyBuffer(cmd, staging.handle(), buffer.handle(), VkBufferCopy.calloc(1, stack).size(bytes))
        }
        cmd.memoryBarrier(
            VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT or VK_ACCESS_SHADER_WRITE_BIT,
        )
        context.enqueueOnEngineEncoder(cmd)
        return Triple(buffer, sectionCount, offsets[0])
    }

    private fun runTestHarness(
        lights: List<MockLight>,
        cacheTolerance: Float = 0.10f,
        globalDiscoveryFloor: Float = 0.10f,
        body: (
            context: VulkanContext,
            neeBuffer: DeviceBuffer,
            staticOffsetWords: Int,
            worldGrid: WorldGrid,
            ioBuffer: DeviceBuffer,
            ioStaging: DeviceBuffer,
            testPipe: ComputePipeline,
            resolvePipe: ComputePipeline,
            barrier: (VkCommandBuffer) -> Unit,
            writeIo: (IntArray) -> Unit,
            readIo: () -> IntArray,
            runTest: (Int) -> Unit,
            runResolve: (Int) -> Unit,
        ) -> Unit,
    ) = withTestGpu { gpu ->
        val context = gpu.context
        val cleanup = gpu.cleanup
        val device = context.vkDevice
        val inputs = RasterInputs(context, cleanup).also { it.initialize() }
        val textures = BindlessTextureRegistry(
            context,
            PathTraceLayout.DESCRIPTOR_COUNT - PathTraceLayout.OMITTED_BINDINGS.size,
            TriangleRecord.FEATURE_TEXTURE_CAPACITY,
            TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX,
        ).also { tex ->
            cleanup.addFirst { tex.close() }
            tex.setBlockAtlas(inputs.diffuse, RasterInputs.SIZE, RasterInputs.SIZE)
        }
        val outputUsage = VK_IMAGE_USAGE_STORAGE_BIT or VK_IMAGE_USAGE_SAMPLED_BIT or VK_IMAGE_USAGE_TRANSFER_SRC_BIT
        val access = VK_ACCESS_SHADER_READ_BIT or VK_ACCESS_SHADER_WRITE_BIT
        val output = ResizableImage(
            context, VK_FORMAT_R16G16B16A16_SFLOAT, outputUsage,
            dstStage = context.shaderStages, dstAccess = access,
        ).also { out -> cleanup.addFirst { out.close() } }
        val guideOutputs = PathTraceLayout.GUIDE_FORMATS.mapValues { (_, format) ->
            ResizableImage(context, format, outputUsage, dstStage = context.shaderStages, dstAccess = access)
        }.also { guides -> cleanup.addFirst { guides.values.forEach { it.close() } } }
        val skyCache = DeviceBuffer.createDeviceLocal(
            device, PathTraceLayout.SKY_CACHE_BYTES,
            VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK_BUFFER_USAGE_TRANSFER_DST_BIT, false,
        ).also { cleanup.addFirst { it.close() } }
        val unused = DeviceBuffer.createDeviceLocal(
            device, 64L, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK_BUFFER_USAGE_TRANSFER_DST_BIT, false,
        ).also { cleanup.addFirst { it.close() } }
        val tlasSizes = tlasSizes(device, 0, KHRAccelerationStructure.VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
        val tlasStorage = DeviceBuffer.createDeviceLocal(
            device, tlasSizes.structure.coerceAtLeast(256L),
            KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, deviceAddress = true,
        ).also { cleanup.addFirst { it.close() } }
        val tlas = AccelerationStructure.create(
            device, tlasStorage, KHRAccelerationStructure.VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR,
        ).also { cleanup.addFirst { it.close() } }
        val worldGrid = WorldGrid(context).also { cleanup.addFirst { it.close() } }
        val (neeBuffer, sectionCount, staticOffsetWords) = buildNeeBuffer(context, cleanup, lights)

        val ioWords = 64
        val ioBytes = ioWords * 4L
        val ioBuffer = DeviceBuffer.createDeviceLocal(
            device, ioBytes,
            VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK_BUFFER_USAGE_TRANSFER_DST_BIT or VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
            false,
        ).also { cleanup.addFirst { it.close() } }
        val ioStaging = DeviceBuffer.createHostVisible(
            device, ioBytes, VK_BUFFER_USAGE_TRANSFER_SRC_BIT or VK_BUFFER_USAGE_TRANSFER_DST_BIT, preferCached = true,
        ).also { cleanup.addFirst { it.close() } }

        val descriptors = PathTraceLayout.createDescriptorSet(context, textures.layout) { textures.set }
            .also { cleanup.addFirst { it.close() } }
        val testPipe = descriptors.createCompute("light_sampling_test.spv")
            .also { cleanup.addFirst { it.close() } }
        val skyPipe = descriptors.createCompute("assets/lumina/shaders/sky_cache_build.spv")
            .also { cleanup.addFirst { it.close() } }
        val neePrepare = descriptors.createCompute("assets/lumina/shaders/nee_at_prepare.spv")
            .also { cleanup.addFirst { it.close() } }
        val resolvePipe = descriptors.createCompute("assets/lumina/shaders/world_grid_resolve.spv")
            .also { cleanup.addFirst { it.close() } }

        val projection = Matrix4f().perspective((PI / 2.0).toFloat(), 1f, 0.05f, 256f, true)
        val invProj = Matrix4f(projection).invert()
        val settingsBuf = MemoryUtil.memAlloc(PathTraceDescriptorSet.SETTINGS_SIZE)
        try {
            Std140Builder.intoBuffer(settingsBuf)
                .putVec4(256f, 4f, 3f, 1.5f)
                .putMat4f(Matrix4f())
                .putMat4f(projection)
                .putIVec4(0, 0, 0, 64)
                .putVec4(8f, 4f, 8f, 1f)
                .putIVec4(1, 1, 0, -1)
                .putVec4(0f, 0f, 0f, 0f)
                .putVec4(0.4f, 0.9f, 0.1f, 1f)
                .putVec4(1f, 0f, 0.01f, 0.02f)
                .putMat4f(Matrix4f())
                .putIVec4(1, 0, 1, 1)
                .putMat4f(invProj)
                .putVec4(cacheTolerance, 1f / RasterInputs.SIZE, 1f / RasterInputs.SIZE, 0f)
                .putIVec4(RasterInputs.SIZE, RasterInputs.SIZE, 32, 1)
                .putVec4(RasterInputs.SIZE.toFloat(), RasterInputs.SIZE.toFloat(), 0f, globalDiscoveryFloor)
                .get()
            descriptors.writeSettings(settingsBuf)
        } finally {
            MemoryUtil.memFree(settingsBuf)
        }

        val barrier: (VkCommandBuffer) -> Unit = { cmd ->
            cmd.memoryBarrier(
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_ACCESS_SHADER_READ_BIT or VK_ACCESS_SHADER_WRITE_BIT,
                VK_ACCESS_SHADER_READ_BIT or VK_ACCESS_SHADER_WRITE_BIT,
            )
        }

        val initCmd = context.allocateRecordingCommandBuffer()
        output.ensure(initCmd, 64, 64)
        val outImg = checkNotNull(output.binding)
        val guides = guideOutputs.mapValues { (_, g) ->
            g.ensure(initCmd, 64, 64)
            checkNotNull(g.binding)
        }
        worldGrid.prepare(initCmd)
        val bindFrame: () -> Unit = {
            descriptors.updateFrameBindings(
                outImg,
                tlas = tlas.handle(),
                geometryTable = unused.handle(),
                extraTextures = listOf(inputs.diffuse, inputs.diffuse, inputs.diffuse),
                extraStorageBuffers = mapOf(
                    PathTraceLayout.ACCUMULATION_BINDING to StorageBufferBinding(unused.handle()),
                    PathTraceLayout.SKY_CACHE_BINDING to StorageBufferBinding(skyCache.handle()),
                    PathTraceLayout.WORLD_GRID_BINDING to StorageBufferBinding(worldGrid.handle()),
                    PathTraceLayout.NEE_AT_STORAGE_BINDING to StorageBufferBinding(neeBuffer.handle()),
                    PathTraceLayout.PROXY_REQUEST_BINDING to StorageBufferBinding(unused.handle()),
                    PathTraceLayout.PRIMARY_HIT_BINDING to StorageBufferBinding(ioBuffer.handle()),
                    PathTraceLayout.STEP_TIMING_BINDING to StorageBufferBinding(unused.handle()),
                ),
                extraStorageImages = guides,
            )
        }
        bindFrame()
        descriptors.dispatchGroups(initCmd, skyPipe, PathTraceLayout.SKY_CACHE_GROUPS_X, PathTraceLayout.SKY_CACHE_GROUPS_Y)
        barrier(initCmd)
        val lightGroups = neeAtGroups(lights.size)
        descriptors.dispatchGroups(initCmd, neePrepare, 1, 1, phase = 5, spec = 5)
        barrier(initCmd)
        descriptors.dispatchGroups(initCmd, neePrepare, lightGroups, 1, phase = 2, spec = 2)
        barrier(initCmd)
        descriptors.dispatchGroups(initCmd, neePrepare, 1, 1, phase = 3, spec = 3)
        barrier(initCmd)
        descriptors.dispatchGroups(initCmd, neePrepare, lightGroups, 1, phase = 4, spec = 4)
        barrier(initCmd)
        if (sectionCount > 0) {
            descriptors.dispatchGroups(initCmd, neePrepare, sectionCount, 1, phase = 6, spec = 6)
            barrier(initCmd)
        }
        context.enqueueOnEngineEncoder(initCmd)

        val writeIo: (IntArray) -> Unit = { data ->
            val host = MemoryUtil.memAlloc(ioWords * 4).order(ByteOrder.nativeOrder())
            try {
                for (i in 0 until ioWords) host.putInt(if (i < data.size) data[i] else 0)
                host.flip()
                ioStaging.write(host)
            } finally {
                MemoryUtil.memFree(host)
            }
            val cmd = context.allocateRecordingCommandBuffer()
            MemoryStack.stackPush().use { stack ->
                vkCmdCopyBuffer(cmd, ioStaging.handle(), ioBuffer.handle(), VkBufferCopy.calloc(1, stack).size(ioBytes))
            }
            cmd.memoryBarrier(
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT or VK_ACCESS_SHADER_WRITE_BIT,
            )
            context.enqueueOnEngineEncoder(cmd)
        }

        val readIo: () -> IntArray = {
            val cmd = context.allocateRecordingCommandBuffer()
            cmd.memoryBarrier(
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT,
            )
            MemoryStack.stackPush().use { stack ->
                vkCmdCopyBuffer(cmd, ioBuffer.handle(), ioStaging.handle(), VkBufferCopy.calloc(1, stack).size(ioBytes))
            }
            cmd.memoryBarrier(
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT,
            )
            context.enqueueOnEngineEncoder(cmd)
            vkDeviceWaitIdle(device)
            val out = IntArray(ioWords)
            val host = MemoryUtil.memAlloc(ioWords * 4).order(ByteOrder.nativeOrder())
            try {
                ioStaging.read(host)
                for (i in 0 until ioWords) out[i] = host.getInt()
            } finally {
                MemoryUtil.memFree(host)
            }
            out
        }

        val runTest: (Int) -> Unit = { mode ->
            bindFrame()
            val cmd = context.allocateRecordingCommandBuffer()
            descriptors.dispatchGroups(cmd, testPipe, 1, 1, phase = mode)
            barrier(cmd)
            context.enqueueOnEngineEncoder(cmd)
        }

        val runResolve: (Int) -> Unit = { phaseSpec ->
            bindFrame()
            val cmd = context.allocateRecordingCommandBuffer()
            descriptors.dispatchGroups(cmd, resolvePipe, WorldGrid.BUCKETS / WorldGrid.RESOLVE_GROUP_SIZE, 1, phase = worldGrid.frame, spec = 0)
            barrier(cmd)
            descriptors.dispatchGroups(cmd, resolvePipe, WorldGrid.CELLS / WorldGrid.RESOLVE_GROUP_SIZE, 1, phase = worldGrid.frame, spec = phaseSpec)
            barrier(cmd)
            context.enqueueOnEngineEncoder(cmd)
        }

        body(context, neeBuffer, staticOffsetWords, worldGrid, ioBuffer, ioStaging, testPipe, resolvePipe, barrier, writeIo, readIo, runTest, runResolve)
    }

    @Test
    fun coarseSectionHashMatchesExplorePdfAndPrioritizesLocalLights() {
        val lightA = FIRST_STATIC_LIGHT
        val lightB = FIRST_STATIC_LIGHT + 1
        val distantFirst = FIRST_STATIC_LIGHT + 2
        val lights = buildList {
            add(MockLight(lightA, 4, 2, 4, 10f))
            add(MockLight(lightB, 20, 2, 4, 20f))
            for (i in 0 until 20) add(MockLight(distantFirst + i, 160 + (i % 4), 2, 160 + (i / 4), 15f))
        }

        runTestHarness(lights) { _, _, _, _, _, _, _, _, _, writeIo, readIo, runTest, _ ->
            val samples = 65536
            writeIo(intArrayOf(
                8f.toRawBits(), 2f.toRawBits(), 8f.toRawBits(),
                -1, samples, lightA, lightB, distantFirst, 0xFF,
            ))
            runTest(0)
            val near = readIo()

            val maxErrNear = Float.fromBits(near[16])
            assertTrue(maxErrNear < 1e-5f, "PDF mismatch near local lights: $maxErrNear")
            assertEquals(2, near[17], "Expected 2 non-empty sections in 3x3x3 around (0,0,0)")

            val empA = near[18].toFloat() / samples
            val empB = near[19].toFloat() / samples
            val empC = near[20].toFloat() / samples
            val empCel = near[21].toFloat() / samples
            val pdfA = Float.fromBits(near[22])
            val pdfB = Float.fromBits(near[23])
            val pdfC = Float.fromBits(near[24])
            val pdfCel = Float.fromBits(near[25])

            assertTrue(abs(empA - pdfA) < 0.01f, "Local own-section freq $empA != pdf $pdfA")
            assertTrue(abs(empB - pdfB) < 0.01f, "Local neighbor-section freq $empB != pdf $pdfB")
            assertTrue(abs(empC - pdfC) < 0.005f, "Distant global freq $empC != pdf $pdfC")
            assertTrue(abs(empCel - pdfCel) < 0.01f, "Celestial freq $empCel != pdf $pdfCel")
            assertTrue(empA + empB > 0.40f, "Expected local pool to dominate block share when blockLight=15, got ${empA + empB}")

            writeIo(intArrayOf(
                8f.toRawBits(), 2f.toRawBits(), 8f.toRawBits(),
                -1, samples, lightA, lightB, distantFirst, 0 or (14 shl 4),
            ))
            runTest(0)
            val cave = readIo()
            assertTrue(Float.fromBits(cave[16]) < 1e-5f, "PDF mismatch in cave light split")
            val empCelCave = cave[21].toFloat() / samples
            val pdfCelCave = Float.fromBits(cave[25])
            assertTrue(abs(empCelCave - pdfCelCave) < 0.01f, "Cave celestial freq $empCelCave != pdf $pdfCelCave")
            assertTrue(abs(pdfCelCave - 1f / 16f) < 1e-4f, "Expected 1/16 celestial in cave, got $pdfCelCave")

            writeIo(intArrayOf(
                8f.toRawBits(), 2f.toRawBits(), 8f.toRawBits(),
                -1, samples, lightA, lightB, distantFirst, 15 or (0 shl 4),
            ))
            runTest(0)
            val outdoor = readIo()
            assertTrue(Float.fromBits(outdoor[16]) < 1e-5f, "PDF mismatch in outdoor light split")
            val empCelOutdoor = outdoor[21].toFloat() / samples
            val pdfCelOutdoor = Float.fromBits(outdoor[25])
            assertTrue(abs(empCelOutdoor - pdfCelOutdoor) < 0.01f, "Outdoor celestial freq $empCelOutdoor != pdf $pdfCelOutdoor")
            assertTrue(abs(pdfCelOutdoor - 16f / 17f) < 1e-4f, "Expected 16/17 celestial outdoors, got $pdfCelOutdoor")

            writeIo(intArrayOf(
                808f.toRawBits(), 2f.toRawBits(), 808f.toRawBits(),
                -1, samples, lightA, lightB, distantFirst, 0xFF,
            ))
            runTest(0)
            val far = readIo()

            val maxErrFar = Float.fromBits(far[16])
            assertTrue(maxErrFar < 1e-5f, "PDF mismatch far from lights: $maxErrFar")
            assertEquals(0, far[17], "Expected 0 local sections at (50,0,50)")
            val empCelFar = far[21].toFloat() / samples
            assertTrue(abs(empCelFar - 0.5f) < 0.01f, "Expected 50/50 celestial/global split when no local lights, got $empCelFar")
        }
    }

    @Test
    fun cellListDownweightsFailedRaysAndStaysDecoupledFromIrradiance() {
        val lightA = FIRST_STATIC_LIGHT
        val lightB = FIRST_STATIC_LIGHT + 1
        val lights = listOf(
            MockLight(lightA, 4, 2, 4, 10f),
            MockLight(lightB, 10, 2, 4, 2f),
        )

        runTestHarness(lights) { context, neeBuffer, staticOffsetWords, worldGrid, _, _, _, _, _, writeIo, readIo, runTest, runResolve ->
            fun readCell(cell: Int): Pair<FloatArray, Boolean> {
                writeIo(intArrayOf(cell, lightA, lightB))
                runTest(4)
                val raw = readIo()
                return FloatArray(8) { Float.fromBits(raw[16 + it]) } to (raw[24] != 0)
            }

            writeIo(intArrayOf(lightA, 10f.toRawBits(), lightB, 2f.toRawBits(), 1))
            runTest(1)
            val cell = readIo()[16]
            assertTrue(cell >= 0, "Expected allocated cell")

            runResolve(2)
            val (afterDiscover, discoverWarm) = readCell(cell)
            assertEquals(10f, afterDiscover[2], 1e-3f, "Light A weight should equal observed brightness 10")
            assertEquals(2f, afterDiscover[3], 1e-3f, "Light B weight should equal observed brightness 2")
            assertTrue(abs(afterDiscover[0] / afterDiscover[1] - 5f) < 0.05f, "Prob ratio should be ~5:1, got ${afterDiscover[0]} / ${afterDiscover[1]}")
            assertEquals(1f, afterDiscover[5], 1e-3f, "listN should be 1")
            assertTrue(afterDiscover[4] > 0.09f, "listShare should ramp immediately to ~0.10, got ${afterDiscover[4]}")
            assertEquals(0f, afterDiscover[7], 1e-5f, "Irradiance cache should still be cold")
            assertTrue(!discoverWarm, "Irradiance cache must not be warm at 0 samples")

            writeIo(intArrayOf(cell, lightA, 9, 90f.toRawBits()))
            runTest(2)
            writeIo(intArrayOf(cell, lightB, 9, 18f.toRawBits()))
            runTest(2)
            writeIo(intArrayOf(lightA, 0, lightB, 0, 20))
            runTest(1)
            runResolve(2)

            writeIo(intArrayOf(cell, lightA, 20, 0f.toRawBits()))
            runTest(2)
            writeIo(intArrayOf(lightA, 0, lightB, 0, 20))
            runTest(1)
            runResolve(2)
            val (afterFail1, _) = readCell(cell)
            assertTrue(afterFail1[2] < 3.5f && afterFail1[2] > 3.1f, "20 failed rays should knock A from 10 to ~3.33, got ${afterFail1[2]}")
            assertEquals(2f, afterFail1[3], 1e-3f, "Untested Light B must stay untouched at 2.0")

            writeIo(intArrayOf(cell, lightA, 20, 0f.toRawBits()))
            runTest(2)
            writeIo(intArrayOf(lightA, 0, lightB, 0, 20))
            runTest(1)
            runResolve(2)
            val (afterFail2, _) = readCell(cell)
            assertTrue(afterFail2[2] < afterFail2[3], "After 40 failed rays A (${afterFail2[2]}) should rank below B (${afterFail2[3]})")
            assertEquals(2f, afterFail2[3], 1e-3f, "Untested Light B must still stay untouched at 2.0")

            writeIo(intArrayOf(cell, 4, 5f.toRawBits()))
            runTest(3)
            runResolve(2)
            val (earlyIrr, earlyWarm) = readCell(cell)
            assertEquals(5f, earlyIrr[6], 0.05f, "Early irradiance should fold immediately on frame 1")
            assertEquals(4f, earlyIrr[7], 0.05f, "Early irradiance sample count should be 4")
            assertTrue(!earlyWarm, "4 samples must stay cold below irrWarmMin=10")

            writeIo(intArrayOf(cell, 30, 5f.toRawBits()))
            runTest(3)
            runResolve(2)
            val (warmIrr, isWarm) = readCell(cell)
            assertEquals(5f, warmIrr[6], 0.05f, "Expected warm irradiance ~5.0")
            assertTrue(isWarm, "Cell must be warm once samples reach irrWarmMin")
            assertTrue(warmIrr[7] in 21.5f..22.5f, "History should cap at cacheZeroRun (~21.85), got ${warmIrr[7]}")

            val killCmd = context.allocateRecordingCommandBuffer()
            val lightBFluxByteOffset = (staticOffsetWords + 1 * GPU_LIGHT_WORDS + 5).toLong() * 4L
            org.lwjgl.vulkan.VK10.vkCmdFillBuffer(killCmd, neeBuffer.handle(), lightBFluxByteOffset, 4L, 0)
            killCmd.memoryBarrier(
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT,
            )
            context.enqueueOnEngineEncoder(killCmd)
            runResolve(3)
            val (afterKill, _) = readCell(cell)
            assertEquals(0f, afterKill[1], 1e-6f, "Dead Light B should be removed from cellLightRead")
            assertEquals(5f, afterKill[6], 0.05f, "Removing a dead light must NOT wipe irradiance cache")

            val weightABefore = afterKill[2]
            val shareBefore = afterKill[4]
            writeIo(intArrayOf(cell, 4, 0.1f.toRawBits()))
            runTest(3)
            runResolve(2)
            val (afterSmallStep, smallStepWarm) = readCell(cell)
            assertTrue(afterSmallStep[6] in 4.0f..4.45f, "4 dark samples must fold immediately without stalling, got ${afterSmallStep[6]}")
            assertTrue(smallStepWarm, "Smooth adaptation must stay warm instead of wiping to cold")
            assertEquals(weightABefore, afterSmallStep[2], 1e-4f, "Irradiance update must NOT touch light list weights")
            assertEquals(shareBefore, afterSmallStep[4], 1e-4f, "Irradiance update must NOT touch listShare")

            repeat(12) {
                writeIo(intArrayOf(cell, 8, 0.1f.toRawBits()))
                runTest(3)
                runResolve(2)
            }
            val (afterGlide, glideWarm) = readCell(cell)
            assertTrue(afterGlide[6] < 0.25f, "Irradiance should smoothly glide to ~0.1, got ${afterGlide[6]}")
            assertTrue(glideWarm, "Irradiance must remain warm throughout smooth transition")
            assertEquals(weightABefore, afterGlide[2], 1e-4f, "Irradiance glide must NOT touch light list weights")
            assertEquals(shareBefore, afterGlide[4], 1e-4f, "Irradiance glide must NOT touch listShare")

            repeat(25) { step ->
                val sampleVal = if (step % 2 == 0) 1f else 9f
                writeIo(intArrayOf(cell, 4, sampleVal.toRawBits()))
                runTest(3)
                runResolve(2)
            }
            val (noisyIrr, _) = readCell(cell)
            assertTrue(noisyIrr[7] > 40f, "Noisy cell should grow history past minCap (21.85) for stability, got N=${noisyIrr[7]}")

            val nBeforeFirefly = noisyIrr[7]
            val meanBeforeFirefly = noisyIrr[6]
            writeIo(intArrayOf(cell, 1, 200f.toRawBits()))
            runTest(3)
            runResolve(2)
            val (afterFirefly, _) = readCell(cell)
            assertTrue(afterFirefly[7] >= nBeforeFirefly, "Single firefly must NOT contract deep history (${afterFirefly[7]} < $nBeforeFirefly)")
            assertTrue(
                afterFirefly[6] - meanBeforeFirefly < 5f,
                "Deep history must absorb single firefly (${afterFirefly[6]} vs $meanBeforeFirefly)",
            )

            repeat(24) {
                writeIo(intArrayOf(cell, 4, 0.1f.toRawBits()))
                runTest(3)
                runResolve(2)
            }
            val (afterNoisyShift, noisyShiftWarm) = readCell(cell)
            assertTrue(afterNoisyShift[7] < nBeforeFirefly * 0.5f, "Sustained shift must contract history cap (got N=${afterNoisyShift[7]} vs $nBeforeFirefly)")
            assertTrue(afterNoisyShift[6] < 1.0f, "Sustained shift must glide noisy cell down, got ${afterNoisyShift[6]}")
            assertTrue(noisyShiftWarm, "Cell must stay warm during Welch contraction")
        }
    }

    @Test
    fun cacheToleranceAndGlobalDiscoveryFloorActIndependently() {
        val lightA = FIRST_STATIC_LIGHT
        val lights = listOf(MockLight(lightA, 4, 2, 4, 10f))
        runTestHarness(lights, cacheTolerance = 0.25f, globalDiscoveryFloor = 0.20f) { _, _, _, _, _, _, _, _, _, writeIo, readIo, runTest, runResolve ->
            fun readCell(cell: Int): Pair<FloatArray, Boolean> {
                writeIo(intArrayOf(cell, lightA, lightA))
                runTest(4)
                val raw = readIo()
                return FloatArray(8) { Float.fromBits(raw[16 + it]) } to (raw[24] != 0)
            }

            writeIo(intArrayOf(lightA, 10f.toRawBits(), lightA, 0, 50))
            runTest(1)
            val cell = readIo()[16]
            runResolve(2)
            val (afterList, _) = readCell(cell)
            assertEquals(0.80f, afterList[4], 1e-3f, "listShare must cap at 1 - globalDiscoveryFloor (0.80)")

            writeIo(intArrayOf(cell, 4, 5f.toRawBits()))
            runTest(3)
            runResolve(2)
            val (afterIrr, warm) = readCell(cell)
            assertTrue(warm, "cacheTolerance=0.25 must warm irradiance at ceil(1/0.25)=4 samples")
            assertEquals(4f, afterIrr[7], 0.05f)
            assertEquals(0.80f, afterIrr[4], 1e-3f, "listShare must stay governed by globalDiscoveryFloor")
        }
    }
}
