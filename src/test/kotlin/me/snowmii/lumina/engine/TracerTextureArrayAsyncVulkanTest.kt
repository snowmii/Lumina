package me.snowmii.lumina.engine

import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.engine.material.atlas.PbrMaterialAtlases.FeatureMaterialImages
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

class TracerTextureArrayAsyncVulkanTest {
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
            TracerTextureArray(context, 4, backgroundExecutor = queued::addLast).use { array ->
                val epoch0 = array.invalidationEpoch
                val validView = FakeView()
                val emptyView = FakeView()

                val normalBytes = byteArrayOf(0x80.toByte(), 0x80.toByte(), 0xFF.toByte(), 0xFF.toByte())
                val materialBytes = byteArrayOf(0x0A, 0xFF.toByte(), 0x0A, 0x80.toByte())
                val validImages = FeatureMaterialImages(
                    1, 1, 0xFF8080FF.toInt(), 0x93FFFF0A.toInt(),
                    listOf(Rgba8Patch(0, 0, 1, 1, normalBytes)),
                    listOf(Rgba8Patch(0, 0, 1, 1, materialBytes)),
                )

                val validIndex = array.register(validView, binding) { { validImages } }
                val emptyIndex = array.register(emptyView, binding) { { null } }

                assertFalse(array.hasMaterialTextures(validIndex))
                assertFalse(array.hasMaterialTextures(emptyIndex))
                assertTrue(array.pollPendingMaterials().isEmpty())
                assertEquals(epoch0, array.invalidationEpoch)

                while (queued.isNotEmpty()) queued.removeFirst().run()

                val updated = array.pollAfterUpload(context)
                assertContentEquals(intArrayOf(validIndex), updated)
                assertTrue(array.hasMaterialTextures(validIndex))
                assertFalse(array.hasMaterialTextures(emptyIndex))
                assertEquals(epoch0 + 1, array.invalidationEpoch)

                val reusedA = array.register(FakeView(), binding)
                val reusedB = array.register(FakeView(), binding)
                assertEquals(setOf(emptyIndex + 1, emptyIndex + 2), setOf(reusedA, reusedB))

                validView.closed = true
                array.noteViewClosed()
                val closed = array.retireClosedViews()
                assertEquals(setOf(validIndex, validIndex + 1, validIndex + 2), closed.toSet())
                shared.holdCompletions(false)

                val reusedRun = array.register(FakeView(), binding) { { validImages } }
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
            TracerTextureArray(context, 4, backgroundExecutor = Runnable::run).use { array ->
                val patchPixels = ByteArray(64 * 64 * 4) { 0x80.toByte() }
                val sparseAtlas = FeatureMaterialImages(
                    width = 4096,
                    height = 2048,
                    normalAoClearArgb = 0xFF8080FF.toInt(),
                    materialClearArgb = 0x93FFFF0A.toInt(),
                    normalAoPatches = listOf(
                        Rgba8Patch(0, 0, 64, 64, patchPixels),
                        Rgba8Patch(1024, 512, 64, 64, patchPixels),
                    ),
                    materialPatches = listOf(
                        Rgba8Patch(0, 0, 64, 64, patchPixels),
                        Rgba8Patch(1024, 512, 64, 64, patchPixels),
                    ),
                )
                val index = array.register(FakeView(), binding) { { sparseAtlas } }
                assertFalse(array.hasMaterialTextures(index))
                assertContentEquals(intArrayOf(index), array.pollAfterUpload(context))
                assertTrue(array.hasMaterialTextures(index))
            }
        }
    }

    @Test
    fun compositesStageOffThreadAndPublishViaPoll() {
        withTestGpu { shared ->
            val context = shared.context
            val queued = ArrayDeque<Runnable>()
            TracerTextureArray(context, 4, backgroundExecutor = queued::addLast).use { array ->
                val key = "banner-key"
                val rgba = ByteArray(4 * 4 * 4) { 0x7F.toByte() }
                assertEquals(null, array.registerComposite(key) { { (4 to 4) to rgba } })
                assertFalse(array.isCompositeReady(key))
                assertEquals(listOf(key), array.takeCompositeMisses())

                while (queued.isNotEmpty()) queued.removeFirst().run()
                array.pollAfterUpload(context)

                assertTrue(array.isCompositeReady(key))
                val index = array.registerComposite(key) { error("cached composite should not re-snapshot") }
                assertTrue(index != null && index >= TracerTextureArray.WHITE_TEXTURE_INDEX)
                assertEquals(TracerTextureArray.packSize(4, 4), array.packedSize(index))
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

private fun TracerTextureArray.pollAfterUpload(context: VulkanContext): IntArray {
    val published = pollPendingMaterials()
    context.asyncCompute().waitIdle()
    return published + pollPendingMaterials()
}
