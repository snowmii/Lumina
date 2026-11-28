package me.snowmii.lumina

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals

class SelfModeTest {
    @Test
    fun selfModesRoundTripAsStableConfigStrings() {
        val values = mapOf(SelfMode.HIDDEN to "hidden", SelfMode.LIGHTING_ONLY to "lighting_only", SelfMode.FULL to "full")
        for ((mode, id) in values) {
            val config = JsonObject().apply { selfMode = mode }
            val loaded = JsonParser.parseString(config.toString()).asJsonObject
            assertEquals(id, loaded.get("selfMode").asString)
            assertEquals(mode, loaded.selfMode)
        }
    }

    @Test
    fun missingInvalidAndUnknownValuesKeepLightingOnly() {
        for (json in listOf("{}", """{"selfMode":null}""", """{"selfMode":false}""", """{"selfMode":"unknown"}""")) {
            assertEquals(SelfMode.LIGHTING_ONLY, JsonParser.parseString(json).asJsonObject.selfMode)
        }
    }
}
