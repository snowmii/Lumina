package me.snowmii.lumina.engine.gi

import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.Skylight
import me.snowmii.lumina.vk.DeviceBuffer
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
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
        assertEquals(24_883_200L, RrDisocclusion.storageBytes(1920, 1080))
        assertEquals(44_236_800L, RrDisocclusion.storageBytes(2560, 1440))
        assertEquals(67_092_480L, RrDisocclusion.storageBytes(4096, 1365))
        assertNull(RrDisocclusion.storageBytes(4096, 1366))
        assertNull(RrDisocclusion.storageBytes(3840, 2160))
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
    /** Uploads physical raster inputs, then executes the production producer under synchronization validation. */
    fun runWithInputs(context: VulkanContext, discard: (VkCommandBuffer) -> Unit,
        withPendingTokens: (() -> Unit) -> Unit) {
        val cleanup = ArrayDeque<() -> Unit>()
        try {
            val inputs = RasterInputs(context, cleanup)
            run(context, inputs.images, inputs::initialize, discard, withPendingTokens)
        } finally { cleanup.forEach { it() } }
    }

    private fun input(context: VulkanContext, cleanup: ArrayDeque<() -> Unit>): ImageBinding =
        MemoryStack.stackPush().use { stack ->
            val device = context.requireVkDevice()
            val handle = stack.mallocLong(1)
            val info = org.lwjgl.vulkan.VkImageCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                .imageType(VK_IMAGE_TYPE_2D).format(VK_FORMAT_R32G32B32A32_SFLOAT).mipLevels(1).arrayLayers(1)
                .samples(VK_SAMPLE_COUNT_1_BIT).tiling(VK_IMAGE_TILING_OPTIMAL)
                .usage(VK_IMAGE_USAGE_SAMPLED_BIT or VK_IMAGE_USAGE_TRANSFER_DST_BIT)
            info.extent().set(64, 64, 1)
            assertEquals(VK_SUCCESS, vkCreateImage(device, info, null, handle))
            val image = handle[0]
            cleanup.addFirst { vkDestroyImage(device, image, null) }
            val requirements = org.lwjgl.vulkan.VkMemoryRequirements.calloc(stack)
            vkGetImageMemoryRequirements(device, image, requirements)
            val allocation = org.lwjgl.vulkan.VkMemoryAllocateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO).allocationSize(requirements.size())
                .memoryTypeIndex(me.snowmii.lumina.vk.VulkanMemory.findMemoryType(
                    context.requireVkPhysicalDevice(), requirements.memoryTypeBits(),
                    VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT))
            assertEquals(VK_SUCCESS, vkAllocateMemory(device, allocation, null, handle))
            val memory = handle[0]
            // Destroy the image before releasing the memory it is bound to.
            cleanup.removeFirst()
            cleanup.addFirst { vkDestroyImage(device, image, null); vkFreeMemory(device, memory, null) }
            assertEquals(VK_SUCCESS, vkBindImageMemory(device, image, memory, 0))
            val viewInfo = org.lwjgl.vulkan.VkImageViewCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO).image(image).viewType(VK_IMAGE_VIEW_TYPE_2D)
                .format(VK_FORMAT_R32G32B32A32_SFLOAT)
            viewInfo.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1)
            assertEquals(VK_SUCCESS, vkCreateImageView(device, viewInfo, null, handle))
            val view = handle[0]
            cleanup.addFirst { vkDestroyImageView(device, view, null) }
            ImageBinding(view, image, VK_FORMAT_R32G32B32A32_SFLOAT)
        }

    private class RasterInputs(private val context: VulkanContext, cleanup: ArrayDeque<() -> Unit>) {
        private val device = context.requireVkDevice()
        val images = List(4) { input(context, cleanup) }
        private val staging = DeviceBuffer.create(device, context.requireVkPhysicalDevice(), 64L * 64 * 16,
            VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, false)
            .also { buffer -> cleanup.addFirst { buffer.destroy(device) } }
        private val host = MemoryUtil.memAlloc(64 * 64 * 16).order(ByteOrder.nativeOrder())
            .also { buffer -> cleanup.addFirst { MemoryUtil.memFree(buffer) } }
        private val initialized = HashSet<Long>()

        fun initialize(mode: Int) {
            for ((channel, image) in images.withIndex()) {
                fill(mode, channel)
                staging.write(device, host)
                upload(image)
            }
        }

        private fun fill(mode: Int, channel: Int) {
            host.clear()
            for (y in 0 until 64) for (x in 0 until 64) {
                val square = x in 16..31 && y in 16..31
                when (channel) {
                    0 -> host.putFloat(depth(mode, x, square)).putFloat(0f).putFloat(0f).putFloat(0f)
                    1 -> host.putFloat(1f).putFloat(1f).putFloat(1f)
                        .putFloat(if ((mode == 2 && square) || mode == 3) 0f else 1f)
                    2 -> host.putFloat(0f).putFloat(0f).putFloat(0f).putFloat(0f)
                    else -> {
                        val normal = normal(mode, x, square)
                        host.putFloat(normal.x).putFloat(normal.y).putFloat(normal.z).putFloat(0f)
                    }
                }
            }
            host.flip()
        }

        private fun depth(mode: Int, x: Int, square: Boolean): Float = when (mode) {
            1 -> if (square) 0.1f else 0.5f
            4 -> 0.1f + x * 0.005f
            5 -> 0.1f + (x + 1) * 0.005f
            6 -> if (square) Float.NaN else 0.5f
            10 -> 0.99f
            11 -> 0.991f
            12 -> 0.1f + x * 0.01f
            13 -> 0.1f + (x - 0.5f) * 0.01f
            15 -> (0.5f + kotlin.math.sin(0.4f) * ((x + 0.5f) / 32f - 1f)) / kotlin.math.cos(0.4f)
            16 -> 0.009f
            17 -> 0.0091f
            else -> 0.5f
        }

        private fun normal(mode: Int, x: Int, square: Boolean): Vector3f = when {
            mode == 7 && square || mode == 8 && x >= 32 -> Vector3f(1f, 0f, 0f)
            mode == 9 -> Vector3f()
            mode == 12 || mode == 13 -> Vector3f(-0.32f, 0f, 1f).normalize()
            mode == 14 -> Vector3f(0f, 0f, -1f)
            mode == 15 -> Vector3f(-kotlin.math.sin(0.4f), 0f, kotlin.math.cos(0.4f))
            else -> Vector3f(0f, 0f, 1f)
        }

        private fun upload(image: ImageBinding) {
            MemoryStack.stackPush().use { stack ->
                val command = context.allocateRecordingCommandBuffer()
                val barrier = org.lwjgl.vulkan.VkImageMemoryBarrier.calloc(1, stack)
                barrier[0].sType(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER).image(image.image)
                    .oldLayout(if (initialized.add(image.image)) VK_IMAGE_LAYOUT_UNDEFINED
                        else VK_IMAGE_LAYOUT_GENERAL)
                    .newLayout(VK_IMAGE_LAYOUT_GENERAL)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .srcAccessMask(VK_ACCESS_MEMORY_READ_BIT or VK_ACCESS_MEMORY_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                barrier[0].subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1)
                vkCmdPipelineBarrier(command, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, 0, null, null, barrier)
                val copy = VkBufferImageCopy.calloc(1, stack)
                copy[0].imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1)
                copy[0].imageExtent().set(64, 64, 1)
                vkCmdCopyBufferToImage(command, staging.handle(), image.image, VK_IMAGE_LAYOUT_GENERAL, copy)
                barrier[0].oldLayout(VK_IMAGE_LAYOUT_GENERAL).srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT)
                vkCmdPipelineBarrier(command, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, null, null, barrier)
                context.enqueueOnEngineEncoder(command)
            }
        }
    }

    private fun run(context: VulkanContext, images: List<ImageBinding>,
        initialize: (Int) -> Unit, discard: (VkCommandBuffer) -> Unit,
        withPendingTokens: (() -> Unit) -> Unit) {
        val (depth, diffuse, optical, geometricNormal) = images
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
            val image = checkNotNull(producer.record(command, frame, depth, diffuse, optical, geometricNormal,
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
            val staging = DeviceBuffer.create(device, context.requireVkPhysicalDevice(), values.size * 8L,
                VK_BUFFER_USAGE_TRANSFER_SRC_BIT, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, false)
            val host = MemoryUtil.memAlloc(values.size * 8).order(ByteOrder.nativeOrder())
            try {
                values.forEach { host.putFloat(it).putInt(0) }; host.flip(); staging.write(device, host)
                MemoryStack.stackPush().use { stack ->
                    val command = context.allocateRecordingCommandBuffer()
                    barrier(command, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                        VK_ACCESS_MEMORY_READ_BIT or VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_TRANSFER_WRITE_BIT)
                    val copy = org.lwjgl.vulkan.VkBufferCopy.calloc(1, stack)
                    copy[0].size(values.size * 8L)
                    vkCmdCopyBuffer(command, staging.handle(), retainedDepth().handle(), copy)
                    barrier(command, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                        VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_MEMORY_READ_BIT)
                    context.enqueueOnEngineEncoder(command)
                }
            } finally { MemoryUtil.memFree(host); staging.destroy(device) }
        }
        try {
            val disabledCold = context.allocateRecordingCommandBuffer()
            assertNull(producer.record(disabledCold, rrFrame(0).copy(specularReprojection = null), depth, diffuse, optical, geometricNormal, 0))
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
            for (y in 1..62) for (x in 1..62) expect(jitter, x, y, false)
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
            producer.record(abandoned, rrFrame(23), depth, diffuse, optical, geometricNormal, 0)
            assertSame(previous, field("previous")) // record is not submit.
            discard(abandoned)
            initialize(1)
            assertTrue(mask(rrFrame(24)).all { it == 0.toByte() })
            val retained = field("storage")
            val rejected = context.allocateRecordingCommandBuffer()
            assertNull(producer.record(rejected, rrFrame(25, 4096, 4096), depth, diffuse, optical, geometricNormal, 0))
            assertSame(retained, field("storage")) // Failed admission preserves prior allocation.
            discard(rejected)
            assertTrue(mask(rrFrame(26)).all { it == 0.toByte() })
            val disabled = context.allocateRecordingCommandBuffer()
            assertNull(producer.record(disabled, rrFrame(27).copy(specularReprojection = null), depth, diffuse, optical, geometricNormal, 0))
            discard(disabled)
            initialize(0)
            assertTrue(mask(rrFrame(28)).all { it == 0.toByte() })
            // Equal depth on a new perpendicular face must reject immediately, then settle.
            producer.invalidate(); mask(rrFrame(40)); initialize(7)
            val corner = mask(rrFrame(41))
            for (y in 0 until 64) for (x in 0 until 64) expect(corner, x, y, x in 16..31 && y in 16..31)
            assertTrue(mask(rrFrame(42)).all { it == 0.toByte() })
            // A valid tap cannot hide a wrong-face tap carrying half of the reconstruction weight.
            initialize(8); producer.invalidate(); mask(rrFrame(43))
            val mixed = mask(rrFrame(44).copy(cameraOffset = Vector3f(1f / 64f, 0f, 0f)))
            expect(mixed, 30, 20, false); expect(mixed, 31, 20, true)
            // Device depths within the former 2% window can be different parallel world planes.
            val perspective = Matrix4f().setPerspective(1.2f, 1f, 0.1f, 1000f, true)
            initialize(10); producer.invalidate(); mask(rrFrame(45, projection = perspective))
            initialize(11)
            val separated = mask(rrFrame(46, projection = perspective))
            for (y in 0 until 64) for (x in 0 until 64) expect(separated, x, y, true)
            assertTrue(mask(rrFrame(47, projection = perspective)).all { it == 0.toByte() })
            // A sloped plane survives subpixel jitter even though neighboring depths differ.
            initialize(12); producer.invalidate(); mask(rrFrame(48))
            initialize(13)
            val sloped = mask(rrFrame(49, projection = Matrix4f().translation(1f / 64f, 0f, 0f)))
            for (y in 1..62) for (x in 1..62) expect(sloped, x, y, false)
            initialize(14); producer.invalidate(); mask(rrFrame(50))
            assertTrue(mask(rrFrame(51)).all { it == 0.toByte() }) // Octahedral negative hemisphere.
            initialize(9)
            val invalidNormal = mask(rrFrame(52))
            for (y in 0 until 64) for (x in 0 until 64) expect(invalidNormal, x, y, true)
            initialize(0)
            val invalidHistory = mask(rrFrame(53))
            for (y in 0 until 64) for (x in 0 until 64) expect(invalidHistory, x, y, true)
            assertTrue(mask(rrFrame(54)).all { it == 0.toByte() })
            // Yaw rotates view-space normals; world-plane validation must remain stationary.
            producer.invalidate(); mask(rrFrame(57)); initialize(15)
            val yawed = mask(rrFrame(58).copy(viewToWorld = Matrix4f().rotateY(0.4f)))
            for (y in 8..55) for (x in 8..48) expect(yawed, x, y, false)
            // The same world-plane check must work with production-style reversed Z.
            val reversed = Matrix4f().setPerspective(1.2f, 1f, 1000f, 0.1f, true)
            initialize(16); producer.invalidate(); mask(rrFrame(59, projection = reversed))
            initialize(17)
            val reversedSeparated = mask(rrFrame(60, projection = reversed))
            for (y in 0 until 64) for (x in 0 until 64) expect(reversedSeparated, x, y, true)
            assertTrue(mask(rrFrame(61, projection = reversed)).all { it == 0.toByte() })
            initialize(0)
            // Resize and close while engine completion callbacks remain pending, including mask consumers.
            val oldDepth = retainedDepth()
            var replacementDepth: DeviceBuffer? = null
            withPendingTokens {
                fun recordAndConsume(frame: GiverTakerFrame) {
                    val command = context.allocateRecordingCommandBuffer()
                    val binding = checkNotNull(producer.record(command, frame, depth, diffuse, optical, geometricNormal,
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
                recordAndConsume(rrFrame(62))
                recordAndConsume(rrFrame(63, 32, 32))
                assertTrue(oldDepth.handle() != 0L) // Replacement cannot retire through only producer token.
                replacementDepth = retainedDepth()
                producer.close()
                assertTrue(replacementDepth.handle() != 0L)
            }
            assertEquals(0L, oldDepth.handle())
            assertEquals(0L, checkNotNull(replacementDepth).handle())
            println("GPU RR disocclusion: doorway, equal-depth corners, mixed taps, parallel planes, " +
                "sloped jitter, packed normals and invalid surfaces checked; lifecycle and consumer completion preserved")
        } finally { producer.close(); readback.destroy(device) }
    }
}
