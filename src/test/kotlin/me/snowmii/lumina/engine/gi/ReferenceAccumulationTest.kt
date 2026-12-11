package me.snowmii.lumina.engine.gi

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
}
