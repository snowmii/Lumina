package me.snowmii.lumina

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals

class SelfModeTest {
    @Test
    fun selfModesRoundTripAsStableConfigStrings() {
        for (mode in SelfMode.entries) {
            val config = JsonObject().apply { selfMode = mode }
            assertEquals(mode, JsonParser.parseString(config.toString()).asJsonObject.selfMode)
        }
    }

    @Test
    fun invalidAndUnknownValuesLoadLikeAMissingSetting() {
        val missing = JsonParser.parseString("{}").asJsonObject.selfMode
        for (json in listOf("""{"selfMode":null}""", """{"selfMode":false}""", """{"selfMode":"unknown"}""")) {
            assertEquals(missing, JsonParser.parseString(json).asJsonObject.selfMode)
        }
    }
}
