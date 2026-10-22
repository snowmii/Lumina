package me.snowmii.lumina.engine.gi

import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.Skylight
import org.joml.Matrix4f
import org.joml.Vector3f
import kotlin.test.Test
import kotlin.test.assertEquals

class ReferenceAccumulationTest {
    @Test
    fun warmupDoesNotCountAndCompletedImageHolds() {
        val progress = ReferenceProgress()
        repeat(32) {
            assertEquals(-1, progress.priorSamples)
            progress.submitted(3)
        }
        assertEquals(0, progress.priorSamples)
        repeat(3) { progress.submitted(3) }
        assertEquals(3, progress.samples)
        assertEquals(0, progress.samplesThisFrame(3))
        repeat(10) { progress.submitted(3) }
        assertEquals(3, progress.samples)
        progress.reset()
        assertEquals(0, progress.samples)
        assertEquals(-1, progress.priorSamples)
    }

    @Test
    fun inactiveDlssResetDoesNotDiscardIndependentCameraHistory() {
        val unused = object : GpuTextureView {
            override fun isClosed() = false
            override fun texture(): GpuTexture = error("Camera-only fixture")
            override fun baseMipLevel() = 0
            override fun mipLevels() = 1
            override fun getWidth(level: Int) = 64
            override fun getHeight(level: Int) = 64
            override fun close() = Unit
        }
        val old = GiverTakerFrame(unused, unused, unused, unused, unused, unused, unused, unused, unused,
            unused, unused, unused, 64, 64, Matrix4f(), Matrix4f(), 1_800_000, 0, 0,
            Vector3f(15.75f, 0f, 0f), Vector3f(), Vector3f(), Skylight.NO_SKYLIGHT, 1, 1,
            rrHistoryReset = true)
        val history = NeeAtReprojection()
        history.submitted(old)
        val shifted = old.copy(currentSectionX = 1_800_001, cameraOffset = Vector3f(0f, 0f, 0f), frameIndex = 2)
        assertEquals(.25f, history.matrix(shifted).m30(), 0f)
        history.invalidate()
        assertEquals(0f, history.matrix(shifted).m30(), 0f)
    }
}
