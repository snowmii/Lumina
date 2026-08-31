package me.snowmii.lumina.engine

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

class HardwareGiverTakerGiLayoutTest {
	@Test
	fun primaryTableLayoutMatchesShaderContract() {
		assertEquals(4_096, HardwareGiverTakerGiLayout.PRIMARY_CAPACITY)
		assertEquals(64, HardwareGiverTakerGiLayout.SOURCE_STRIDE_BYTES)
		assertEquals(4_096L * 64L, HardwareGiverTakerGiLayout.PRIMARY_TABLE_BYTES)
		assertEquals(192, HardwareGiverTakerGiLayout.CONTROL_DEBUG_BYTES)
		assertEquals(8, HardwareGiverTakerGiLayout.PRIMARY_PROBE_COUNT)
		assertEquals(19, HardwareGiverTakerGiLayout.ACCUMULATION_BINDING)
		assertEquals(20, HardwareGiverTakerGiLayout.SOURCE_CHANGES_BINDING)
		assertEquals(21, HardwareGiverTakerGiLayout.PRIMARY_OPTICAL_BINDING)
		assertEquals(22, HardwareGiverTakerGiLayout.DESCRIPTOR_COUNT)
		assertEquals(setOf(14, 15, 16, 17, 18, 19, 20), HardwareGiverTakerGiLayout.STORAGE_BINDINGS)
		listOf(
			HardwareGiverTakerGiLayout.SOURCE_SECTION_KEY_OFFSET,
			HardwareGiverTakerGiLayout.SOURCE_TRIANGLE_KEY_OFFSET,
			HardwareGiverTakerGiLayout.SOURCE_GEOMETRY_INFO_OFFSET,
			HardwareGiverTakerGiLayout.SOURCE_RADIANCE_OFFSET,
		).forEach { assertEquals(0, it % 16) }
	}

	@Test
	fun shaderStoresOnlyTrianglePrimarySources() {
		val glsl = resource("/assets/lumina/shaders/include/giver_taker_gi.glsl")
		assertContains(glsl, "#define LUMINA_SOURCE_STRIDE_BYTES 64u")
		assertContains(glsl, "struct LuminaPrimarySource")
		assertContains(glsl, "uvec4 triangleKey")
		assertContains(glsl, "uint geometryIndex")
		assertContains(glsl, "uint packedPrimitiveRef")
		assertContains(glsl, "binding = 14")
		assertContains(glsl, "binding = 15")
		val taker = resource("/assets/lumina/shaders/taker_gi_hw.comp")
		val giver = resource("/assets/lumina/shaders/giver_gi_hw.comp")
		val bsdf = resource("/assets/lumina/shaders/include/bsdf.glsl")
		assertContains(taker, "binding = 21")
		assertContains(taker, "luminaRayQueryNearestMaterial")
		assertContains(taker, "luminaSampleDielectric")
		assertContains(taker, "luminaBeerLambert")
		assertContains(taker, "if (!dielectric.valid)")
		assertContains(giver, "if (!dielectric.valid)")
		assertContains(taker, "emitted = luminaDirectBrightness(path.texel, path.lightLevel")
		assertContains(giver, "emitted = luminaDirectBrightness(path.texel, path.lightLevel")
		assertContains(taker, "bool hollowGlass = samplingInfo.w != 0")
		assertContains(taker, "for (int queryStep = 0; queryStep < 16; ++queryStep)")
		assertContains(taker, "if (pathLength >= maxBounces")
		assertContains(giver, "bool hollowGlass = samplingInfo.w != 0")
		assertContains(bsdf, "luminaSampleThinDielectric")
		assertContains(bsdf, "const float volumeDensity = 1.0")
		assertContains(bsdf, "2.0 * interfaceReflectance / (1.0 + interfaceReflectance)")
		assertFalse(bsdf.contains("reflectionProbability = 1.0 - transmittance"))
		assertFalse(glsl.contains("LuminaSecondaryGiverPoint"))
		assertFalse(glsl.contains("giverRead"))
		assertFalse(glsl.contains("giverWrite"))
	}

	@Test
	fun giverSamplesTriangleAndCosineHemisphere() {
		val giver = resource("/assets/lumina/shaders/giver_gi_hw.comp")
		assertContains(giver, "sourceTrianglePoint")
		assertContains(giver, "tableIndex >= uint(geometry.length())")
		assertContains(giver, "info.revision != source.geometryInfo.z")
		assertContains(giver, "physicalPrimitive - info.primitiveRefBase >= info.primitiveCount")
		assertContains(giver, "sqrt(random.x)")
		assertContains(giver, "luminaSampleCosineHemisphere")
		assertContains(giver, "traceParams.w")
		assertContains(giver, "controlDebug.accumulation.w")
		assertContains(giver, "imageSize(outputColor)")
		assertContains(giver, "pixel.y * outputSize.x + pixel.x")
		assertContains(giver, "for (int queryStep = 0; queryStep < 16; ++queryStep)")
		assertContains(giver, "int scatterDepth = 0")
		assertFalse(giver.contains("luminaAppendSecondaryGiver"))
	}

	@Test
	fun sharedRayWalkerKeepsAcceptedNearest16EventDesign() {
		val query = resource("/assets/lumina/shaders/include/rt_query.glsl")
		assertContains(query, "#define LUMINA_PATH_MAX_EVENTS 16")
		assertContains(query, "if (hitT >= blockerT)")
		assertContains(query, "rayQueryConfirmIntersectionEXT(query)")
		assertContains(query, "} else if (hitT < eventT[eventCount - 1])")
		assertContains(query, "if (!bright && !opaque && !transmits)")
		assertContains(query, "transmits ? luminaTranslucentTransmission(texel) : vec3(1.0)")
		assertContains(query, "eventPhysicalPrimitive[kept] = eventPhysicalPrimitive[i]")
		assertContains(query, "result.emissiveRadiance += throughput * eventLi[i]")
		assertContains(query, "if (eventOpaque[i])")
	}

	@Test
	fun directSunLeavesDielectricPrimaryToSampledTransport() {
		val sun = resource("/assets/lumina/shaders/sun_visibility_gi_hw.comp")
		assertContains(sun, "binding = 21")
		assertContains(sun, "texture(primaryOpticalTex, uv).x > 0.5")
	}

	@Test
	fun materialWalkerReturnsFinalCommittedOpaqueOrTranslucentSurface() {
		val query = resource("/assets/lumina/shaders/include/rt_query.glsl")
		val taker = resource("/assets/lumina/shaders/taker_gi_hw.comp")
		assertContains(query, "rayQueryGetIntersectionTypeEXT(query, true)")
		assertContains(query, "luminaTriangleAttrIndex(query, true)")
		assertContains(query, "result = luminaMakeBounceHit(worldOrigin, direction, hitT")
		assertContains(query, "result.translucentLayer = luminaAttrTranslucentLayer(attr)")
		assertFalse(taker.contains("vec3 skyThroughput = segment"))
	}

	@Test
	fun maintenanceInvalidatesOnlyPrimaryTables() {
		val maintenance = resource("/assets/lumina/shaders/maintain_gi_hw.comp")
		assertContains(maintenance, "invalidatePrimary(slot)")
		assertContains(maintenance, "invalidatePrimaryWrite(slot)")
		assertFalse(maintenance.contains("invalidateGiver"))
		assertNotEquals(HardwareGiverTakerGiLayout.STATE_EMPTY, HardwareGiverTakerGiLayout.STATE_WRITING)
		assertNotEquals(HardwareGiverTakerGiLayout.STATE_WRITING, HardwareGiverTakerGiLayout.STATE_VALID)
	}

	@Test
	fun readbackUsesPrimaryTransportWordIndices() {
		val words = IntArray(HardwareGiverTakerGiLayout.CONTROL_DEBUG_BYTES / Int.SIZE_BYTES)
		words[15] = 11
		words[8] = 14
		words[10] = 18
		words[11] = 19
		words[24] = 20
		words[25] = 21
		words[28] = 22
		words[26] = 23
		words[27] = 24
		words[30] = 25
		words[29] = 26
		words[17] = 27
		words[12] = 1
		words[13] = 2
		words[14] = 3
		val snapshot = HardwareGiverTakerGiHostCounters().also { it.read(words) }.snapshot()
		assertEquals(11, snapshot.activeSources)
		assertEquals(14, snapshot.takersDispatched)
		assertEquals(18, snapshot.giverAttempted)
		assertEquals(19, snapshot.giverValid)
		assertEquals(20, snapshot.giverHits)
		assertEquals(21, snapshot.giverVisible)
		assertEquals(22, snapshot.giverWrites)
		assertEquals(23, snapshot.giverSourceHits)
		assertEquals(24, snapshot.giverSkyMisses)
		assertEquals(25, snapshot.giverBounces)
		assertEquals(26, snapshot.casRetries)
		assertEquals(27, snapshot.primaryCollisions)
		assertEquals(6, snapshot.discoveries)
	}

	@Test
	fun readbackIncludesTakerProbeWords() {
		val words = IntArray(HardwareGiverTakerGiLayout.CONTROL_DEBUG_BYTES / Int.SIZE_BYTES)
		for (stage in 0 until HardwareGiverTakerGiLayout.TAKER_PROBE_STAGE_COUNT) {
			words[HardwareGiverTakerGiLayout.CONTROL_TAKER_PROBE_START_WORD + stage] = 101 + stage
		}
		words[HardwareGiverTakerGiLayout.CONTROL_TAKER_PROBE_SAMPLES_WORD] = 109
		val snapshot = HardwareGiverTakerGiHostCounters().also { it.read(words) }.snapshot()
		assertEquals(109L, snapshot.takerProbe.samples)
		assertEquals(101L, snapshot.takerProbe.setupTicks)
		assertEquals(104L, snapshot.takerProbe.rayQueryTicks)
		assertEquals(108L, snapshot.takerProbe.resolutionTicks)
	}

	private fun resource(path: String): String = requireNotNull(javaClass.getResourceAsStream(path))
		.bufferedReader().use { it.readText() }
}
