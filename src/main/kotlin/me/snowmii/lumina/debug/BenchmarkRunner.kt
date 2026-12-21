package me.snowmii.lumina.debug

import me.snowmii.lumina.vk.debug.Profiler
import me.snowmii.lumina.vk.debug.Profiler.ProfileSpan
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.ConnectScreen
import net.minecraft.client.gui.screens.TitleScreen
import net.minecraft.client.multiplayer.ServerData
import net.minecraft.client.multiplayer.ServerList
import net.minecraft.client.multiplayer.resolver.ServerAddress

internal object BenchmarkRunner {
    private val streamingScenario = java.lang.Boolean.getBoolean("lumina.profile.streamingScenario")
    private val exitWhenCaptureFinishes = System.getProperty("lumina.profile.directory") != null
    val joinServers: List<String> =
        System.getProperty("lumina.profile.servers")?.split(',')?.map(String::trim).orEmpty()
    private var rejoining = false

    val isMeasuring: Boolean get() = ReferenceScenario.active

    fun tick(now: Long) {
        ReferenceScenario.tick(now)
        if (streamingScenario && StreamingProfileScenario.tick(now)) {
            CaptureController.finish("Timed streaming verification finished")
            Minecraft.getInstance().stop()
        }
    }

    fun handleFinishedCapture(): Boolean {
        if (!CaptureController.isFinished) return false
        if (exitWhenCaptureFinishes) {
            Minecraft.getInstance().stop()
            return true
        }
        CaptureController.clear()
        return false
    }

    fun recordGpuSnapshot(snapshot: Profiler.ProfileSnapshot) {
        if (!ReferenceScenario.active) return
        for (span in snapshot.spans) {
            if (span.domain == ProfileSpan.Domain.GPU) ReferenceScenario.recordGpu(span.label.name, span.durationNanos)
        }
    }

    fun afterCaptureAccept() {
        CaptureController.pendingRejoin()?.let(::rejoin)
        if (exitWhenCaptureFinishes && CaptureController.isFinished) {
            Minecraft.getInstance().stop()
        }
    }

    private fun rejoin(capture: PipelineCapture) {
        if (rejoining) return
        rejoining = true
        val minecraft = Minecraft.getInstance()
        val ip = joinServers[capture.joinsDone]
        val server = ServerList(minecraft).apply { load() }.get(ip) ?: ServerData(ip, ip, ServerData.Type.OTHER)
        minecraft.execute {
            ConnectScreen.startConnecting(TitleScreen(), minecraft, ServerAddress.parseString(ip), server, false, null)
            capture.rejoined()
            rejoining = false
        }
    }
}
