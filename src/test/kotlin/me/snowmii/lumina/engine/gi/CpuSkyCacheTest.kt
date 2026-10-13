package me.snowmii.lumina.engine.gi

import me.snowmii.lumina.SkylightFrame
import org.joml.Vector3f
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CpuSkyCacheTest {
    @Test
    fun workerPublishesCompleteSnapshotsAndInvalidationRejectsOldWork() {
        CpuSkyCache().use { cache ->
            val day = SkyLighting(0.7f, 1f, 0f)
            val first = awaitSnapshot(cache, day)
            val before = first.data.getFloat(CpuSkyCache.HEADER_BYTES)
            assertSame(first, cache.snapshot(day))
            val night = SkyLighting(-0.7f, 0f, 0.03f)
            val second = awaitSnapshot(cache, night)
            assertNotSame(first, second)
            assertEquals(before, first.data.getFloat(CpuSkyCache.HEADER_BYTES))
            cache.invalidate()
            val next = cache.snapshot(day)
            assertTrue(next == null || next.request.epoch != first.request.epoch)
            val rebuilt = awaitSnapshot(cache, day)
            assertNotEquals(first.request.epoch, rebuilt.request.epoch)
            assertFinite(rebuilt.data)
        }
    }

    @Test
    fun cacheRetainsHdrNightPrecisionAndDarkDimensions() {
        val day = requireNotNull(CpuSkyCache.calculate(SkyLighting(0.7f, 1f, 0f)))
        assertTrue(day.isReadOnly)
        assertEquals(CpuSkyCache.BYTE_SIZE, day.remaining())
        assertEquals(CpuSkyCache.WIDTH, day.getInt(0))
        assertEquals(CpuSkyCache.HEIGHT, day.getInt(4))
        val zenith = 16 + (CpuSkyCache.HEIGHT - 1) * CpuSkyCache.WIDTH * 16
        assertTrue(day.getFloat(zenith + 8) > day.getFloat(zenith))
        val night = requireNotNull(CpuSkyCache.calculate(SkyLighting(-0.7f, 0f, 0.03f)))
        assertTrue(night.getFloat(zenith) > 0f)
        assertTrue(night.getFloat(zenith) < day.getFloat(zenith))
        val dark = requireNotNull(CpuSkyCache.calculate(SkyLighting(1f, 0f, 0f)))
        for (offset in 16 until dark.limit() step 4) assertEquals(0f, dark.getFloat(offset))
        assertFinite(day)
        assertFinite(night)
    }

    @Test
    fun lightingKeyCopiesMutableInputsAndIgnoresAzimuthAndDiskSize() {
        val direction = Vector3f(0.8f, 0.6f, 0f)
        val frame = SkylightFrame(direction, 1f, 0.03f, 0.00465f)
        val key = SkyLighting.from(frame)
        direction.set(0f, 0.6f, 0.8f)
        assertEquals(key, SkyLighting.from(frame.copy(diskAngularRadiusRadians = 0.1f)))
        direction.y = 0.5f
        assertNotEquals(key, SkyLighting.from(frame))
        assertNotEquals(key, key.copy(sun = 0.5f))
    }

    @Test
    fun exportsCpuTablesForProductionShaderComparison() {
        val directory = Path.of("build/reports/sky-cache")
        Files.createDirectories(directory)
        for (degrees in listOf(-90, -6, -3, 0, 3, 45, 90)) {
            val elevation = sin(Math.toRadians(degrees.toDouble())).toFloat()
            val data = requireNotNull(CpuSkyCache.calculate(SkyLighting(elevation, 1f, 0.03f)))
            assertFinite(data)
            Files.newByteChannel(directory.resolve("$degrees.bin"), java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.TRUNCATE_EXISTING, java.nio.file.StandardOpenOption.WRITE).use {
                val bytes = data.duplicate()
                while (bytes.hasRemaining()) it.write(bytes)
            }
        }
    }

    private fun assertFinite(data: ByteBuffer) {
        for (offset in 16 until data.limit() step 4) {
            val value = data.getFloat(offset)
            assertTrue(value.isFinite() && value >= 0f, "Invalid radiance at byte $offset: $value")
        }
    }

    private fun awaitSnapshot(cache: CpuSkyCache, lighting: SkyLighting): SkyCacheSnapshot {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            val snapshot = cache.snapshot(lighting)
            if (snapshot != null && snapshot.request.lighting == lighting) return snapshot
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1))
        }
        error("Sky worker did not publish $lighting")
    }
}
