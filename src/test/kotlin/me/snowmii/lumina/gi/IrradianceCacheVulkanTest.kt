package me.snowmii.lumina.gi

import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.accel.AccelerationStructure
import me.snowmii.lumina.vk.accel.tlasSizes
import me.snowmii.lumina.vk.commands.GpuImage
import me.snowmii.lumina.vk.commands.ImageBinding
import me.snowmii.lumina.vk.commands.copyBuffer
import me.snowmii.lumina.vk.commands.memoryBarrier
import me.snowmii.lumina.vk.commands.transitionToGeneral
import me.snowmii.lumina.vk.memory.DeviceBuffer
import me.snowmii.lumina.vk.pipeline.ComputePipeline
import me.snowmii.lumina.vk.pipeline.TextureTable
import me.snowmii.lumina.vk.withTestGpu
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRAccelerationStructure.*
import org.lwjgl.vulkan.VK10.*
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class IrradianceCacheVulkanTest {
    @Test
    fun patchesThatLearnFromEachOtherKeepTheTrueBrightness() = withTestGpu { gpu ->
        val links = run(gpu.context, Step(TEACH_CHAIN, 1500), tolerance = 0.02f).chunked(PATCHES).map { link -> link.map { it.light }.average() }
        links.forEachIndexed { link, brightness -> assertEquals(1.0, brightness, 0.1, "link $link of $links") }
    }

    @Test
    fun lightNobodyTeachesIsForgottenEvenIfThePatchLivesOnForItsLampList() = withTestGpu { gpu ->
        val patches = run(gpu.context, Step(TEACH_BRIGHT, 100), Step(READ, 60))
        assertTrue(patches.all { it.exists && it.light == 0f })
    }

    @Test
    fun splittingGivesEverySmallerPatchTheLightAtOnce() = withTestGpu { gpu ->
        val patches = run(gpu.context, Step(TEACH_BRIGHT, 200, FAR), Step(READ, 1, NEAR))
        assertTrue(patches.all { it.known })
        assertEquals(1.0, patches.map { it.light }.average(), 0.05)
    }

    @Test
    fun steppingBackKeepsTheLightOfTheSmallerPatches() = withTestGpu { gpu ->
        val patches = run(gpu.context, Step(TEACH_STRIPES, 200, NEAR), Step(READ, 1, FAR))
        assertTrue(patches.all { it.known && (it.light == 0f || it.light in 1.9f..2.1f) }, "${patches.map { it.light }.distinct().take(8)}")
        assertEquals(1.0, patches.map { it.light }.average(), 0.05)
    }

    @Test
    fun aPatchThatChangesSizeKeepsWhatItLearned() = withTestGpu { gpu ->
        fun spread(vararg steps: Step) = run(gpu.context, *steps).map { it.light - 1.0 }.map { it * it }.average().let(::sqrt)

        val fromNothing = spread(Step(TEACH_BRIGHT, 1, NEAR))
        for ((from, to) in listOf(FAR to NEAR, NEAR to FAR)) {
            val continued = spread(Step(TEACH_BRIGHT, 200, from), Step(TEACH_BRIGHT, 2, to))
            assertTrue(continued < fromNothing / 2, "$from to $to: $continued, from nothing $fromNothing")
        }
    }

    @Test
    fun readingLightAtAnotherSizeDoesNotMakeItYounger() = withTestGpu { gpu ->
        for ((from, to) in listOf(FAR to NEAR, NEAR to FAR)) {
            val still = run(gpu.context, Step(TEACH_BRIGHT, 100, from), Step(READ, 10, from), Step(READ, 1, to))
            assertTrue(still.all { it.known }, "lost before its time, $from to $to")
            val expired = run(gpu.context, Step(TEACH_BRIGHT, 100, from), Step(READ, 10, from), Step(READ, 2, to))
            assertTrue(expired.all { it.light == 0f }, "outlived its time, $from to $to")
        }
    }

    @Test
    fun aPatchLitForLongNoticesADimmedLightAsFastAsANewOne() = withTestGpu { gpu ->
        fun afterDimming(framesLit: Int) =
            run(gpu.context, Step(TEACH_BRIGHT, framesLit), Step(TEACH_DIM, 16)).map { it.light }.average()

        val (new, old) = listOf(10, 1000).map(::afterDimming)
        assertEquals(new, old, 0.02)
        assertEquals(0.1, old, 0.02)
    }

    @Test
    fun aPatchReachedOnceAFrameStaysReadyWhateverTheTolerance() = withTestGpu { gpu ->
        for (tolerance in listOf(0.05f, 0.25f, 0.5f)) {
            val ready = run(gpu.context, Step(TEACH_BY_CHANCE, 1500), tolerance = tolerance, trainingInterval = 8).count { it.known }
            assertTrue(ready > PATCHES * LINKS / 2, "$ready of ${PATCHES * LINKS} at tolerance $tolerance")
        }
    }

    @Test
    fun aStrongLampThatBlinksIsNotForgottenForFaintOnes() = withTestGpu { gpu ->
        val blink = listOf(Step(LEARN_LAMPS, 40), Step(STRONG_LAMP_OUT, 1), Step(LEARN_LAMPS, 40), Step(LIGHT_LAMPS, 1))
        assertEquals(0, run(gpu.context, Step(LIGHT_LAMPS, 1), *blink.toTypedArray(), read = READ_STRONG).count { it.light == 0f })
    }

    @Test
    fun aDarkLampIsRememberedWhenThePatchChangesSize() = withTestGpu { gpu ->
        for ((from, to) in listOf(FAR to NEAR, NEAR to FAR)) {
            val patches = run(
                gpu.context, Step(LIGHT_LAMPS, 1, from), Step(LEARN_LAMPS, 40, from), Step(STRONG_LAMP_OUT, 1, from),
                Step(LEARN_LAMPS, 4, to), Step(LIGHT_LAMPS, 1, to), read = READ_STRONG,
            )
            assertEquals(0, patches.count { it.light == 0f }, "$from to $to")
        }
    }

    @Test
    fun aLampThatStaysDarkMakesRoomForLitOnes() = withTestGpu { gpu ->
        val patches = run(
            gpu.context, Step(LIGHT_LAMPS, 1), Step(LEARN_LAMPS, 40), Step(STRONG_LAMP_OUT, 1), Step(LEARN_LAMPS, 5000), read = READ_FAINT,
        )
        assertTrue(patches.all { it.light == 16f }, "${patches.groupingBy { it.light }.eachCount()}")
    }

    @Test
    fun findingAnotherLampDoesNotMakeAPatchDoubtItsList() = withTestGpu { gpu ->
        val settled = arrayOf(Step(LIGHT_LAMPS, 1), Step(SEE_ONE_LAMP, 200))
        val before = run(gpu.context, *settled, read = READ_SHARE).minOf { it.light }
        val after = run(gpu.context, *settled, Step(FIND_ANOTHER, 1), Step(SEE_ONE_LAMP, 1), read = READ_SHARE).minOf { it.light }
        assertEquals(before, after, 0.01f)
    }

    @Test
    fun aFullListThatTurnsALampAwayTrustsItselfLess() = withTestGpu { gpu ->
        val settled = arrayOf(Step(LIGHT_LAMPS, 1), Step(SEE_FULL_LIST, 200))
        val before = run(gpu.context, *settled, read = READ_SHARE).minOf { it.light }
        val after = run(gpu.context, *settled, Step(FIND_ANOTHER, 40), read = READ_SHARE).maxOf { it.light }
        assertTrue(after < before - 0.1f, "$before before, $after after")
    }

    @Test
    fun aPatchKeepsSearchingUntilItHasLookedAround() = withTestGpu { gpu ->
        val shares = listOf(1, 10, 200).map { frames ->
            run(gpu.context, Step(LIGHT_LAMPS, 1), Step(SEE_ONE_LAMP, frames), read = READ_SHARE).map { it.light }.average()
        }
        assertTrue(shares[0] in 0.4..0.7 && shares[0] < shares[1] && shares[1] < shares[2], "$shares")
        assertEquals(0.9, shares[2], 0.01)
    }

    @Test
    fun aLampSeenByBothTheOldAndTheNewPatchIsListedOnce() = withTestGpu { gpu ->
        val patches = run(gpu.context, Step(LIGHT_LAMPS, 1), Step(SEE_LAMP_IN_HALF, 40, NEAR), Step(SEE_ONE_LAMP, 1, FAR), read = READ_SHARE)
        assertTrue(patches.all { it.known }, "${patches.count { !it.known }} patches list the lamp twice")
    }

    @Test
    fun aPatchKeepsItsLampListWhileOutOfView() = withTestGpu { gpu ->
        val settled = run(gpu.context, Step(LIGHT_LAMPS, 1), Step(SEE_ONE_LAMP, 200), read = READ_SHARE).minOf { it.light }
        val returned = run(gpu.context, Step(LIGHT_LAMPS, 1), Step(SEE_ONE_LAMP, 200), Step(IDLE, 60), read = READ_SHARE)
        assertTrue(returned.all { it.exists && it.known })
        assertEquals(settled, returned.minOf { it.light }, 0.01f)
    }

    @Test
    fun aReturningPatchWithoutLightAdoptsLightFromAnotherSize() = withTestGpu { gpu ->
        val light = run(
            gpu.context, Step(LIGHT_LAMPS, 1, NEAR), Step(SEE_ONE_LAMP, 40, NEAR),
            Step(TEACH_BRIGHT, 60, FAR), Step(READ, 1, NEAR), read = READ,
        )
        assertTrue(light.all { it.exists && it.known })
        assertEquals(1.0, light.map { it.light }.average(), 0.05)
        val share = run(
            gpu.context, Step(LIGHT_LAMPS, 1, NEAR), Step(SEE_ONE_LAMP, 40, NEAR),
            Step(TEACH_BRIGHT, 60, FAR), Step(READ, 1, NEAR), read = READ_SHARE,
        )
        assertTrue(share.all { it.exists && it.known && it.light > 0.7f })
    }

    private class Step(val mode: Int, val frames: Int, val eyeHeight: Float = NEAR)
    private class Patch(val light: Float, val known: Boolean, val exists: Boolean)

    private fun settings(stack: MemoryStack, eyeHeight: Float, tolerance: Float, trainingInterval: Int) =
        stack.calloc(PathTraceDescriptorSet.SETTINGS_SIZE).apply {
            for (axis in 0..<3) putFloat(VIEW_TO_WORLD_OFFSET + axis * 20, 1f)
            for (axis in 0..<2) putFloat(PROJECTION_OFFSET + axis * 20, 2f / PIXEL_SPREAD)
            putFloat(CAMERA_OFFSET, 8f).putFloat(CAMERA_OFFSET + 4, eyeHeight).putFloat(CAMERA_OFFSET + 8, 8f)
            putInt(LIST_ENABLED_OFFSET, 1).putFloat(DISCOVERY_FLOOR_OFFSET, 0.1f)
            putInt(TRAINING_MASK_OFFSET, trainingInterval - 1)
            putFloat(CACHE_TOLERANCE_OFFSET, tolerance)
        }

    private fun run(
        ctx: VulkanContext, vararg steps: Step, tolerance: Float = 0.1f, trainingInterval: Int = 1, read: Int = READ,
    ): List<Patch> {
        val storage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
        val reportBytes = PATCHES * LINKS * 3 * 4L
        TextureTable(ctx, PathTraceLayout.PRESENT_BINDINGS.size, 128, 16).use { textures ->
            textures.resize(16, 0)
            PathTraceLayout.createDescriptorSet(ctx, textures.layout) { textures.set }.use { set ->
                val stage = set.createCompute("irradiance_cache_test.spv")
                val resolve = set.createCompute("assets/lumina/shaders/world_grid_resolve.spv")
                val update = set.createCompute("assets/lumina/shaders/irradiance_cache_update.spv")
                val table = SurfaceCells.lightLists(ctx)
                val light = SurfaceCells.irradiance(ctx)
                val lamps = DeviceBuffer.createDeviceLocal(ctx.vkDevice, LAMP_BYTES, storage, false)
                val report = DeviceBuffer.createDeviceLocal(ctx.vkDevice, reportBytes, storage or VK_BUFFER_USAGE_TRANSFER_SRC_BIT, false)
                val readback = DeviceBuffer.createHostVisible(ctx.vkDevice, reportBytes, VK_BUFFER_USAGE_TRANSFER_DST_BIT, preferCached = true)
                val (image, output) = listOf(true, false).map {
                    GpuImage.create2D(
                        ctx.vkDevice, 1, 1, VK_FORMAT_R16G16B16A16_SFLOAT,
                        VK_IMAGE_USAGE_STORAGE_BIT or VK_IMAGE_USAGE_SAMPLED_BIT, arrayView = it,
                    )
                }
                val sizes = tlasSizes(ctx.vkDevice, 0, VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
                val tlasBuffer = DeviceBuffer.createDeviceLocal(
                    ctx.vkDevice, maxOf(256L, sizes.structure), storage or VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, true,
                )
                val tlas = AccelerationStructure.create(ctx.vkDevice, tlasBuffer, VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR, tlasBuffer.size())
                try {
                    val binding = ImageBinding(image.view, image.image, VK_FORMAT_R16G16B16A16_SFLOAT)
                    set.updateFrameBindings(
                        ImageBinding(output.view, output.image, VK_FORMAT_R16G16B16A16_SFLOAT), tlas.handle(), report.handle(), List(PathTraceLayout.TEXTURE_SLOT_COUNT) { binding },
                        PathTraceLayout.STORAGE_BINDINGS.associateWith {
                            StorageBufferBinding(
                                when (it) {
                                    PathTraceLayout.WORLD_GRID_BINDING -> table.handle
                                    PathTraceLayout.IRRADIANCE_CACHE_BINDING -> light.handle
                                    PathTraceLayout.NEE_AT_STORAGE_BINDING -> lamps.handle()
                                    else -> report.handle()
                                },
                            )
                        },
                        PathTraceLayout.STORAGE_IMAGE_BINDINGS.associateWith { binding },
                    )
                    val cmd = ctx.allocateRecordingCommandBuffer()
                    cmd.transitionToGeneral(VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT, image.image)
                    cmd.transitionToGeneral(VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT, output.image)
                    fun dispatch(pipeline: ComputePipeline, x: Int, y: Int, push: Int, phase: Int = 0) {
                        val access = VK_ACCESS_SHADER_READ_BIT or VK_ACCESS_SHADER_WRITE_BIT
                        set.dispatchGroups(cmd, pipeline, x, y, push, phase)
                        cmd.memoryBarrier(
                            ctx.shaderStages, ctx.shaderStages or VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
                            access, access or VK_ACCESS_INDIRECT_COMMAND_READ_BIT,
                        )
                    }
                    fun resolveLists(gather: Int, count: Int) {
                        table.emptyDirtyQueue(cmd)
                        dispatch(resolve, count / SurfaceCells.GROUP_SIZE, 1, table.frame, gather)
                        set.dispatchIndirect(cmd, resolve, table.handle, SurfaceCells.DIRTY_DISPATCH_OFFSET, table.frame, PHASE_MERGE)
                        cmd.memoryBarrier(ctx.shaderStages, ctx.shaderStages, VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT or VK_ACCESS_SHADER_WRITE_BIT)
                    }
                    for (step in steps) {
                        MemoryStack.stackPush().use { set.writeSettings(settings(it, step.eyeHeight, tolerance, trainingInterval)) }
                        repeat(step.frames) {
                            table.prepare(cmd); light.prepare(cmd)
                            dispatch(stage, PATCHES / SurfaceCells.GROUP_SIZE, LINKS, (step.mode shl MODE_SHIFT) or table.frame)
                            if (step.mode == LIGHT_LAMPS || step.mode == STRONG_LAMP_OUT) resolveLists(PHASE_CHECK, SurfaceCells.BUCKETS)
                            resolveLists(PHASE_BUCKETS, SurfaceCells.BUCKETS)
                            dispatch(update, SurfaceCells.BUCKETS / SurfaceCells.GROUP_SIZE, 1, table.frame)
                        }
                    }
                    set.dispatchGroups(cmd, stage, PATCHES / SurfaceCells.GROUP_SIZE, LINKS, read shl MODE_SHIFT)
                    cmd.memoryBarrier(ctx.shaderStages, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT)
                    cmd.copyBuffer(report.handle(), readback.handle(), reportBytes)
                    ctx.enqueueOnEngineEncoder(cmd)
                    ctx.waitForDeviceIdle()
                    val values = readback.mapped().asFloatBuffer()
                    return List(PATCHES * LINKS) { Patch(values.get(it * 3), values.get(it * 3 + 1) == 1f, values.get(it * 3 + 2) == 1f) }
                } finally {
                    tlas.close(); tlasBuffer.close(); image.close(); output.close(); readback.close(); report.close(); lamps.close(); light.close(); table.close()
                    update.close(); resolve.close(); stage.close()
                }
            }
        }
    }

    private companion object {
        const val PATCHES = 1024
        const val LINKS = 5
        const val MODE_SHIFT = 24
        const val TEACH_CHAIN = 0
        const val READ = 1
        const val TEACH_BRIGHT = 2
        const val TEACH_DIM = 3
        const val TEACH_STRIPES = 4
        const val TEACH_BY_CHANCE = 5

        const val LIGHT_LAMPS = 6
        const val STRONG_LAMP_OUT = 7
        const val LEARN_LAMPS = 8
        const val READ_STRONG = 9
        const val READ_FAINT = 10
        const val SEE_ONE_LAMP = 11
        const val SEE_FULL_LIST = 12
        const val FIND_ANOTHER = 13
        const val READ_SHARE = 14
        const val SEE_LAMP_IN_HALF = 15
        const val IDLE = 16
        const val LAMP_BYTES = 4096L

        const val PHASE_BUCKETS = 0
        const val PHASE_MERGE = 1
        const val PHASE_CHECK = 2

        const val PIXEL_SPREAD = 0.05f / 32f
        const val NEAR = 5f
        const val FAR = 20f

        const val VIEW_TO_WORLD_OFFSET = 16
        const val PROJECTION_OFFSET = 80
        const val CAMERA_OFFSET = 160
        const val LIST_ENABLED_OFFSET = 304
        const val TRAINING_MASK_OFFSET = 308
        const val CACHE_TOLERANCE_OFFSET = 384
        const val DISCOVERY_FLOOR_OFFSET = 428
    }
}
