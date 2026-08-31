package me.snowmii.lumina

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

class FrameProfilerCoverageTest {
    @Test
    fun frameProbeMatchesMinecraftCpuFrameInterval() {
        val minecraftMixin = Files.readString(Path.of("src/main/java/me/snowmii/lumina/mixin/MinecraftMixin.java"))
        val profiler = Files.readString(Path.of("src/main/kotlin/me/snowmii/lumina/LuminaFrameProfiler.kt"))
        val lumina = Files.readString(Path.of("src/main/kotlin/me/snowmii/lumina/Lumina.kt"))

        assertContains(minecraftMixin, "Minecraft;pauseIfInactive()V")
        assertContains(minecraftMixin, "Minecraft;frameTimeNs:J")
        assertContains(minecraftMixin, "LuminaFrameProfiler.beginFrame()")
        assertContains(minecraftMixin, "LuminaFrameProfiler.endFrame()")
        assertFalse(profiler.contains("allocateRecordingCommandBuffer"))
        assertFalse(profiler.contains("gpuBegin"))
        assertFalse(lumina.substringAfter("fun resetWorldRender()").substringBefore("}").contains("beginFrame"))
    }
}
