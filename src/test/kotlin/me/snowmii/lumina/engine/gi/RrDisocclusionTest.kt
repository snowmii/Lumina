package me.snowmii.lumina.engine.gi

import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.Skylight
import me.snowmii.vklib.api.DeviceBuffer
import me.snowmii.vklib.api.ImageBinding
import me.snowmii.vklib.api.VulkanContext
import org.joml.Matrix4f
import org.joml.Vector3f
import org.joml.Vector4f
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VkBufferImageCopy
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkMemoryBarrier
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RrDisocclusionTest {
    @Test
    fun boundedScalarDepthAndRgba8Storage() {
        assertEquals(16_588_800L, RrDisocclusion.storageBytes(1920, 1080))
        assertEquals(66_355_200L, RrDisocclusion.storageBytes(3840, 2160))
        assertEquals(RrDisocclusion.MAX_BYTES, RrDisocclusion.storageBytes(4096, 2048))
        assertNull(RrDisocclusion.storageBytes(4096, 2049))
        assertNull(RrDisocclusion.storageBytes(Int.MAX_VALUE, Int.MAX_VALUE))
        assertNull(RrDisocclusion.storageBytes(0, 64))
    }

    @Test
    fun renderedTransformIncludesBothJittersAndCameraMotion() {
        val projection = Matrix4f().setPerspective(1.2f, 1.5f, 0.1f, 100f, true)
        val prior = rrFrame(1, projection = Matrix4f(projection).m20(0.001f).m21(-0.002f))
        val current = prior.copy(frameIndex = 2, projection = Matrix4f(projection).m20(-0.003f).m21(0.004f),
            viewToWorld = Matrix4f().rotateY(0.08f).rotateX(-0.03f), cameraOffset = Vector3f(0.15f, 0.1f, -0.2f))
        val oldCamera = RrDisocclusion.Camera(prior)
        val newCamera = RrDisocclusion.Camera(current)
        val point = Vector4f(0.2f, -0.1f, -3f, 1f)
        val currentClip = current.projection.transform(Vector4f(point))
        val world = current.viewToWorld.transform(Vector4f(point))
            .add(Vector4f(current.cameraOffset, 0f))
        val expected = prior.projection.transform(world)
        val actual = RrDisocclusion.currentToPrevious(oldCamera, newCamera).transform(currentClip)
        for (i in 0..3) assertEquals(expected.get(i), actual.get(i), 1e-5f)
        val stationary = current.copy(viewToWorld = Matrix4f(), cameraOffset = Vector3f())
        val rendered = RrDisocclusion.currentToPrevious(oldCamera, RrDisocclusion.Camera(stationary))
            .transform(stationary.projection.transform(Vector4f(point)))
        val previousClip = prior.projection.transform(Vector4f(point))
        for (i in 0..3) assertEquals(previousClip.get(i), rendered.get(i), 1e-5f)
        assertTrue(kotlin.math.abs(previousClip.x - stationary.projection.transform(Vector4f(point)).x) > 0.001f)
        // Snapshot owns matrices; renderer mutation cannot change previous history.
        prior.projection.zero()
        assertTrue(oldCamera.projection.m00() != 0f)
    }

    @Test
    fun largeAnchorChangePreservesAbsoluteCameraDifference() {
        val old = rrFrame(1).copy(currentSectionX = 1_800_000, cameraOffset = Vector3f(15.75f, 0f, 0f))
        val shifted = old.copy(frameIndex = 2, currentSectionX = 1_800_001,
            cameraOffset = Vector3f(-0.125f, 0f, 0f), anchorVersion = 9)
        val transform = RrDisocclusion.currentToPrevious(RrDisocclusion.Camera(old), RrDisocclusion.Camera(shifted))
        assertEquals(0.125f, transform.m30(), 0f)
    }
}

private val unusedView = object : GpuTextureView {
    override fun isClosed() = false
    override fun texture(): GpuTexture = error("Not consumed by RR mask producer")
    override fun baseMipLevel() = 0
    override fun mipLevels() = 1
    override fun getWidth(level: Int) = 64
    override fun getHeight(level: Int) = 64
    override fun close() {}
}

private fun rrFrame(index: Int, width: Int = 64, height: Int = 64,
    projection: Matrix4f = Matrix4f()) = GiverTakerFrame(
    unusedView, unusedView, unusedView, unusedView, unusedView, unusedView, unusedView,
    unusedView, unusedView, unusedView, unusedView, unusedView, width, height, Matrix4f(), projection,
    0, 0, 0, Vector3f(), Vector3f(), Vector3f(), Skylight.NO_SKYLIGHT, index, 1,
    specularReprojection = Matrix4f())

/** Runs inside the existing opt-in validation fixture, using actual production record + shader. */
internal object RrDisocclusionVulkanChecks {
    fun run(context: VulkanContext, depth: ImageBinding, diffuse: ImageBinding, optical: ImageBinding,
        initialize: (Int) -> Unit, discard: (VkCommandBuffer) -> Unit,
        withPendingTokens: (() -> Unit) -> Unit) {
        val device = context.requireVkDevice()
        val producer = RrDisocclusion(context)
        val readback = DeviceBuffer.create(device, context.requireVkPhysicalDevice(), 64L * 64 * 4,
            VK_BUFFER_USAGE_TRANSFER_DST_BIT, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, false)
        fun barrier(command: VkCommandBuffer, srcStage: Int, dstStage: Int, src: Int, dst: Int) {
            MemoryStack.stackPush().use { stack ->
                val b = VkMemoryBarrier.calloc(1, stack)
                b[0].sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER).srcAccessMask(src).dstAccessMask(dst)
                vkCmdPipelineBarrier(command, srcStage, dstStage, 0, b, null, null)
            }
        }
        fun mask(frame: GiverTakerFrame): ByteArray {
            val command = context.allocateRecordingCommandBuffer()
            val image = checkNotNull(producer.record(command, frame, depth, diffuse, optical,
                frame.frameIndex % me.snowmii.lumina.engine.HardwareRayPipeline.SETTINGS_RING))
            val token = context.enqueueOnEngineEncoder(command)
            producer.submitted(token)
            MemoryStack.stackPush().use { stack ->
                val copyCommand = context.allocateRecordingCommandBuffer()
                barrier(copyCommand, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT)
                val copy = VkBufferImageCopy.calloc(1, stack)
                copy[0].imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1)
                copy[0].imageExtent().set(frame.width, frame.height, 1)
                vkCmdCopyImageToBuffer(copyCommand, image.image, VK_IMAGE_LAYOUT_GENERAL, readback.handle(), copy)
                barrier(copyCommand, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                    VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT)
                context.enqueueOnEngineEncoder(copyCommand)
            }
            val host = MemoryUtil.memAlloc(frame.width * frame.height * 4)
            try {
                readback.read(device, host)
                return ByteArray(host.remaining()).also { host.get(it) }
            } finally { MemoryUtil.memFree(host) }
        }
        fun expect(data: ByteArray, x: Int, y: Int, reject: Boolean, width: Int = 64) {
            assertEquals(if (reject) 255 else 0, data[(y * width + x) * 4].toInt() and 255, "mask($x,$y)")
            for (channel in 1..3) assertEquals(0, data[(y * width + x) * 4 + channel].toInt())
        }
        fun field(name: String): Any? = RrDisocclusion::class.java.getDeclaredField(name)
            .apply { isAccessible = true }.get(producer)
        fun retainedDepth(): DeviceBuffer {
            val storage = checkNotNull(field("storage"))
            return storage.javaClass.getDeclaredField("depth").apply { isAccessible = true }.get(storage) as DeviceBuffer
        }
        fun poison(values: FloatArray) {
            val staging = DeviceBuffer.create(device, context.requireVkPhysicalDevice(), values.size * 4L,
                VK_BUFFER_USAGE_TRANSFER_SRC_BIT, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, false)
            val host = MemoryUtil.memAlloc(values.size * 4).order(ByteOrder.nativeOrder())
            try {
                values.forEach { host.putFloat(it) }; host.flip(); staging.write(device, host)
                MemoryStack.stackPush().use { stack ->
                    val command = context.allocateRecordingCommandBuffer()
                    barrier(command, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                        VK_ACCESS_MEMORY_READ_BIT or VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_TRANSFER_WRITE_BIT)
                    val copy = org.lwjgl.vulkan.VkBufferCopy.calloc(1, stack)
                    copy[0].size(values.size * 4L)
                    vkCmdCopyBuffer(command, staging.handle(), retainedDepth().handle(), copy)
                    barrier(command, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                        VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_MEMORY_READ_BIT)
                    context.enqueueOnEngineEncoder(command)
                }
            } finally { MemoryUtil.memFree(host); staging.destroy(device) }
        }
        try {
            val disabledCold = context.allocateRecordingCommandBuffer()
            assertNull(producer.record(disabledCold, rrFrame(0).copy(specularReprojection = null), depth, diffuse, optical, 0))
            assertNull(field("storage")); assertNull(field("pipeline"))
            discard(disabledCold)
            initialize(0)
            val cold = mask(rrFrame(1))
            assertTrue(cold.all { it == 0.toByte() })
            initialize(1)
            val opened = mask(rrFrame(2))
            for (y in 0 until 64) for (x in 0 until 64) expect(opened, x, y, x in 16..31 && y in 16..31)
            val unchanged = mask(rrFrame(3))
            assertTrue(unchanged.all { it == 0.toByte() })
            // Stationary rendered jitter: previous and current depth remain jittered, unlike specular motion.
            initialize(0); producer.invalidate()
            mask(rrFrame(4, projection = Matrix4f().translation(0.2f / 64f, -0.2f / 64f, 0f)))
            val jitter = mask(rrFrame(5, projection = Matrix4f().translation(-0.2f / 64f, 0.2f / 64f, 0f)))
            assertTrue(jitter.all { it == 0.toByte() })
            producer.invalidate(); mask(rrFrame(4))
            val rotated = mask(rrFrame(5).copy(viewToWorld = Matrix4f().rotateZ(0.08f)))
            for (y in 8..55) for (x in 8..55) expect(rotated, x, y, false)
            producer.invalidate()
            val anchored = rrFrame(4).copy(currentSectionX = 1_800_000, cameraOffset = Vector3f(15.75f, 0f, 0f))
            mask(anchored)
            assertTrue(mask(anchored.copy(frameIndex = 5, currentSectionX = 1_800_001,
                cameraOffset = Vector3f(-0.25f, 0f, 0f), anchorVersion = 8)).all { it == 0.toByte() })
            // Phase split must finish cross-pixel reads before overwriting prev[x+1].
            initialize(4); producer.invalidate(); mask(rrFrame(6))
            initialize(5)
            val moved = mask(rrFrame(7).copy(cameraOffset = Vector3f(2f / 64, 0f, 0f)))
            for (y in 0 until 64) for (x in 0 until 63) expect(moved, x, y, false)
            for (y in 0 until 64) expect(moved, 63, y, true)
            // No scalar NaN/Inf/sentinel/out-of-range value may provide a history match.
            initialize(0); producer.invalidate(); mask(rrFrame(8))
            poison(FloatArray(4096) { when (it % 4) { 0 -> Float.NaN; 1 -> Float.POSITIVE_INFINITY; 2 -> -1f; else -> 2f } })
            val poisoned = mask(rrFrame(9))
            for (y in 0 until 64) for (x in 0 until 64) expect(poisoned, x, y, true)
            assertTrue(mask(rrFrame(10)).all { it == 0.toByte() })
            initialize(6)
            expect(mask(rrFrame(11)), 20, 20, true) // Invalid current depth cannot retain history.
            initialize(0)
            expect(mask(rrFrame(12)), 20, 20, true) // Invalid stored current depth becomes -1, not NaN history.
            assertTrue(mask(rrFrame(13)).all { it == 0.toByte() })
            producer.invalidate(); mask(rrFrame(10))
            val outside = mask(rrFrame(11).copy(cameraOffset = Vector3f(3f, 0f, 0f)))
            for (y in 0 until 64) for (x in 0 until 64) expect(outside, x, y, true)
            val behind = mask(rrFrame(12).copy(projection = Matrix4f().m33(-1f)))
            for (y in 0 until 64) for (x in 0 until 64) expect(behind, x, y, true)
            producer.invalidate(); initialize(0); mask(rrFrame(13))
            initialize(2)
            val virtual = mask(rrFrame(14))
            for (y in 16..31) for (x in 16..31) expect(virtual, x, y, false)
            initialize(0)
            expect(mask(rrFrame(15)), 20, 20, true) // Ineligible previous receiver stores -1.
            initialize(3)
            expect(mask(rrFrame(16)), 20, 20, false) // Fallback sky excluded.
            initialize(0)
            expect(mask(rrFrame(17)), 20, 20, true)
            // Gap, explicit reset, resize, disabled RR and abandonment produce cold zero; no global discard.
            initialize(1)
            assertTrue(mask(rrFrame(19)).all { it == 0.toByte() })
            initialize(0)
            assertTrue(mask(rrFrame(20).copy(rrHistoryReset = true)).all { it == 0.toByte() })
            assertTrue(mask(rrFrame(21, 32, 32)).all { it == 0.toByte() })
            assertTrue(mask(rrFrame(22)).all { it == 0.toByte() })
            val previous = field("previous")
            val abandoned = context.allocateRecordingCommandBuffer()
            producer.record(abandoned, rrFrame(23), depth, diffuse, optical, 0)
            assertSame(previous, field("previous")) // record is not submit.
            discard(abandoned)
            initialize(1)
            assertTrue(mask(rrFrame(24)).all { it == 0.toByte() })
            val retained = field("storage")
            val rejected = context.allocateRecordingCommandBuffer()
            assertNull(producer.record(rejected, rrFrame(25, 4096, 4096), depth, diffuse, optical, 0))
            assertSame(retained, field("storage")) // Failed admission preserves prior allocation.
            discard(rejected)
            assertTrue(mask(rrFrame(26)).all { it == 0.toByte() })
            val disabled = context.allocateRecordingCommandBuffer()
            assertNull(producer.record(disabled, rrFrame(27).copy(specularReprojection = null), depth, diffuse, optical, 0))
            discard(disabled)
            initialize(0)
            assertTrue(mask(rrFrame(28)).all { it == 0.toByte() })
            // Resize and close while engine completion callbacks remain pending, including mask consumers.
            val oldDepth = retainedDepth()
            var replacementDepth: DeviceBuffer? = null
            withPendingTokens {
                fun recordAndConsume(frame: GiverTakerFrame) {
                    val command = context.allocateRecordingCommandBuffer()
                    val binding = checkNotNull(producer.record(command, frame, depth, diffuse, optical,
                        frame.frameIndex % me.snowmii.lumina.engine.HardwareRayPipeline.SETTINGS_RING))
                    val produced = context.enqueueOnEngineEncoder(command)
                    producer.submitted(produced)
                    val consumer = context.allocateRecordingCommandBuffer()
                    MemoryStack.stackPush().use { stack ->
                        barrier(consumer, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                            VK_ACCESS_MEMORY_READ_BIT or VK_ACCESS_MEMORY_WRITE_BIT,
                            VK_ACCESS_TRANSFER_READ_BIT or VK_ACCESS_TRANSFER_WRITE_BIT)
                        val copy = VkBufferImageCopy.calloc(1, stack)
                        copy[0].imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1)
                        copy[0].imageExtent().set(frame.width, frame.height, 1)
                        vkCmdCopyImageToBuffer(consumer, binding.image, VK_IMAGE_LAYOUT_GENERAL, readback.handle(), copy)
                        barrier(consumer, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                            VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_MEMORY_READ_BIT or VK_ACCESS_MEMORY_WRITE_BIT)
                    }
                    val consumed = context.enqueueOnEngineEncoder(consumer)
                    assertTrue(consumed.value() > produced.value())
                    assertTrue(!context.isComplete(consumed))
                }
                recordAndConsume(rrFrame(29))
                recordAndConsume(rrFrame(30, 32, 32))
                assertTrue(oldDepth.handle() != 0L) // Replacement cannot retire through only producer token.
                replacementDepth = retainedDepth()
                producer.close()
                assertTrue(checkNotNull(replacementDepth).handle() != 0L)
            }
            assertEquals(0L, oldDepth.handle())
            assertEquals(0L, checkNotNull(replacementDepth).handle())
            println("GPU M0A disocclusion: cold=0, closed 0.5 -> background 0.1=1 immediately, unchanged=0; neighboring pixels=0; jitter/rotation/anchor/camera/poison/virtual/gap/reset/resize/failed-submit checked; resize/close retained through consumer completion")
        } finally { producer.close(); readback.destroy(device) }
    }
}
