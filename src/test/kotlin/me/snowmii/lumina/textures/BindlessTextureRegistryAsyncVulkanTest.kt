package me.snowmii.lumina.textures

import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.scene.TerrainLayout
import me.snowmii.lumina.vk.BindlessTextureRegistry
import me.snowmii.lumina.vk.PatchedTextureSpec
import me.snowmii.lumina.vk.commands.ImageBinding
import me.snowmii.lumina.vk.commands.Rgba8Patch
import me.snowmii.lumina.vk.commands.createWhiteSampledTexture
import me.snowmii.lumina.vk.withTestGpu
import org.lwjgl.vulkan.VK10
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BindlessTextureRegistryAsyncVulkanTest {
    private class FakeView : GpuTextureView {
        override fun close() = Unit
        override fun isClosed(): Boolean = false
        override fun texture(): GpuTexture = error("unused")
        override fun baseMipLevel(): Int = 0
        override fun mipLevels(): Int = 1
        override fun getWidth(mipLevel: Int): Int = 1
        override fun getHeight(mipLevel: Int): Int = 1
    }

    @Test
    fun asyncSidecarUploadPublishesAndRetiresCleanly() = withTestGpu { shared ->
        val ctx = shared.context
        val sample = ctx.createWhiteSampledTexture().also { shared.cleanup.addFirst { it.close() } }
        val binding = ImageBinding(sample.view, sample.image, VK10.VK_FORMAT_R8G8B8A8_UNORM)
        val queued = ArrayDeque<Runnable>()
        BindlessTextureRegistry(
            ctx,
            4,
            256,
            TerrainLayout.BLOCK_ATLAS_TEXTURE_INDEX,
            executor = queued::addLast
        ).use { reg ->
            val v1 = FakeView()
            val v2 = FakeView()
            val nBytes = byteArrayOf(0x80.toByte(), 0x80.toByte(), 0xFF.toByte(), 0xFF.toByte())
            val mBytes = byteArrayOf(0x0A, 0xFF.toByte(), 0x0A, 0x80.toByte())
            val specs = listOf(
                PatchedTextureSpec(1, 1, 0xFF8080FF.toInt(), listOf(Rgba8Patch(0, 0, 1, 1, nBytes))),
                PatchedTextureSpec(1, 1, 0x93FFFF0A.toInt(), listOf(Rgba8Patch(0, 0, 1, 1, mBytes))),
            )
            val idx1 = reg.register(v1, sidecarCount = 2, image = binding) { { specs } }
            val idx2 = reg.register(v2, sidecarCount = 2, image = binding) { { null } }
            assertFalse(reg.hasSidecarTextures(idx1))
            assertFalse(reg.hasSidecarTextures(idx2))
            while (queued.isNotEmpty()) queued.removeFirst().run()
            var published = false
            val deadline = System.nanoTime() + 2_000_000_000L
            while (!published && System.nanoTime() < deadline) {
                published = reg.pollPendingUploads().isNotEmpty()
                if (!published) Thread.sleep(2)
            }
            assertTrue(published)
            assertTrue(reg.hasSidecarTextures(idx1))
            assertFalse(reg.hasSidecarTextures(idx2))
            reg.clear()
            assertEquals(reg.blockAtlasIndex + 2, reg.usedCount)
        }
    }
}
