package me.snowmii.lumina.engine.gi

import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.frame.Skylight
import org.joml.Matrix4f
import org.joml.Vector3f
import org.joml.Vector4f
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
    fun featureRevisionResetsAccumulationWithoutATerrainChange() {
        val progress = ReferenceProgress()
        progress.updateScene(terrainRevision = 1L, visualRevision = 1L)
        while (progress.priorSamples < 0) progress.submitted(2)
        progress.submitted(2)
        progress.updateScene(terrainRevision = 1L, visualRevision = 1L)
        assertEquals(1, progress.samples)
        progress.updateScene(terrainRevision = 1L, visualRevision = 2L)
        assertEquals(0, progress.samples)
        assertEquals(-1, progress.priorSamples)
    }

    @Test
    fun feedbackTracksPreviousJitterWithoutChangingDlssMotion() {
        val baseProjection = Matrix4f().perspective(1.1f, 1.5f, 1000f, .1f, true)
        val previous = cameraFrame().copy(
            projection = Matrix4f().translation(.5f / 64, -.5f / 64, 0f).mul(baseProjection),
            specularReprojection = Matrix4f(),
        )
        val current = previous.copy(
            projection = Matrix4f().translation(-.5f / 64, .5f / 64, 0f).mul(baseProjection),
            frameIndex = 2,
        )
        val history = NeeAtReprojection()
        history.submitted(previous)
        val feedbackClip = history.matrix(current).transform(Vector4f(0f, 0f, .5f, 1f))
        assertEquals(1f / 64, feedbackClip.x / feedbackClip.w, 1e-6f)
        assertEquals(-1f / 64, feedbackClip.y / feedbackClip.w, 1e-6f)
        assertEquals(.5f, feedbackClip.z / feedbackClip.w, 1e-6f)
        assertEquals(Matrix4f(), current.specularReprojection)
        history.invalidate()
        assertEquals(Matrix4f(), history.matrix(current))
    }

    @Test
    fun inactiveDlssResetDoesNotDiscardIndependentCameraHistory() {
        val old = cameraFrame()
        val history = NeeAtReprojection()
        history.submitted(old)
        val shifted = old.copy(currentSectionX = 1_800_001, cameraOffset = Vector3f(0f, 0f, 0f), frameIndex = 2)
        assertEquals(.25f, history.matrix(shifted).m30(), 0f)
        history.invalidate()
        assertEquals(0f, history.matrix(shifted).m30(), 0f)
    }

    private fun cameraFrame(): PathTraceFrame {
        val unused = object : GpuTextureView {
            override fun isClosed() = false
            override fun texture(): GpuTexture = error("Camera-only fixture")
            override fun baseMipLevel() = 0
            override fun mipLevels() = 1
            override fun getWidth(level: Int) = 64
            override fun getHeight(level: Int) = 64
            override fun close() = Unit
        }
        return PathTraceFrame(unused, unused, unused, unused, 64, 64, Matrix4f(), Matrix4f(), 1_800_000, 0, 0,
            Vector3f(15.75f, 0f, 0f), Vector3f(), Skylight.NO_SKYLIGHT, 1, 1,
            rrHistoryReset = true)
    }
}
