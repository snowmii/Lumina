package me.snowmii.lumina

import net.minecraft.client.Minecraft
import net.minecraft.server.MinecraftServer

/** Keep single-player lighting and geometry stationary; restore the world's prior tick state on exit. */
internal object ReferenceWorld {
    private class Hold(val server: MinecraftServer, var wasFrozen: Boolean = false)
    @Volatile private var held: Hold? = null

    fun update() {
        val wanted = if (LuminaConfig.enabled && LuminaConfig.referenceMode) Minecraft.getInstance().singleplayerServer else null
        if (wanted === held?.server) return
        release()
        if (wanted != null) {
            val hold = Hold(wanted)
            held = hold
            wanted.execute {
                hold.wasFrozen = wanted.tickRateManager().isFrozen
                wanted.tickRateManager().setFrozen(true)
            }
        }
    }

    fun release() {
        val old = held ?: return
        held = null
        old.server.execute { old.server.tickRateManager().setFrozen(old.wasFrozen) }
    }

    /** Server-thread shutdown hook runs before the world's final save. */
    fun stopping(server: MinecraftServer) {
        val old = held?.takeIf { it.server === server } ?: return
        held = null
        server.tickRateManager().setFrozen(old.wasFrozen)
    }
}
