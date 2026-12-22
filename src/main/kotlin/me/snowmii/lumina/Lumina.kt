package me.snowmii.lumina

import me.snowmii.lumina.session.LuminaSession
import net.fabricmc.api.ClientModInitializer
import net.minecraft.resources.Identifier

object Lumina : ClientModInitializer {
    const val MOD_ID = "lumina"

    @JvmField
    var session = LuminaSession()

    @JvmStatic
    fun id(path: String): Identifier = Identifier.fromNamespaceAndPath(MOD_ID, path)

    @JvmStatic
    fun skipsWorldRaster(): Boolean = session.skipsWorldRaster()

    override fun onInitializeClient() = session.install()
}
