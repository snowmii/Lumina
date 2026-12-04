package me.snowmii.lumina.engine.gi

import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.api.textures.GpuTextureView
import me.snowmii.lumina.frame.Skylight
import org.joml.Matrix4f
import org.joml.Vector3f
import kotlin.test.Test
import kotlin.test.assertEquals

class ReferenceAccumulationTest {
    @Test
    fun warmupDoesNotCountAndCompletedImageHolds() {
        val progress = ReferenceProgress()
        while (progress.priorSamples < 0) {
            assertEquals(0, progress.samples)
            progress.submitted(3)
        }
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
    fun cameraDeltaSurvivesAnAnchorChange() {
        val old = cameraFrame()
        val reprojection = NeeAtReprojection()
        reprojection.submitted(old)
        val shifted = old.copy(currentSectionX = 1_800_001, cameraOffset = Vector3f(0f, 0f, 0f), frameIndex = 2)
        reprojection.matrix(shifted)
        assertEquals(.25f, reprojection.cameraDelta.x(), 0f)
        reprojection.invalidate()
        reprojection.matrix(shifted)
        assertEquals(0f, reprojection.cameraDelta.x(), 0f)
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
            Vector3f(15.75f, 0f, 0f), Vector3f(), Skylight.NO_SKYLIGHT, 1, 1)
    }
}
