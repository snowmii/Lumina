package me.snowmii.lumina.debug

import net.minecraft.client.Minecraft
import net.minecraft.world.level.storage.LevelResource

internal object StreamingProfileScenario {
    private const val WORLD_NAME = "Codex Streaming Verification"
    private var startNanos = 0L
    private var loggedPhase = ""
    private val flightSeconds = Integer.getInteger("lumina.profile.flightSeconds", 90).coerceAtLeast(0)
    private val settledSeconds = Integer.getInteger("lumina.profile.settledSeconds", 20).coerceAtLeast(0)
    private val origin = System.getProperty("lumina.profile.origin")?.split(',')?.map(String::toDouble)
    private val flightYaw = System.getProperty("lumina.profile.flightYaw")?.toFloat() ?: -90f
    private val loopSeconds = System.getProperty("lumina.profile.loopSeconds")?.toDouble() ?: 0.0
    var phase = "initial"
        private set

    fun tick(now: Long): Boolean {
        val mc = Minecraft.getInstance()
        val player = mc.player ?: return false
        val server = mc.singleplayerServer ?: return false
        if (!server.getWorldPath(LevelResource.ROOT).normalize().fileName.toString().startsWith(WORLD_NAME)) return false
        // Synthetic key state does not update Minecraft's AFK limiter input timestamp.
        mc.framerateLimitTracker.onInputReceived()
        if (startNanos == 0L) {
            startNanos = now
            val (x, y, z) = origin ?: listOf(player.x, maxOf(player.y, 100.0), player.z)
            server.execute {
                server.commands.performPrefixedCommand(server.createCommandSourceStack(), "gamemode spectator @a")
                server.commands.performPrefixedCommand(server.createCommandSourceStack(), "tp @a $x $y $z $flightYaw 0")
            }
        }
        val elapsedSeconds = (now - startNanos) / 1_000_000_000.0
        phase = when {
            elapsedSeconds < 15.0 -> "initial"
            elapsedSeconds < 15.0 + flightSeconds -> "streaming"
            else -> "settled"
        }
        if (phase != loggedPhase) {
            loggedPhase = phase
            org.slf4j.LoggerFactory.getLogger("lumina-streaming-test").info(
                "Streaming phase {} at {}s: position=({}, {}, {})", phase, elapsedSeconds, player.x, player.y, player.z,
            )
        }
        if (phase == "streaming") {
            val turned = if (loopSeconds > 0.0) (elapsedSeconds - 15.0) / loopSeconds * 360.0 else 0.0
            player.yRot = flightYaw + turned.toFloat()
            player.xRot = if (loopSeconds > 0.0) (20.0 + 10.0 * kotlin.math.sin(Math.toRadians(turned * 3.0))).toFloat() else 0f
        }
        mc.options.keyUp.isDown = phase == "streaming"
        mc.options.keySprint.isDown = phase == "streaming"
        return elapsedSeconds >= 15.0 + flightSeconds + settledSeconds
    }
}
