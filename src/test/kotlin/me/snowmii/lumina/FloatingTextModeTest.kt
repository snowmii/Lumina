package me.snowmii.lumina

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import me.snowmii.lumina.engine.geometry.EntityCaptureRole
import me.snowmii.lumina.engine.geometry.classifyFloatingEntity
import kotlin.test.Test
import kotlin.test.assertEquals

class FloatingTextModeTest {
    @Test
    fun floatingTextModeRoundTripsThroughConfig() {
        val config = JsonObject()
        for (mode in FloatingTextMode.entries) {
            config.floatingTextMode = mode
            assertEquals(mode, JsonParser.parseString(config.toString()).asJsonObject.floatingTextMode)
        }
    }

    @Test
    fun invalidConfigValuesLoadLikeAMissingSetting() {
        val missing = JsonObject().floatingTextMode
        assertEquals(missing, parseMode("\"unknown\""))
        assertEquals(missing, parseMode("null"))
        assertEquals(missing, parseMode("{}"))
    }

    @Test
    fun textDisplayRoutesByFloatingTextMode() {
        assertEquals(
            EntityCaptureRole.OVERLAY_ONLY,
            classifyFloatingEntity(isTextDisplay = true, isInvisibleEmptyArmorStand = false, hasVisibleName = false, mode = FloatingTextMode.RASTERIZED),
        )
        assertEquals(
            EntityCaptureRole.RAYTRACE,
            classifyFloatingEntity(isTextDisplay = true, isInvisibleEmptyArmorStand = false, hasVisibleName = false, mode = FloatingTextMode.RAYTRACED),
        )
    }

    @Test
    fun invisibleEmptyArmorStandSkipsMarkersAndRoutesHologramsByMode() {
        assertEquals(
            EntityCaptureRole.OVERLAY_ONLY,
            classifyFloatingEntity(isTextDisplay = false, isInvisibleEmptyArmorStand = true, hasVisibleName = true, mode = FloatingTextMode.RASTERIZED),
        )
        assertEquals(
            EntityCaptureRole.RAYTRACE,
            classifyFloatingEntity(isTextDisplay = false, isInvisibleEmptyArmorStand = true, hasVisibleName = true, mode = FloatingTextMode.RAYTRACED),
        )
        assertEquals(
            EntityCaptureRole.SKIP,
            classifyFloatingEntity(isTextDisplay = false, isInvisibleEmptyArmorStand = true, hasVisibleName = false, mode = FloatingTextMode.RASTERIZED),
        )
        assertEquals(
            EntityCaptureRole.SKIP,
            classifyFloatingEntity(isTextDisplay = false, isInvisibleEmptyArmorStand = true, hasVisibleName = false, mode = FloatingTextMode.RAYTRACED),
        )
        for (mode in FloatingTextMode.entries) {
            assertEquals(
                EntityCaptureRole.RAYTRACE,
                classifyFloatingEntity(isTextDisplay = false, isInvisibleEmptyArmorStand = false, hasVisibleName = false, mode = mode),
            )
        }
    }

    private fun parseMode(value: String): FloatingTextMode =
        JsonParser.parseString("""{"floatingTextMode": $value}""").asJsonObject.floatingTextMode
}
