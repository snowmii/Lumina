package me.snowmii.lumina

import me.snowmii.vklib.api.ProfileHistory
import me.snowmii.vklib.api.ProfileLabel
import me.snowmii.vklib.api.ProfileSpan
import me.snowmii.vklib.api.Profiler
import me.snowmii.vklib.api.VulkanContextListeners
import java.time.Duration
import java.util.Locale
import org.slf4j.LoggerFactory

/** Shared render profiler. Capture stays engine-free in vk-lib; this is Minecraft lifecycle/display glue. */
object LuminaFrameProfiler {
	enum class Zone(val text: String) {
		FRAME("frame"), UPDATE("update"), EXTRACT("extract"), RENDER("render"),
		WORLD("world"), LUMINA("lumina"), TARGETS("targets"), BLIT("blit"),
		UPLOAD("upload"), ACCEL_RETIRE("accel-retire"), SETUP("setup"), DLSS("dlss"),
		IDLE("idle"), ACCEL("accel"), ACCEL_SELECT("accel-select"),
		ACCEL_WAIT("accel-wait"), ACCEL_SYNC("accel-sync"), ACCEL_BLAS("accel-blas"), ACCEL_MESH("accel-mesh"),
		ACCEL_UPLOAD("accel-upload"),
		ACCEL_RECORD("accel-record"), ACCEL_TLAS("accel-tlas"),
		ACCEL_COMMIT("accel-commit"), GI("gi"), COMPOSITE("composite"), READBACK("readback"),
		GPU_ACCEL_BLAS("g-accel-blas"), GPU_ACCEL_METADATA("g-accel-meta"), GPU_ACCEL_TLAS("g-accel-tlas"),
		GPU_MAINTAIN("g-maintain"), GPU_SUN("g-sun"), GPU_GIVER("g-giver"), GPU_TAKER("g-taker"),
		GPU_RESOLVE("g-resolve"), GPU_COPY("g-copy"),
	}

	private val logger = LoggerFactory.getLogger("lumina-profiler")
	private val history = ProfileHistory(Duration.ofSeconds(3))
	private val cpuFrames = java.util.ArrayDeque<CpuFrameEntry>()
	@Volatile private var state: State? = null
	private var frame = 0L
	private var frameCpu: Profiler.Scope? = null
	private var worldCpu: Profiler.Scope? = null
	private var updateCpu: Profiler.Scope? = null
	private var extractCpu: Profiler.Scope? = null
	private var renderCpu: Profiler.Scope? = null

	fun install() {
		VulkanContextListeners.onRegistered { context ->
			val previous = state
			state = null
			frameCpu = null; worldCpu = null
			updateCpu = null; extractCpu = null; renderCpu = null
			cpuFrames.clear()
			runCatching { previous?.profiler?.close() }
			runCatching {
				val profiler = Profiler.create(context, Profiler.Config(256))
				state = State(profiler, Zone.entries.associateWith { profiler.label(it.text) })
			}.onFailure { logger.warn("Frame profiler unavailable", it) }
		}
	}

	@JvmStatic
	fun beginFrame() {
		val active = state ?: return
		active.profiler.beginFrame(frame++)
		val snapshot = active.profiler.snapshot()
		history.add(snapshot)
		recordCpuFrames(snapshot.spans())
		frameCpu = active.profiler.cpu(active.label(Zone.FRAME))
	}

	@JvmStatic
	fun endFrame() {
		frameCpu?.close(); frameCpu = null
	}

	@JvmStatic fun beginUpdate() { updateCpu = cpu(Zone.UPDATE) }
	@JvmStatic fun endUpdate() { updateCpu?.close(); updateCpu = null }
	@JvmStatic fun beginExtract() { extractCpu = cpu(Zone.EXTRACT) }
	@JvmStatic fun endExtract() { extractCpu?.close(); extractCpu = null }
	@JvmStatic fun beginRender() { renderCpu = cpu(Zone.RENDER) }
	@JvmStatic fun endRender() { renderCpu?.close(); renderCpu = null }

	@JvmStatic
	fun beginWorld() {
		val active = state ?: return
		worldCpu = active.profiler.cpu(active.label(Zone.WORLD))
	}

	@JvmStatic
	fun endWorld() {
		worldCpu?.close(); worldCpu = null
	}

	fun cpu(zone: Zone): Profiler.Scope = state?.let { it.profiler.cpu(it.label(zone)) } ?: Profiler.Scope {}

	fun gpu(commandBuffer: org.lwjgl.vulkan.VkCommandBuffer, zone: Zone): Profiler.Scope =
		state?.let { it.profiler.gpu(commandBuffer, it.label(zone)) } ?: Profiler.Scope {}

	fun debugLines(): List<String> {
		trimCpuFrames(System.nanoTime())
		val cpu = summarizeCpuFrames(cpuFrames.map { it.spans })
		val gpu = summaries(ProfileSpan.Domain.GPU)
		return listOf(
			formatCpuGroup("L CPU root avg/max-frame", cpu, Zone.FRAME, Zone.UPDATE, Zone.EXTRACT, Zone.RENDER, Zone.WORLD, Zone.LUMINA),
			formatCpuGroup("L CPU render avg/max-frame", cpu, Zone.TARGETS, Zone.BLIT, Zone.UPLOAD, Zone.ACCEL_RETIRE, Zone.SETUP, Zone.GI, Zone.DLSS, Zone.COMPOSITE, Zone.READBACK),
			formatCpuGroup("L CPU accel avg/max-frame", cpu, Zone.ACCEL, Zone.ACCEL_WAIT, Zone.ACCEL_SELECT, Zone.ACCEL_SYNC, Zone.ACCEL_BLAS, Zone.ACCEL_TLAS, Zone.ACCEL_COMMIT),
			formatCpuGroup("L CPU BLAS avg/max-frame", cpu, Zone.ACCEL_MESH, Zone.ACCEL_UPLOAD, Zone.ACCEL_RECORD),
			formatGpuGroup("L GPU accel avg/max", gpu, Zone.GPU_ACCEL_BLAS, Zone.GPU_ACCEL_METADATA, Zone.GPU_ACCEL_TLAS),
			formatGpuGroup("L GPU GI avg/max", gpu, Zone.GPU_MAINTAIN, Zone.GPU_SUN, Zone.GPU_GIVER, Zone.GPU_TAKER, Zone.GPU_RESOLVE, Zone.GPU_COPY),
		)
	}

	private fun recordCpuFrames(spans: List<ProfileSpan>) {
		val now = System.nanoTime()
		spans.asSequence().filter { it.domain() == ProfileSpan.Domain.CPU }.groupBy { it.frame() }
			.values.forEach { cpuFrames.addLast(CpuFrameEntry(now, it)) }
		trimCpuFrames(now)
	}

	private fun trimCpuFrames(now: Long) {
		val cutoff = now - 3_000_000_000L
		while (cpuFrames.peekFirst()?.timestampNanos ?: Long.MAX_VALUE < cutoff) cpuFrames.removeFirst()
	}


	private fun summaries(domain: ProfileSpan.Domain): Map<Zone, ProfileHistory.Summary> {
		val byName = history.summaries(domain, Zone.entries.size).associateBy { it.label().name() }
		return Zone.entries.mapNotNull { zone -> byName[zone.text]?.let { zone to it } }.toMap()
	}

	private fun formatCpuGroup(
		prefix: String,
		values: Map<String, CpuZoneSummary>,
		vararg zones: Zone,
	): String = zones.joinToString(" ", "$prefix: ") { "${it.text} ${cpuValue(values[it.text])}" }

	private fun formatGpuGroup(
		prefix: String,
		values: Map<Zone, ProfileHistory.Summary>,
		vararg zones: Zone,
	): String = zones.joinToString(" ", "$prefix: ") { zone ->
		"${zone.text} ${values[zone]?.let { "${ms(it.meanNanos())}/${ms(it.maxNanos())}" } ?: "-"}"
	}

	private fun cpuValue(summary: CpuZoneSummary?): String =
		summary?.let { "${ms(it.meanNanos)}/${ms(it.maxFrameNanos)}" } ?: "-"

	private fun ms(nanos: Long): String = String.format(Locale.ROOT, "%.1f", nanos / 1_000_000.0)

	private data class CpuFrameEntry(val timestampNanos: Long, val spans: List<ProfileSpan>)

	private data class State(
		val profiler: Profiler,
		val labels: Map<Zone, ProfileLabel>,
	) {
		fun label(zone: Zone): ProfileLabel = labels.getValue(zone)
	}

}
