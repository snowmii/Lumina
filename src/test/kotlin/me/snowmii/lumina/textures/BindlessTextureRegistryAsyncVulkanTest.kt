package me.snowmii.lumina.textures

import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.engine.accel.TerrainLayout
import me.snowmii.lumina.engine.accel.TriangleRecord
import me.snowmii.lumina.textures.BindlessTextureRegistry
import me.snowmii.lumina.textures.CompositeTextureData
import me.snowmii.lumina.textures.PatchedTextureSpec
import me.snowmii.lumina.vk.ImageBinding
import me.snowmii.lumina.vk.VulkanContext
import me.snowmii.lumina.vk.commands.Rgba8Patch
import me.snowmii.lumina.vk.commands.createWhiteSampledTexture
import me.snowmii.lumina.vk.withTestGpu
import org.lwjgl.vulkan.VK10
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BindlessTextureRegistryAsyncVulkanTest {
    @Test
    fun pendingMaterialsUpgradeWithoutBlockingAndReclaimSlots() {
        withTestGpu { shared ->
            val context = shared.context
            val sampleTexture = context.createWhiteSampledTexture().also { texture ->
                shared.cleanup.addFirst { texture.close() }
            }
            val binding = ImageBinding(
                sampleTexture.view,
                sampleTexture.image,
                VK10.VK_FORMAT_R8G8B8A8_UNORM,
            )
            val queued = ArrayDeque<Runnable>()
            BindlessTextureRegistry(
                context, 4, TriangleRecord.FEATURE_TEXTURE_CAPACITY, TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX,
                backgroundExecutor = queued::addLast,
            ).use { array ->
                val epoch0 = array.invalidationEpoch
                val validView = FakeView()
                val emptyView = FakeView()

                val normalBytes = byteArrayOf(0x80.toByte(), 0x80.toByte(), 0xFF.toByte(), 0xFF.toByte())
                val materialBytes = byteArrayOf(0x0A, 0xFF.toByte(), 0x0A, 0x80.toByte())
                val validSpecs = listOf(
                    PatchedTextureSpec(1, 1, 0xFF8080FF.toInt(), listOf(Rgba8Patch(0, 0, 1, 1, normalBytes))),
                    PatchedTextureSpec(1, 1, 0x93FFFF0A.toInt(), listOf(Rgba8Patch(0, 0, 1, 1, materialBytes))),
                )

                val validIndex = array.register(validView, binding, sidecarCount = 2) { { validSpecs } }
                val emptyIndex = array.register(emptyView, binding, sidecarCount = 2) { { null } }

                assertFalse(array.hasSidecarTextures(validIndex))
                assertFalse(array.hasSidecarTextures(emptyIndex))
                assertTrue(array.pollPendingUploads().isEmpty())
                assertEquals(epoch0, array.invalidationEpoch)

                while (queued.isNotEmpty()) queued.removeFirst().run()

                val updated = array.pollAfterUpload(context)
                assertContentEquals(intArrayOf(validIndex), updated)
                assertTrue(array.hasSidecarTextures(validIndex))
                assertFalse(array.hasSidecarTextures(emptyIndex))
                assertEquals(epoch0 + 1, array.invalidationEpoch)

                val reusedA = array.register(FakeView(), binding)
                val reusedB = array.register(FakeView(), binding)
                assertEquals(setOf(emptyIndex + 1, emptyIndex + 2), setOf(reusedA, reusedB))

                validView.closed = true
                array.noteViewClosed()
                val closed = array.retireClosedViews()
                assertEquals(setOf(validIndex, validIndex + 1, validIndex + 2), closed.toSet())
                shared.holdCompletions(false)

                val reusedRun = array.register(FakeView(), binding, sidecarCount = 2) { { validSpecs } }
                assertEquals(validIndex, reusedRun)
            }
        }
    }

    @Test
    fun sparseAtlasPatchesUploadOnLargeTexturesWithoutFullCpuBuffers() {
        withTestGpu { shared ->
            val context = shared.context
            val sampleTexture = context.createWhiteSampledTexture().also { texture ->
                shared.cleanup.addFirst { texture.close() }
            }
            val binding = ImageBinding(
                sampleTexture.view,
                sampleTexture.image,
                VK10.VK_FORMAT_R8G8B8A8_UNORM,
            )
            BindlessTextureRegistry(
                context, 4, TriangleRecord.FEATURE_TEXTURE_CAPACITY, TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX,
                backgroundExecutor = Runnable::run,
            ).use { array ->
                val patchPixels = ByteArray(64 * 64 * 4) { 0x80.toByte() }
                val patches = listOf(
                    Rgba8Patch(0, 0, 64, 64, patchPixels),
                    Rgba8Patch(1024, 512, 64, 64, patchPixels),
                )
                val sparseSpecs = listOf(
                    PatchedTextureSpec(4096, 2048, 0xFF8080FF.toInt(), patches),
                    PatchedTextureSpec(4096, 2048, 0x93FFFF0A.toInt(), patches),
                )
                val index = array.register(FakeView(), binding, sidecarCount = 2) { { sparseSpecs } }
                assertFalse(array.hasSidecarTextures(index))
                assertContentEquals(intArrayOf(index), array.pollAfterUpload(context))
                assertTrue(array.hasSidecarTextures(index))
            }
        }
    }

    @Test
    fun compositesStageOffThreadAndPublishViaPoll() {
        withTestGpu { shared ->
            val context = shared.context
            val queued = ArrayDeque<Runnable>()
            BindlessTextureRegistry(
                context, 4, TriangleRecord.FEATURE_TEXTURE_CAPACITY, TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX,
                backgroundExecutor = queued::addLast,
            ).use { array ->
                val key = "banner-key"
                val rgba = ByteArray(4 * 4 * 4) { 0x7F.toByte() }
                assertEquals(null, array.registerComposite(key) { { CompositeTextureData(4, 4, rgba) } })
                assertFalse(array.isCompositeReady(key))
                assertEquals(listOf(key), array.takeCompositeMisses())

                while (queued.isNotEmpty()) queued.removeFirst().run()
                array.pollAfterUpload(context)

                assertTrue(array.isCompositeReady(key))
                val index = array.registerComposite(key) { error("cached composite should not re-snapshot") }
                assertTrue(index != null && index >= array.whiteTextureIndex)
                assertEquals(BindlessTextureRegistry.packSize(4, 4), array.packedSize(index))
            }
        }
    }

    private class FakeView : GpuTextureView {
        var closed = false
        override fun isClosed(): Boolean = closed
        override fun texture(): GpuTexture = error("Synthetic view has no backing GpuTexture")
        override fun baseMipLevel(): Int = 0
        override fun mipLevels(): Int = 1
        override fun getWidth(mipLevel: Int): Int = 1
        override fun getHeight(mipLevel: Int): Int = 1
        override fun close() { closed = true }
    }
}

private fun BindlessTextureRegistry.pollAfterUpload(context: VulkanContext): IntArray {
    val published = pollPendingUploads()
    context.asyncCompute().waitIdle()
    return published + pollPendingUploads()
}
