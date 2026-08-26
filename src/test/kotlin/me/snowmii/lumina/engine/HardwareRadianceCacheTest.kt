package me.snowmii.lumina.engine

import kotlin.test.Test
import kotlin.test.assertEquals

class HardwareRadianceCacheTest {
	@Test
	fun hostStrideMatchesFourStd430Vectors() {
		assertEquals(4 * 16, HardwareRadianceCache.ENTRY_BYTES)
	}
}
