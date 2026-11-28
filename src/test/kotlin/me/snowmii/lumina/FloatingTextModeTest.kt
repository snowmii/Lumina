package me.snowmii.lumina

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import me.snowmii.lumina.engine.geometry.capturesEntityGeometry
import net.minecraft.client.renderer.entity.state.EntityRenderState
import net.minecraft.client.renderer.entity.state.TextDisplayEntityRenderState
import net.minecraft.network.chat.Component
import net.minecraft.world.entity.Display
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FloatingTextModeTest {
    @Test
    fun floatingTextModeRoundTripsAsLowercaseConfigString() {
        val config = JsonObject()
        assertEquals(FloatingTextMode.RASTERIZED, config.floatingTextMode)

        for ((mode, id) in listOf(FloatingTextMode.RASTERIZED to "rasterized", FloatingTextMode.RAYTRACED to "raytraced")) {
            config.floatingTextMode = mode
            val loaded = JsonParser.parseString(config.toString()).asJsonObject
            assertEquals(id, loaded.get("floatingTextMode").asString)
            assertEquals(mode, loaded.floatingTextMode)
        }
    }

    @Test
    fun invalidConfigValuesUseRasterizedDefault() {
        assertEquals(FloatingTextMode.RASTERIZED, parseMode("\"unknown\""))
        assertEquals(FloatingTextMode.RASTERIZED, parseMode("null"))
        assertEquals(FloatingTextMode.RASTERIZED, parseMode("{}"))
    }

    @Test
    fun opaqueDepthTestedTextDisplayCanJoinTheRayScene() {
        val display = textDisplay()
        assertFalse(capturesEntityGeometry(display, FloatingTextMode.RASTERIZED))
        assertTrue(capturesEntityGeometry(display, FloatingTextMode.RAYTRACED))

        val entity = EntityRenderState()
        for (mode in FloatingTextMode.entries) {
            assertTrue(capturesEntityGeometry(entity, mode))
        }
    }

    @Test
    fun authoredSeeThroughAndBlendingFollowTheSelectedMode() {
        for (display in listOf(
            textDisplay(flags = Display.TextDisplay.FLAG_SEE_THROUGH),
            textDisplay(flags = Display.TextDisplay.FLAG_USE_DEFAULT_BACKGROUND),
            textDisplay(background = Display.TextDisplay.INITIAL_BACKGROUND),
            textDisplay(opacity = 127),
        )) {
            assertFalse(capturesEntityGeometry(display, FloatingTextMode.RASTERIZED))
            assertTrue(capturesEntityGeometry(display, FloatingTextMode.RAYTRACED))
        }
    }

    private fun textDisplay(flags: Byte = 0, background: Int = 0, opacity: Int = -1) =
        TextDisplayEntityRenderState().apply {
            textRenderState = Display.TextDisplay.TextRenderState(
                Component.literal("label"), 1, Display.IntInterpolator.constant(opacity),
                Display.IntInterpolator.constant(background), flags,
            )
        }

    private fun parseMode(value: String): FloatingTextMode =
        JsonParser.parseString("""{"floatingTextMode": $value}""").asJsonObject.floatingTextMode
}
