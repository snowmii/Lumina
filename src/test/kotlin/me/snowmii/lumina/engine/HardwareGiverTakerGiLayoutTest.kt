package me.snowmii.lumina.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class HardwareGiverTakerGiLayoutTest {
	@Test
	fun primaryTableLayoutMatchesShaderContract() {
		assertEquals(4_096, HardwareGiverTakerGiLayout.PRIMARY_CAPACITY)
		assertEquals(64, HardwareGiverTakerGiLayout.SOURCE_STRIDE_BYTES)
		assertEquals(4_096L * 64L, HardwareGiverTakerGiLayout.PRIMARY_TABLE_BYTES)
		assertEquals(128, HardwareGiverTakerGiLayout.CONTROL_DEBUG_BYTES)
		assertEquals(8, HardwareGiverTakerGiLayout.PRIMARY_PROBE_COUNT)
		assertEquals(19, HardwareGiverTakerGiLayout.ACCUMULATION_BINDING)
		assertEquals(20, HardwareGiverTakerGiLayout.SOURCE_CHANGES_BINDING)
		assertEquals(21, HardwareGiverTakerGiLayout.PRIMARY_OPTICAL_BINDING)
		assertEquals(22, HardwareGiverTakerGiLayout.SECTION_HASH_BINDING)
		assertEquals(23, HardwareGiverTakerGiLayout.DESCRIPTOR_COUNT)
		assertEquals(setOf(14, 15, 16, 17, 18, 19, 20, 22), HardwareGiverTakerGiLayout.STORAGE_BINDINGS)
		listOf(
			HardwareGiverTakerGiLayout.SOURCE_SECTION_KEY_OFFSET,
			HardwareGiverTakerGiLayout.SOURCE_TRIANGLE_KEY_OFFSET,
			HardwareGiverTakerGiLayout.SOURCE_GEOMETRY_INFO_OFFSET,
			HardwareGiverTakerGiLayout.SOURCE_RADIANCE_OFFSET,
		).forEach { assertEquals(0, it % 16) }
	}

	@Test
	fun maintenanceStateConstantsAreDistinct() {
		assertNotEquals(HardwareGiverTakerGiLayout.STATE_EMPTY, HardwareGiverTakerGiLayout.STATE_WRITING)
		assertNotEquals(HardwareGiverTakerGiLayout.STATE_WRITING, HardwareGiverTakerGiLayout.STATE_VALID)
	}
}
