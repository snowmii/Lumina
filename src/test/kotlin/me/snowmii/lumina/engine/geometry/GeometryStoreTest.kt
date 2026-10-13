package me.snowmii.lumina.engine.geometry
 
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GeometryStoreTest {

    @Test
    fun staleEpochCannotPublishCapture() {
        val before = GeometryStore.epoch()
        GeometryStore.clear()
        assertNull(GeometryStore.withCurrentEpoch(before) { true })
    }

    @Test
    fun reloadEpochStartsEmptyAppendOnlyStore() {
        val before = GeometryStore.epoch()
        GeometryStore.clear()
        assertEquals(before + 1, GeometryStore.epoch())
    }
}
