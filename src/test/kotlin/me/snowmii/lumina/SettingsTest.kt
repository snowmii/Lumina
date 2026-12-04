package me.snowmii.lumina

import com.google.gson.JsonParser
import me.snowmii.lumina.setting.Settings
import kotlin.test.Test
import kotlin.test.assertEquals

class SettingsTest {
    private enum class Mode { OFF, ON }

    private class Sample : Settings() {
        var flag by setting(false)
        var count by setting(3, 0..8)
        var scale by setting(1.0, 0.5..2.0)
        var mode by setting(Mode.OFF)
    }

    private fun load(json: String) = Sample().apply { read(JsonParser.parseString(json).asJsonObject) }

    @Test
    fun savedSettingsLoadBack() {
        val saved = Sample().apply { flag = true; count = 7; scale = 1.5; mode = Mode.ON }.write()
        assertEquals(saved, load(saved.toString()).write())
    }

    @Test
    fun badValueResetsOnlyItself() {
        val loaded = load("""{"flag":"yes","count":5,"scale":{},"mode":"unknown"}""")
        assertEquals(Sample().apply { count = 5 }.write(), loaded.write())
    }

    @Test
    fun valuesStayInRangeAndFinite() {
        val sample = load("""{"count":99,"scale":-4}""")
        assertEquals(8, sample.count)
        assertEquals(0.5, sample.scale)
        sample.scale = Double.NaN
        assertEquals(1.0, sample.scale)
    }
}
