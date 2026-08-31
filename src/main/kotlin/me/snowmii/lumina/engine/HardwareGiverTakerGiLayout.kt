package me.snowmii.lumina.engine

/** One documented std430 layout shared by primary source registry and shaders. */
internal object HardwareGiverTakerGiLayout {
	const val PRIMARY_CAPACITY = 4_096
	const val SOURCE_STRIDE_BYTES = 64
	const val CONTROL_DEBUG_BYTES = 192
	const val PRIMARY_PROBE_COUNT = 8
	const val ACCUMULATION_STRIDE_BYTES = 16
	const val ACCUMULATION_BINDING = 19
	const val SOURCE_CHANGES_BINDING = 20
	const val PRIMARY_OPTICAL_BINDING = 21
	const val DESCRIPTOR_COUNT = PRIMARY_OPTICAL_BINDING + 1
	const val SOURCE_CHANGE_STRIDE_BYTES = 16
	const val SOURCE_CHANGE_HEADER_BYTES = 16
	const val PRIMARY_TABLE_BYTES: Long = PRIMARY_CAPACITY.toLong() * SOURCE_STRIDE_BYTES
	const val SOURCE_CHANGE_BUFFER_BYTES: Long = SOURCE_CHANGE_HEADER_BYTES.toLong() +
		GIVER_TAKER_SOURCE_CHANGE_CAPACITY.toLong() * SOURCE_CHANGE_STRIDE_BYTES

	// Exact readback indices. Registry/discovery and transport counters are per frame.
	const val CONTROL_ACTIVE_SOURCES_WORD = 15
	const val CONTROL_PRIMARY_COLLISIONS_WORD = 17
	const val CONTROL_GIVER_ATTEMPTS_WORD = 10
	const val CONTROL_GIVER_VALID_WORD = 11
	const val CONTROL_GIVER_HITS_WORD = 24
	const val CONTROL_GIVER_VISIBLE_WORD = 25
	const val CONTROL_GIVER_SOURCE_HITS_WORD = 26
	const val CONTROL_GIVER_SKY_MISSES_WORD = 27
	const val CONTROL_GIVER_WRITES_WORD = 28
	const val CONTROL_CAS_RETRIES_WORD = 29
	const val CONTROL_GIVER_BOUNCES_WORD = 30
	const val CONTROL_TAKER_PROBE_START_WORD = 32
	const val CONTROL_TAKER_PROBE_SAMPLES_WORD = 40
	const val TAKER_PROBE_STAGE_COUNT = 8

	const val SOURCE_SECTION_KEY_OFFSET = 0
	const val SOURCE_TRIANGLE_KEY_OFFSET = 16
	const val SOURCE_GEOMETRY_INFO_OFFSET = 32
	const val SOURCE_RADIANCE_OFFSET = 48

	const val PRIMARY_READ_BINDING = 14
	const val PRIMARY_WRITE_BINDING = 15
	// Descriptor layout remains dense through bindings 20; these holes stay storage-typed.
	const val RESERVED_STORAGE_BINDING_0 = 16
	const val RESERVED_STORAGE_BINDING_1 = 17
	const val CONTROL_DEBUG_BINDING = 18
	val STORAGE_BINDINGS = setOf(
		PRIMARY_READ_BINDING,
		PRIMARY_WRITE_BINDING,
		RESERVED_STORAGE_BINDING_0,
		RESERVED_STORAGE_BINDING_1,
		CONTROL_DEBUG_BINDING,
		ACCUMULATION_BINDING,
		SOURCE_CHANGES_BINDING,
	)

	const val STATE_EMPTY = 0
	const val STATE_WRITING = 1
	const val STATE_VALID = 2

	fun accumulationBytes(width: Int, height: Int): Long {
		require(width > 0 && height > 0) { "accumulation dimensions must be positive" }
		return width.toLong() * height.toLong() * ACCUMULATION_STRIDE_BYTES
	}
}

/** Host mirror of one completed control block. GPU readback happens only on F3. */
internal class HardwareGiverTakerGiHostCounters {
	@Volatile var activeSources = 0; private set
	@Volatile var takersDispatched = 0; private set
	@Volatile var giverAttempted = 0; private set
	@Volatile var giverValid = 0; private set
	@Volatile var giverHits = 0; private set
	@Volatile var giverVisible = 0; private set
	@Volatile var giverWrites = 0; private set
	@Volatile var giverSourceHits = 0; private set
	@Volatile var giverSkyMisses = 0; private set
	@Volatile var giverBounces = 0; private set
	@Volatile var discoveries = 0; private set
	@Volatile var casRetries = 0; private set
	@Volatile var primaryCollisions = 0; private set
	private val takerProbeTicks = LongArray(HardwareGiverTakerGiLayout.TAKER_PROBE_STAGE_COUNT)
	@Volatile private var takerProbeSamples = 0L
	private data class TakerProbeHistoryEntry(val timestampNanos: Long, val snapshot: TakerProbeSnapshot)
	private val takerProbeHistory = java.util.ArrayDeque<TakerProbeHistoryEntry>()
	private var rollingTakerProbe = TakerProbeSnapshot()

	fun recordTakerDispatch(count: Int) { takersDispatched = count }

	fun read(words: IntArray) {
		require(words.size >= 32)
		activeSources = words[HardwareGiverTakerGiLayout.CONTROL_ACTIVE_SOURCES_WORD]
		discoveries = words[12] + words[13] + words[14]
		takersDispatched = words[8]
		giverAttempted = words[HardwareGiverTakerGiLayout.CONTROL_GIVER_ATTEMPTS_WORD]
		giverValid = words[HardwareGiverTakerGiLayout.CONTROL_GIVER_VALID_WORD]
		giverHits = words[HardwareGiverTakerGiLayout.CONTROL_GIVER_HITS_WORD]
		giverVisible = words[HardwareGiverTakerGiLayout.CONTROL_GIVER_VISIBLE_WORD]
		giverWrites = words[HardwareGiverTakerGiLayout.CONTROL_GIVER_WRITES_WORD]
		giverSourceHits = words[HardwareGiverTakerGiLayout.CONTROL_GIVER_SOURCE_HITS_WORD]
		giverSkyMisses = words[HardwareGiverTakerGiLayout.CONTROL_GIVER_SKY_MISSES_WORD]
		giverBounces = words[HardwareGiverTakerGiLayout.CONTROL_GIVER_BOUNCES_WORD]
		casRetries = words[HardwareGiverTakerGiLayout.CONTROL_CAS_RETRIES_WORD]
		primaryCollisions = words[HardwareGiverTakerGiLayout.CONTROL_PRIMARY_COLLISIONS_WORD]
		if (words.size > HardwareGiverTakerGiLayout.CONTROL_TAKER_PROBE_SAMPLES_WORD) {
			takerProbeSamples = words[HardwareGiverTakerGiLayout.CONTROL_TAKER_PROBE_SAMPLES_WORD].toUInt().toLong()
			for (stage in takerProbeTicks.indices) {
				takerProbeTicks[stage] = words[HardwareGiverTakerGiLayout.CONTROL_TAKER_PROBE_START_WORD + stage].toUInt().toLong()
			}
			recordTakerProbeSample()
		}
	}

	fun invalidate() {
		activeSources = 0; takersDispatched = 0; giverAttempted = 0; giverValid = 0
		giverHits = 0; giverVisible = 0; giverWrites = 0; giverSourceHits = 0
		giverSkyMisses = 0; giverBounces = 0; discoveries = 0; casRetries = 0; primaryCollisions = 0
		takerProbeTicks.fill(0L); takerProbeSamples = 0L; takerProbeHistory.clear(); rollingTakerProbe = TakerProbeSnapshot()
	}

	fun snapshot(): HardwareGiverTakerGiDebugSnapshot = HardwareGiverTakerGiDebugSnapshot(
		activeSources, takersDispatched, giverAttempted, giverValid, giverHits, giverVisible,
		giverWrites, giverSourceHits, giverSkyMisses, giverBounces, discoveries, casRetries,
		primaryCollisions, rollingTakerProbe,
	)

	private fun recordTakerProbeSample() {
		val now = System.nanoTime()
		takerProbeHistory.addLast(TakerProbeHistoryEntry(now, TakerProbeSnapshot(
			samples = takerProbeSamples, setupTicks = takerProbeTicks[0], directTicks = takerProbeTicks[1],
			primaryBsdfTicks = takerProbeTicks[2], rayQueryTicks = takerProbeTicks[3],
			sourceRegistrationTicks = takerProbeTicks[4], reservedTicks = takerProbeTicks[5],
			bounceTicks = takerProbeTicks[6], resolutionTicks = takerProbeTicks[7],
		)))
		val cutoff = now - 3_000_000_000L
		while (takerProbeHistory.peekFirst()?.timestampNanos ?: Long.MAX_VALUE < cutoff) takerProbeHistory.removeFirst()
		val latest = takerProbeHistory.peekLast()?.snapshot ?: TakerProbeSnapshot()
		rollingTakerProbe = TakerProbeSnapshot(
			latest.samples,
			takerProbeHistory.maxOf { it.snapshot.setupTicks }, takerProbeHistory.maxOf { it.snapshot.directTicks },
			takerProbeHistory.maxOf { it.snapshot.primaryBsdfTicks }, takerProbeHistory.maxOf { it.snapshot.rayQueryTicks },
			takerProbeHistory.maxOf { it.snapshot.sourceRegistrationTicks }, takerProbeHistory.maxOf { it.snapshot.reservedTicks },
			takerProbeHistory.maxOf { it.snapshot.bounceTicks }, takerProbeHistory.maxOf { it.snapshot.resolutionTicks },
		)
	}

}

data class HardwareGiverTakerGiDebugSnapshot(
	val activeSources: Int = 0,
	val takersDispatched: Int = 0,
	val giverAttempted: Int = 0,
	val giverValid: Int = 0,
	val giverHits: Int = 0,
	val giverVisible: Int = 0,
	val giverWrites: Int = 0,
	val giverSourceHits: Int = 0,
	val giverSkyMisses: Int = 0,
	val giverBounces: Int = 0,
	val discoveries: Int = 0,
	val casRetries: Int = 0,
	val primaryCollisions: Int = 0,
	val takerProbe: TakerProbeSnapshot = TakerProbeSnapshot(),
	val primaryCapacity: Int = HardwareGiverTakerGiLayout.PRIMARY_CAPACITY,
)

data class TakerProbeSnapshot(
	val samples: Long = 0,
	val setupTicks: Long = 0,
	val directTicks: Long = 0,
	val primaryBsdfTicks: Long = 0,
	val rayQueryTicks: Long = 0,
	val sourceRegistrationTicks: Long = 0,
	val reservedTicks: Long = 0,
	val bounceTicks: Long = 0,
	val resolutionTicks: Long = 0,
)
