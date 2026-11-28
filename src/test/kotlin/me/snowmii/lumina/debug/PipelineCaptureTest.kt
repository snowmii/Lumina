package me.snowmii.lumina.debug

import com.google.gson.JsonParser
import me.snowmii.lumina.engine.gi.TAKER_PROFILE_RECORDS
import me.snowmii.lumina.engine.gi.decodeTakerSample
import me.snowmii.lumina.vk.Profiler.ProfileLabel
import me.snowmii.lumina.vk.Profiler.ProfileSnapshot
import me.snowmii.lumina.vk.Profiler.ProfileSpan
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PipelineCaptureTest {
    @Test
    fun savesPartialCaptureOnWorldExitOnlyOnce() = withCaptureDirectory { directory ->
        val capture = PipelineCapture(directory, 3, 0, delayNanos = 0)
        capture.finishOnWorldExit()
        assertTrue(capture.isActive)
        capture.accept(giSnapshot(1)) { begin, end -> end - begin }
        assertEquals("Recording: 1 / 3 frames", capture.status())
        capture.finishOnWorldExit()
        val writer = requireNotNull(capture.finish("Client stopped"))
        writer.join(10_000)
        assertTrue(!writer.isAlive)
        assertTrue(!capture.isActive)
        val report = readCapture(directory)
        assertEquals(false, report["complete"].asBoolean)
        assertEquals(3, report["requestedFrames"].asInt)
        assertEquals(1, report["frames"].asJsonArray.size())
        assertTrue(report["completionReason"].asString.contains("World left"))
        assertTrue(capture.status().startsWith("Saved incomplete capture:"))
    }

    @Test
    fun showsDelayAndWarmupAndExportsReasonWhenStoppedEarly() = withCaptureDirectory { directory ->
        var now = 0L
        val capture = PipelineCapture(directory, 3, 2, delayNanos = 5_000_000_000L, nanoTime = { now })
        capture.accept(giSnapshot(1)) { begin, end -> end - begin }
        assertEquals("Settling: 5s remaining", capture.status())
        now = 5_000_000_000L
        capture.accept(giSnapshot(2)) { begin, end -> end - begin }
        assertEquals("Warmup: 1 / 2 world frames", capture.status())
        requireNotNull(capture.finish("Client stopped")).join(10_000)
        val report = readCapture(directory)
        assertEquals(0, report["frames"].asJsonArray.size())
        assertTrue(report["completionReason"].asString.contains("Warmup: 1 / 2"))
        assertEquals(false, report["complete"].asBoolean)
    }

    @Test
    fun automaticallySavesAtTargetAndPreservesTakerSamples() = withCaptureDirectory { directory ->
        val capture = PipelineCapture(directory, 2, 0, delayNanos = 0)
        val accel = AccelCaptureStats(tlasMetadataBytes = 1024L, entCaptured = 12, beCaptured = 4)
        val spanExportThread = AtomicReference<Thread>()
        val elapsed: (Long, Long) -> Long = { begin, end ->
            spanExportThread.set(Thread.currentThread())
            end - begin
        }
        capture.recordAccel(1, accel)
        capture.recordFrameAlloc(1, 65_536L)
        capture.recordTaker(TakerSample(1, 32, 32, listOf(TakerStage("query", 100, 1))))
        capture.accept(giSnapshot(1), elapsed)
        assertEquals(null, spanExportThread.get())
        capture.recordFeatureOwner("Ent:ArmorStand", captured = true, changed = true, settled = false,
            unsettleable = true, captureNanos = 50_000L, allocBytes = 4096L)
        capture.accept(giSnapshot(2), elapsed)
        val writer = requireNotNull(capture.finish())
        writer.join(10_000)
        assertEquals(writer, spanExportThread.get())
        val report = readCapture(directory)
        assertEquals(true, report["complete"].asBoolean)
        val frame = report["frames"].asJsonArray[0].asJsonObject
        val frameAccel = frame["accel"].asJsonObject
        assertEquals(accel.tlasMetadataBytes, frameAccel["tlasMetadataBytes"].asLong)
        assertEquals(12, frameAccel["entCaptured"].asInt)
        assertEquals(65_536L, frameAccel["rtAllocTotalBytes"].asLong)
        val breakdown = report["featureBreakdown"].asJsonArray.single().asJsonObject
        assertEquals("Ent:ArmorStand", breakdown["name"].asString)
        assertEquals(1L, breakdown["unsettleable"].asLong)
        assertEquals(4096L, breakdown["allocBytes"].asLong)
        assertEquals(1, report["taker"].asJsonArray.size())
        assertTrue(capture.status().startsWith("Saved:"))
    }

    @Test
    fun shutdownWithoutGiStillExportsAnExplanation() = withCaptureDirectory { directory ->
        val capture = PipelineCapture(directory, 1, 0, delayNanos = 0)
        requireNotNull(capture.finish("Client stopped")).join(10_000)
        val report = readCapture(directory)
        assertTrue(report["completionReason"].asString.contains("Waiting for world frames"))
        assertEquals(0, report["frames"].asJsonArray.size())
    }

    @Test
    fun exposesExportFailureInsteadOfReportingSuccess() = withCaptureDirectory { directory ->
        val blockedDirectory = Files.writeString(directory.resolve("not-a-directory"), "occupied")
        val capture = PipelineCapture(blockedDirectory, 1, 0, delayNanos = 0)
        requireNotNull(capture.finish("Client stopped")).join(10_000)
        assertTrue(capture.status().startsWith("Save failed:"))
    }

    @Test
    fun skipsMenusAndRecordsTheFirstWorldFrameBeforeGiIsReady() = withCaptureDirectory { directory ->
        val capture = PipelineCapture(directory, 2, 0, delayNanos = 0)
        fun snapshot(frame: Long, vararg stages: String) = ProfileSnapshot(frame, 1.0,
            stages.mapIndexed { index, stage ->
                ProfileSpan(frame * 10 + index, frame, ProfileLabel(index, stage),
                    ProfileSpan.Domain.GPU, 1, 0, 100, 1000)
            }, 0, 0)
        capture.accept(snapshot(0, "g-frame")) { begin, end -> end - begin }
        assertEquals("Waiting for world frames (enter a world)", capture.status())
        capture.accept(snapshot(1, "g-frame", "g-world")) { begin, end -> end - begin }
        assertEquals("Recording: 1 / 2 frames", capture.status())
        capture.accept(snapshot(2, "g-frame", "g-world", "g-gi")) { begin, end -> end - begin }
        requireNotNull(capture.finish()).join(10_000)
        val frames = readCapture(directory)["frames"].asJsonArray
        assertEquals(listOf(1L, 2L), frames.map { it.asJsonObject["id"].asLong })
        assertTrue(frames[0].asJsonObject["spans"].asJsonArray.none { it.asJsonObject["name"].asString == "g-gi" })
    }

    private fun giSnapshot(frame: Long) = ProfileSnapshot(frame, 1.0, listOf(
        ProfileSpan(frame, frame, ProfileLabel(1, "g-gi"), ProfileSpan.Domain.GPU, 1, 0, 100, 1000),
    ), 0, 0)

    private fun readCapture(directory: java.nio.file.Path) = Files.list(directory).use { files ->
        val json = files.filter { it.toString().endsWith(".json") }.toList()
        assertEquals(1, json.size)
        JsonParser.parseString(Files.readString(json.single())).asJsonObject
    }

    private fun withCaptureDirectory(action: (java.nio.file.Path) -> Unit) {
        val directory = Files.createTempDirectory("lumina-capture-lifecycle")
        try {
            action(directory)
        } finally {
            Files.list(directory).use { files -> files.forEach { Files.delete(it) } }
            Files.delete(directory)
        }
    }

    @Test
    fun joinsCpuWorkAndWallIntervalsToDelayedGpuFrameIds() {
        val timings = CaptureFrameTimings()
        timings.recordInterval(9, 21_000_000)
        timings.recordInterval(10, 5_000_000)
        timings.recordCpu(listOf(
            ProfileSpan(1, 9, ProfileLabel(1, "frame"), ProfileSpan.Domain.CPU, 1, 0, 100, 18_000_000),
            ProfileSpan(2, 9, ProfileLabel(2, "accel-sync"), ProfileSpan.Domain.CPU, 1, 1, 150, 10_000_000),
            ProfileSpan(3, 10, ProfileLabel(1, "frame"), ProfileSpan.Domain.CPU, 1, 0, 200, 2_000_000),
            ProfileSpan(4, 9, ProfileLabel(3, "g-frame"), ProfileSpan.Domain.GPU, 1, 0, 900, 6_000_000),
        ))
        val older = timings.take(9).export()
        assertEquals(21_000_000L, older.frameIntervalNs)
        assertEquals(2, older.spans.size)
        assertEquals(50L, older.spans[1].offsetNs)
        assertEquals(10_000_000L, older.spans[1].durationNs)
        assertEquals(5_000_000L, timings.take(10).frameIntervalNs)
        assertTrue(timings.take(9).spans.isEmpty())
        for (id in 0L..256L) timings.recordInterval(id, id + 1)
        assertEquals(null, timings.take(0).frameIntervalNs)
        assertEquals(257L, timings.take(256).frameIntervalNs)
    }

    @Test
    fun exportsNestedIntervalsWithoutDoubleCountingAndDecodesShaderCounters() {
        val spans = listOf(
            ProfileSpan(1, 9, ProfileLabel(1, "g-frame"), ProfileSpan.Domain.GPU, 1, 0, 100, 1000),
            ProfileSpan(2, 9, ProfileLabel(2, "g-taker"), ProfileSpan.Domain.GPU, 1, 1, 120, 400),
        )
        val frame = captureFrame(9, spans, 2.5).copy(
            settings = GpuCaptureSettings(1707, 960, 4, 1, 128f, rrGuides = false,
                diffuseBounces = 2, neeAt = true, neeCandidates = 4),
            cpu = CaptureCpuFrame(listOf(GpuCaptureSpan(3, 0, "frame", "100", 0, 18_000_000)), 21_000_000),
        )
        assertEquals(50L, frame.spans[1].offsetNs)
        assertEquals(1000L, frame.spans[0].durationNs)
        assertEquals(1L, frame.spans[1].parent)
        val stride = TAKER_PROFILE_RECORDS * 16
        val bytes = ByteBuffer.allocate(stride * 2).order(ByteOrder.nativeOrder())
        bytes.putInt(0, -1).putInt(4, 1).putInt(8, 2)
        bytes.putInt(stride, 10).putInt(stride + 8, 3)
        val sample = decodeTakerSample(9, 64, 32, bytes)
        assertEquals(TAKER_PROFILE_RECORDS, sample.stages.size)
        assertEquals(8_589_934_601L, sample.stages[0].ticks)
        assertEquals(5L, sample.stages[0].calls)
        assertEquals("  Ray query initialize", sample.stages[5].name)
        assertEquals("  Candidate geometry / acceptance", sample.stages[6].name)
        assertEquals("  Confirm intersection", sample.stages[7].name)
        assertEquals("NEE-AT evaluation (inclusive)", sample.stages[9].name)
        assertEquals("    Shadow distant connection (inclusive)", sample.stages[13].name)
        assertEquals(0L, sample.stages.last().ticks)
        val directory = Files.createTempDirectory("lumina-profile-test")
        try {
            val html = writeGpuCapture(directory, GpuCaptureReport("test", 2.5, 0, 0, listOf(frame), listOf(sample)))
            val text = Files.readString(html)
            assertTrue(text.contains("Inside Taker"))
            assertTrue(!text.contains("/*CAPTURE_DATA*/null"))
            Files.list(directory).use { files ->
                val json = files.filter { it.toString().endsWith(".json") }.findFirst().orElseThrow()
                val report = JsonParser.parseString(Files.readString(json)).asJsonObject
                assertEquals(400L, report["frames"].asJsonArray[0].asJsonObject["spans"].asJsonArray[1].asJsonObject["durationNs"].asLong)
                val settings = report["frames"].asJsonArray[0].asJsonObject["settings"].asJsonObject
                assertEquals(2, settings["diffuseBounces"].asInt)
                assertEquals(false, settings["rrGuides"].asBoolean)
                assertEquals(true, settings["neeAt"].asBoolean)
                assertEquals(4, settings["neeCandidates"].asInt)
                val cpu = report["frames"].asJsonArray[0].asJsonObject["cpu"].asJsonObject
                assertEquals(21_000_000L, cpu["frameIntervalNs"].asLong)
                assertEquals(18_000_000L, cpu["spans"].asJsonArray[0].asJsonObject["durationNs"].asLong)
            }
            Files.list(directory).use { files ->
                val csv = files.filter { it.toString().endsWith("-cpu.csv") }.findFirst().orElseThrow()
                assertTrue(Files.readString(csv).contains("9,0,0,frame-interval,0,21000000"))
            }
        } finally {
            Files.list(directory).use { files -> files.forEach { Files.delete(it) } }
            Files.delete(directory)
        }
    }

    @Test
    fun excludesVulkanSyncWaitFromCpuWorkAndMinecraft() {
        val gpuBound = computeCpuFrameWork(
            frameNanos = 7_200_000L,
            luminaNanos = 2_400_000L,
            submitNanos = 2_000_000L,
            submitWaitNanos = 1_810_000L,
            presentNanos = 200_000L,
            acquireNanos = 100_000L,
            limiterNanos = 90_000L,
        )
        assertEquals(2_200_000L, gpuBound.syncWaitNanos)
        assertEquals(5_000_000L, gpuBound.cpuWorkNanos)
        assertEquals(2_600_000L, gpuBound.mcWorkNanos)
        assertEquals(190_000L, gpuBound.submitRecNanos)

        val summary = summarizeCpuWork(
            listOf(
                mapOf(
                    LuminaFrameProfiler.Zone.FRAME.text to 7_200_000L,
                    LuminaFrameProfiler.Zone.LUMINA.text to 2_400_000L,
                    LuminaFrameProfiler.Zone.SUBMIT.text to 2_000_000L,
                    LuminaFrameProfiler.Zone.SUBMIT_WAIT.text to 1_810_000L,
                    LuminaFrameProfiler.Zone.PRESENT.text to 200_000L,
                    LuminaFrameProfiler.Zone.ACQUIRE.text to 100_000L,
                    LuminaFrameProfiler.Zone.LIMITER.text to 90_000L,
                ),
                mapOf(
                    LuminaFrameProfiler.Zone.FRAME.text to 10_000_000L,
                    LuminaFrameProfiler.Zone.LUMINA.text to 3_000_000L,
                    LuminaFrameProfiler.Zone.SUBMIT.text to 2_500_000L,
                    LuminaFrameProfiler.Zone.SUBMIT_WAIT.text to 1_500_000L,
                    LuminaFrameProfiler.Zone.PRESENT.text to 500_000L,
                    LuminaFrameProfiler.Zone.ACQUIRE.text to 200_000L,
                    LuminaFrameProfiler.Zone.LIMITER.text to 800_000L,
                ),
            )
        )
        assertEquals(CpuZoneSummary(6_000_000L, 7_000_000L), summary.cpuWork)
        assertEquals(CpuZoneSummary(3_300_000L, 4_000_000L), summary.mcWork)
        assertEquals(CpuZoneSummary(2_600_000L, 3_000_000L), summary.syncWait)
        assertEquals(CpuZoneSummary(595_000L, 1_000_000L), summary.submitRec)

        val clamped = computeCpuFrameWork(
            frameNanos = 1_000_000L,
            luminaNanos = 2_000_000L,
            submitNanos = 500_000L,
            submitWaitNanos = 1_200_000L,
            presentNanos = 100_000L,
            acquireNanos = 0L,
            limiterNanos = 0L,
        )
        assertEquals(1_300_000L, clamped.syncWaitNanos)
        assertEquals(0L, clamped.cpuWorkNanos)
        assertEquals(0L, clamped.mcWorkNanos)
        assertEquals(0L, clamped.submitRecNanos)

        val empty = summarizeCpuWork(emptyList())
        assertEquals(CpuZoneSummary(0L, 0L), empty.cpuWork)
        assertEquals(CpuZoneSummary(0L, 0L), empty.mcWork)
        assertEquals(CpuZoneSummary(0L, 0L), empty.syncWait)
        assertEquals(CpuZoneSummary(0L, 0L), empty.submitRec)
    }

    @Test
    fun selectsAndFormatsCorrelatedPeakCpuAndGpuFrames() {
        val cpuFrames = mapOf(
            10L to mapOf(
                LuminaFrameProfiler.Zone.FRAME.text to 6_000_000L,
                LuminaFrameProfiler.Zone.SUBMIT_WAIT.text to 2_000_000L,
                LuminaFrameProfiler.Zone.LUMINA.text to 2_000_000L,
            ),
            11L to mapOf(
                LuminaFrameProfiler.Zone.FRAME.text to 10_000_000L,
                LuminaFrameProfiler.Zone.SUBMIT_WAIT.text to 1_000_000L,
                LuminaFrameProfiler.Zone.LUMINA.text to 5_500_000L,
                LuminaFrameProfiler.Zone.EXTRACT.text to 1_200_000L,
                LuminaFrameProfiler.Zone.ACCEL.text to 4_200_000L,
                LuminaFrameProfiler.Zone.BLOCK_ENTITY_CAPTURE.text to 300_000L,
                LuminaFrameProfiler.Zone.ENTITY_CAPTURE.text to 1_800_000L,
                LuminaFrameProfiler.Zone.PARTICLE_CAPTURE.text to 500_000L,
                LuminaFrameProfiler.Zone.ACCEL_BLAS.text to 1_400_000L,
            ),
        )
        val peakCpu = requireNotNull(findPeakCpuFrame(cpuFrames))
        assertEquals(11L, peakCpu.frameId)
        assertEquals(9_000_000L, peakCpu.work.cpuWorkNanos)
        assertEquals(3_500_000L, peakCpu.work.mcWorkNanos)
        val cpuLine = formatPeakCpuLine(
            peakCpu,
            AccelCaptureStats(staticFeatureRebuilt = true, terrainBlases = 3, grownBytes = 512L * 1024L),
        )
        assertTrue(cpuLine.contains("9.000 ms"))
        assertTrue(cpuLine.contains("mc 3.500 [ext 1.200]"))
        assertTrue(cpuLine.contains("rt 5.500 [accel 4.200: be 0.300/ent 1.800/part 0.500/blas 1.400]"))
        assertTrue(cpuLine.contains("[static-blas, terrain:3, grow:512KB]"))

        val gpuFrames = mapOf(
            10L to mapOf(LuminaFrameProfiler.Zone.GPU_FRAME.text to 8_000_000L),
            11L to mapOf(
                LuminaFrameProfiler.Zone.GPU_FRAME.text to 13_276_000L,
                LuminaFrameProfiler.Zone.GPU_GI.text to 10_048_000L,
                LuminaFrameProfiler.Zone.GPU_GI_PREP.text to 1_100_000L,
                LuminaFrameProfiler.Zone.GPU_NEE_AT.text to 1_569_000L,
                "g-wave-camera" to 420_000L,
                "g-wave-primary" to 1_250_000L,
                "g-wave-indirect" to 3_400_000L,
                LuminaFrameProfiler.Zone.GPU_ACCEL.text to 2_202_000L,
                "g-dlss-total" to 1_026_000L,
            ),
        )
        val peakGpu = requireNotNull(findPeakGpuFrame(gpuFrames))
        assertEquals(11L, peakGpu.frameId)
        assertEquals(13_276_000L, peakGpu.frameNanos)
        val gpuLine = formatPeakGpuLine(peakGpu)
        assertTrue(gpuLine.contains("13.276 ms"))
        assertTrue(gpuLine.contains("gi 10.048 [prep 1.100, nee 1.569, cam 0.420, pri 1.250, ind 3.400]"))
        assertTrue(gpuLine.contains("as 2.202, dlss 1.026"))
    }
}
