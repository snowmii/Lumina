package me.snowmii.lumina

import net.minecraft.client.Minecraft
import net.minecraft.world.level.storage.LevelResource

internal object StreamingProfileScenario {
    private const val WORLD_NAME = "Codex Streaming Verification"
    private var startNanos = 0L
    private var originX = 0.0
    private var originY = 0.0
    private var originZ = 0.0
    private var loggedPhase = ""
    private val flightSeconds = Integer.getInteger("lumina.profile.flightSeconds", 90).coerceAtLeast(0)
    private val settledSeconds = Integer.getInteger("lumina.profile.settledSeconds", 20).coerceAtLeast(20)
    private val debugOverlay = java.lang.Boolean.getBoolean("lumina.profile.debugOverlay")
    private val entityScenario = java.lang.Boolean.getBoolean("lumina.profile.entityScenario")
    private val spawnLoop = java.lang.Boolean.getBoolean("lumina.profile.spawnLoop")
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
            if (debugOverlay) mc.debugEntries.setOverlayVisible(true)
            startNanos = now
            val spawn = if (spawnLoop) server.overworld().respawnData.pos() else null
            originX = spawn?.let { it.x + 0.5 } ?: player.x
            originY = spawn?.y?.toDouble() ?: maxOf(player.y, 100.0)
            originZ = spawn?.let { it.z + 0.5 } ?: player.z
            server.execute {
                server.commands.performPrefixedCommand(server.createCommandSourceStack(), "gamemode spectator @a")
                server.commands.performPrefixedCommand(server.createCommandSourceStack(),
                    "tp @a $originX $originY $originZ")
                if (entityScenario) {
                    for (group in 0 until 6) for (index in 0 until 6) {
                        val x = originX + 140.0 + group * 32.0 + index * 2.0
                        val z = originZ + (index % 3 - 1) * 3.0
                        server.commands.performPrefixedCommand(server.createCommandSourceStack(),
                            "summon minecraft:pig $x $originY $z {NoAI:1b,NoGravity:1b,Silent:1b,PersistenceRequired:1b}")
                    }
                }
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
            player.yRot = if (spawnLoop) -90f + 90f * (((elapsedSeconds - 15.0) / 4.0).toInt() % 4) else -90f
            player.xRot = 0f
        }
        mc.options.keyUp.setDown(phase == "streaming")
        mc.options.keySprint.setDown(phase == "streaming")
        return elapsedSeconds >= 15.0 + flightSeconds + settledSeconds
    }
}
