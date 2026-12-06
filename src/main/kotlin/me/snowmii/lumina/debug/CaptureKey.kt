package me.snowmii.lumina.debug

import com.mojang.blaze3d.platform.InputConstants
import me.snowmii.lumina.setting.ConfigPanel
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper
import net.minecraft.client.KeyMapping
import net.minecraft.network.chat.Component

internal object CaptureKey {
    private val key = KeyMapping(
        "key.lumina.capture", InputConstants.KEY_F8, ConfigPanel.KEY_CATEGORY,
    )

    fun install() {
        KeyMappingHelper.registerKeyMapping(key)
        ClientTickEvents.END_CLIENT_TICK.register { minecraft ->
            while (key.consumeClick()) {
                minecraft.player?.sendSystemMessage(Component.literal(LuminaFrameProfiler.toggleCapture()))
            }
        }
    }
}
