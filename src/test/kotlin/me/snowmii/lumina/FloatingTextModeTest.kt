package me.snowmii.lumina

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import me.snowmii.lumina.engine.geometry.FeatureCapture
import me.snowmii.lumina.engine.geometry.capturesEntityGeometry
import net.minecraft.SharedConstants
import net.minecraft.client.renderer.entity.state.EntityRenderState
import net.minecraft.client.renderer.entity.state.TextDisplayEntityRenderState
import net.minecraft.core.BlockPos
import net.minecraft.network.chat.Component
import net.minecraft.server.Bootstrap
import net.minecraft.world.entity.Display
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.entity.HangingSignBlockEntity
import net.minecraft.world.level.block.entity.SignBlockEntity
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

    @Test
    fun signsAndHangingSignsUseBlockEntityCaptureInEitherMode() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
        val sign = SignBlockEntity(BlockPos.ZERO, Blocks.OAK_SIGN.defaultBlockState())
        val hanging = HangingSignBlockEntity(BlockPos.ZERO, Blocks.OAK_HANGING_SIGN.defaultBlockState())
        val visited = ArrayList<BlockEntity>()
        val frame = FeatureCapture.Frame({ true }, { entity, _ ->
            visited.add(entity)
            null
        })

        val original = LuminaConfig.floatingTextMode
        try {
            for (mode in FloatingTextMode.entries) {
                LuminaConfig.floatingTextMode = mode
                frame.capture(sign)
                frame.capture(hanging)
            }
        } finally {
            LuminaConfig.floatingTextMode = original
        }

        assertEquals(listOf<BlockEntity>(sign, hanging, sign, hanging), visited)
    }

    private fun parseMode(value: String): FloatingTextMode =
        JsonParser.parseString("""{"floatingTextMode": $value}""").asJsonObject.floatingTextMode
}
