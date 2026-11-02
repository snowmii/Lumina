package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.vk.prepareReadback
import me.snowmii.lumina.vk.readbackMemoryProperties
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.lwjgl.vulkan.VK10
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class TakerProfilerTest {
    @Test
    fun failedReadbackInitializationReleasesReplacementAndPreservesFailure() {
        val replacement = Any()
        val original = IllegalStateException("map failure")
        val cleanup = IllegalStateException("cleanup failure")
        val released = ArrayList<Any>()
        val thrown = assertFailsWith<IllegalStateException> {
            prepareReadback(replacement, { throw original }, {
                released.add(it)
                throw cleanup
            })
        }
        assertEquals(listOf(replacement), released)
        assertSame(original, thrown)
        assertEquals(listOf(cleanup), thrown.suppressed.toList())
        assertEquals("ready", prepareReadback(replacement, { "ready" }, { error("Released live replacement") }))
    }

    @Test
    fun cachedReadbackAlwaysRequiresHostVisibilityAndCoherence() {
        val coherent = VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT
        val cached = coherent or VK10.VK_MEMORY_PROPERTY_HOST_CACHED_BIT
        assertEquals(cached, readbackMemoryProperties(intArrayOf(coherent, cached)))
        assertEquals(coherent, readbackMemoryProperties(intArrayOf(coherent)))
        assertEquals(coherent, readbackMemoryProperties(intArrayOf(
            VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK10.VK_MEMORY_PROPERTY_HOST_CACHED_BIT,
        )))
    }

    @Test
    fun contiguousDecodePreservesUnsignedCountersFrameIdentityAndStageOrder() {
        for (order in listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
            val bytes = ByteBuffer.allocate(3 * TAKER_PROFILE_RECORDS * 16).order(order)
            for (tile in 0..2) for (stage in 0 until TAKER_PROFILE_RECORDS) {
                val offset = (tile * TAKER_PROFILE_RECORDS + stage) * 16
                bytes.putInt(offset, if (tile == 0) -1 else stage + tile)
                bytes.putInt(offset + 4, tile + 1)
                bytes.putInt(offset + 8, if (tile == 0) -1 else stage + tile)
            }
            bytes.position(7)
            val sample = decodeTakerSample(1234, 65, 33, bytes)
            assertEquals(1234L, sample.frame)
            assertEquals(65, sample.width)
            assertEquals(33, sample.height)
            assertEquals(TAKER_PROFILE_RECORDS, sample.stages.size)
            for (stage in 0 until TAKER_PROFILE_RECORDS) {
                val sum = 0xffffffffL + stage * 2 + 3
                assertEquals(sum + (6L shl 32), sample.stages[stage].ticks)
                assertEquals(sum, sample.stages[stage].calls)
            }
            assertEquals("Primary G-buffer decode", sample.stages.first().name)
            assertEquals("NEE-AT evaluation (inclusive)", sample.stages[9].name)
            assertEquals("  Shadow query (inclusive)", sample.stages[12].name)
            assertEquals("NEE request store", sample.stages[19].name)
            assertEquals("PROBE requests warp mean x100", sample.stages.last().name)
            assertEquals(7, bytes.position())
        }
    }

    @Test
    fun rejectsIncompleteTilesAndAllowsEmptyReadback() {
        assertFailsWith<IllegalArgumentException> { decodeTakerSample(1, 1, 1, ByteBuffer.allocate(16)) }
        val sample = decodeTakerSample(2, 0, 0, ByteBuffer.allocate(0))
        assertEquals(List(TAKER_PROFILE_RECORDS) { 0L }, sample.stages.map { it.ticks })
    }
}
