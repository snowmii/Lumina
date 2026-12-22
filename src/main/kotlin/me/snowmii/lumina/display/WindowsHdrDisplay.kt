package me.snowmii.lumina.display

import org.lwjgl.sdl.SDLProperties
import org.lwjgl.sdl.SDLVideo
import org.lwjgl.system.Platform
import org.slf4j.LoggerFactory
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle

internal data class WindowsHdrMetrics(
    val hdrEnabled: Boolean,
    val paperWhiteNits: Float,
    val peakNits: Float,
)

internal object WindowsHdrDisplay {
    private val logger = LoggerFactory.getLogger("lumina-hdr")

    const val DEFAULT_PAPER_WHITE_NITS = 200f
    const val DEFAULT_PEAK_NITS = 1000f
    private const val MIN_PAPER_WHITE_NITS = 80f
    private const val MAX_PAPER_WHITE_NITS = 480f
    private const val MIN_PEAK_NITS = 200f
    private const val MAX_PEAK_NITS = 10_000f

    private const val MONITOR_DEFAULTTONEAREST = 2
    private const val QDC_ONLY_ACTIVE_PATHS = 2
    private const val DISPLAYCONFIG_DEVICE_INFO_GET_SOURCE_NAME = 1
    private const val DISPLAYCONFIG_DEVICE_INFO_GET_ADVANCED_COLOR_INFO = 9
    private const val DISPLAYCONFIG_DEVICE_INFO_GET_SDR_WHITE_LEVEL = 11
    private const val DXGI_COLOR_SPACE_RGB_FULL_G2084_NONE_P2020 = 12

    private const val MONITORINFOEXW_SIZE = 104L
    private const val MONITORINFOEXW_DEVICE_OFFSET = 40L
    private const val PATH_INFO_SIZE = 72L
    private const val PATH_SOURCE_ID_OFFSET = 8L
    private const val PATH_TARGET_ADAPTER_OFFSET = 20L
    private const val PATH_TARGET_ID_OFFSET = 28L
    private const val MODE_INFO_SIZE = 64L
    private const val SOURCE_NAME_SIZE = 84L
    private const val ADVANCED_COLOR_INFO_SIZE = 32L
    private const val SDR_WHITE_LEVEL_SIZE = 24L
    private const val DXGI_OUTPUT_DESC1_SIZE = 152L
    private const val DXGI_DESC1_MONITOR_OFFSET = 88L
    private const val DXGI_DESC1_COLOR_SPACE_OFFSET = 100L
    private const val DXGI_DESC1_MAX_LUMINANCE_OFFSET = 140L

    private const val VTABLE_QUERY_INTERFACE = 0L
    private const val VTABLE_RELEASE = 2L
    private const val VTABLE_ENUM_OUTPUTS = 7L
    private const val VTABLE_ENUM_ADAPTERS1 = 12L
    private const val VTABLE_GET_DESC1 = 27L

    private val linker = Linker.nativeLinker()
    private val user32 by lazy { runCatching { SymbolLookup.libraryLookup("user32.dll", Arena.global()) }.getOrNull() }
    private val dxgi by lazy { runCatching { SymbolLookup.libraryLookup("dxgi.dll", Arena.global()) }.getOrNull() }

    private val monitorFromWindow by lazy {
        downcall(
            user32,
            "MonitorFromWindow",
            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT),
        )
    }
    private val getMonitorInfoW by lazy {
        downcall(
            user32,
            "GetMonitorInfoW",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
        )
    }
    private val getDisplayConfigBufferSizes by lazy {
        downcall(
            user32,
            "GetDisplayConfigBufferSizes",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
        )
    }
    private val queryDisplayConfig by lazy {
        downcall(
            user32,
            "QueryDisplayConfig",
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
            ),
        )
    }
    private val displayConfigGetDeviceInfo by lazy {
        downcall(user32, "DisplayConfigGetDeviceInfo", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
    }
    private val createDxgiFactory1 by lazy {
        downcall(
            dxgi,
            "CreateDXGIFactory1",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
        )
    }

    fun queryForSdlWindow(sdlWindowHandle: Long): WindowsHdrMetrics? {
        if (Platform.get() != Platform.WINDOWS || sdlWindowHandle == 0L) return null
        val props = SDLVideo.SDL_GetWindowProperties(sdlWindowHandle)
        val hwnd = SDLProperties.SDL_GetPointerProperty(props, SDLVideo.SDL_PROP_WINDOW_WIN32_HWND_POINTER, 0L)
        return queryForHwnd(hwnd)
    }

    fun queryForHwnd(hwnd: Long): WindowsHdrMetrics? {
        if (Platform.get() != Platform.WINDOWS) return null
        val monitorFn = monitorFromWindow ?: return null
        return runCatching {
            val hMonitor = monitorFn.invokeExact(MemorySegment.ofAddress(hwnd), MONITOR_DEFAULTTONEAREST) as MemorySegment
            if (hMonitor.address() == 0L) return null
            queryForMonitor(hMonitor)
        }.onFailure {
            logger.debug("Windows HDR query failed", it)
        }.getOrNull()
    }

    internal fun queryForMonitor(hMonitor: MemorySegment): WindowsHdrMetrics? {
        val deviceName = monitorDeviceName(hMonitor)
        val displayConfig = deviceName?.let(::queryDisplayConfigHdr)
        val dxgiInfo = queryDxgiOutput6(hMonitor)
        if (displayConfig == null && dxgiInfo == null) return null

        val hdrEnabled = (displayConfig?.hdrEnabled ?: false) || (dxgiInfo?.hdrEnabled ?: false)
        val paperWhite = displayConfig?.paperWhiteNits?.coerceIn(MIN_PAPER_WHITE_NITS, MAX_PAPER_WHITE_NITS)
            ?: DEFAULT_PAPER_WHITE_NITS
        val peak = dxgiInfo?.peakNits?.takeIf { it.isFinite() && it >= MIN_PEAK_NITS }
            ?.coerceIn(MIN_PEAK_NITS, MAX_PEAK_NITS)
            ?: DEFAULT_PEAK_NITS
        return WindowsHdrMetrics(hdrEnabled, paperWhite, peak)
    }

    private data class DisplayConfigResult(val hdrEnabled: Boolean, val paperWhiteNits: Float)
    private data class DxgiOutputResult(val hdrEnabled: Boolean, val peakNits: Float)

    private fun monitorDeviceName(hMonitor: MemorySegment): String? {
        val getInfo = getMonitorInfoW ?: return null
        Arena.ofConfined().use { arena ->
            val info = arena.allocate(MONITORINFOEXW_SIZE, 8L)
            info.set(ValueLayout.JAVA_INT, 0L, MONITORINFOEXW_SIZE.toInt())
            val ok = getInfo.invokeExact(hMonitor, info) as Int
            if (ok == 0) return null
            return readWideString(info, MONITORINFOEXW_DEVICE_OFFSET, 32)
        }
    }

    private fun queryDisplayConfigHdr(deviceName: String): DisplayConfigResult? {
        val getSizes = getDisplayConfigBufferSizes ?: return null
        val query = queryDisplayConfig ?: return null
        val getDeviceInfo = displayConfigGetDeviceInfo ?: return null

        Arena.ofConfined().use { arena ->
            val pathCountBuf = arena.allocate(ValueLayout.JAVA_INT)
            val modeCountBuf = arena.allocate(ValueLayout.JAVA_INT)
            if ((getSizes.invokeExact(QDC_ONLY_ACTIVE_PATHS, pathCountBuf, modeCountBuf) as Int) != 0) return null
            val pathCount = pathCountBuf.get(ValueLayout.JAVA_INT, 0L)
            val modeCount = modeCountBuf.get(ValueLayout.JAVA_INT, 0L)
            if (pathCount <= 0 || modeCount <= 0) return null

            val paths = arena.allocate(PATH_INFO_SIZE * pathCount, 8L)
            val modes = arena.allocate(MODE_INFO_SIZE * modeCount, 8L)
            if ((query.invokeExact(
                    QDC_ONLY_ACTIVE_PATHS,
                    pathCountBuf,
                    paths,
                    modeCountBuf,
                    modes,
                    MemorySegment.NULL,
                ) as Int) != 0
            ) return null

            val actualPaths = pathCountBuf.get(ValueLayout.JAVA_INT, 0L)
            val sourceReq = arena.allocate(SOURCE_NAME_SIZE, 4L)
            for (i in 0 until actualPaths) {
                val base = i * PATH_INFO_SIZE
                val srcAdapterLow = paths.get(ValueLayout.JAVA_INT, base)
                val srcAdapterHigh = paths.get(ValueLayout.JAVA_INT, base + 4L)
                val srcId = paths.get(ValueLayout.JAVA_INT, base + PATH_SOURCE_ID_OFFSET)

                sourceReq.fill(0)
                writeHeader(
                    sourceReq,
                    DISPLAYCONFIG_DEVICE_INFO_GET_SOURCE_NAME,
                    SOURCE_NAME_SIZE.toInt(),
                    srcAdapterLow,
                    srcAdapterHigh,
                    srcId,
                )
                if ((getDeviceInfo.invokeExact(sourceReq) as Int) != 0) continue
                val gdiName = readWideString(sourceReq, 20L, 32)
                if (!gdiName.equals(deviceName, ignoreCase = true)) continue

                val tgtAdapterLow = paths.get(ValueLayout.JAVA_INT, base + PATH_TARGET_ADAPTER_OFFSET)
                val tgtAdapterHigh = paths.get(ValueLayout.JAVA_INT, base + PATH_TARGET_ADAPTER_OFFSET + 4L)
                val tgtId = paths.get(ValueLayout.JAVA_INT, base + PATH_TARGET_ID_OFFSET)

                val advReq = arena.allocate(ADVANCED_COLOR_INFO_SIZE, 4L)
                writeHeader(
                    advReq,
                    DISPLAYCONFIG_DEVICE_INFO_GET_ADVANCED_COLOR_INFO,
                    ADVANCED_COLOR_INFO_SIZE.toInt(),
                    tgtAdapterLow,
                    tgtAdapterHigh,
                    tgtId,
                )
                val hdrEnabled = if ((getDeviceInfo.invokeExact(advReq) as Int) == 0) {
                    (advReq.get(ValueLayout.JAVA_INT, 20L) and 0x2) != 0
                } else {
                    false
                }

                val sdrReq = arena.allocate(SDR_WHITE_LEVEL_SIZE, 4L)
                writeHeader(
                    sdrReq,
                    DISPLAYCONFIG_DEVICE_INFO_GET_SDR_WHITE_LEVEL,
                    SDR_WHITE_LEVEL_SIZE.toInt(),
                    tgtAdapterLow,
                    tgtAdapterHigh,
                    tgtId,
                )
                val paperWhite = if ((getDeviceInfo.invokeExact(sdrReq) as Int) == 0) {
                    val raw = Integer.toUnsignedLong(sdrReq.get(ValueLayout.JAVA_INT, 20L))
                    if (raw > 0L) (raw.toDouble() / 1000.0 * 80.0).toFloat() else DEFAULT_PAPER_WHITE_NITS
                } else {
                    DEFAULT_PAPER_WHITE_NITS
                }
                return DisplayConfigResult(hdrEnabled, paperWhite)
            }
            return null
        }
    }

    private fun queryDxgiOutput6(hMonitor: MemorySegment): DxgiOutputResult? {
        val createFactory = createDxgiFactory1 ?: return null
        Arena.ofConfined().use { arena ->
            val iidFactory1 = allocateGuid(arena, 0x770aae78, 0xf26f, 0x4dba, 0xa8, 0x29, 0x25, 0x3c, 0x83, 0xd1, 0xb3, 0x87)
            val iidOutput6 = allocateGuid(arena, 0x068346e8, 0xaaec, 0x4b84, 0xad, 0xd7, 0x13, 0x7f, 0x51, 0x3f, 0x77, 0xa1)
            val factorySlot = arena.allocate(ValueLayout.ADDRESS)
            if ((createFactory.invokeExact(iidFactory1, factorySlot) as Int) < 0) return null
            val factory = factorySlot.get(ValueLayout.ADDRESS, 0L)
            if (factory.address() == 0L) return null

            val adapterSlot = arena.allocate(ValueLayout.ADDRESS)
            val outputSlot = arena.allocate(ValueLayout.ADDRESS)
            val output6Slot = arena.allocate(ValueLayout.ADDRESS)
            val desc1 = arena.allocate(DXGI_OUTPUT_DESC1_SIZE, 8L)
            try {
                val enumAdapters1 = comMethod(
                    factory,
                    VTABLE_ENUM_ADAPTERS1,
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
                )
                var adapterIndex = 0
                while ((enumAdapters1.invokeExact(factory, adapterIndex++, adapterSlot) as Int) >= 0) {
                    val adapter = adapterSlot.get(ValueLayout.ADDRESS, 0L)
                    if (adapter.address() == 0L) continue
                    try {
                        val enumOutputs = comMethod(
                            adapter,
                            VTABLE_ENUM_OUTPUTS,
                            FunctionDescriptor.of(
                                ValueLayout.JAVA_INT,
                                ValueLayout.ADDRESS,
                                ValueLayout.JAVA_INT,
                                ValueLayout.ADDRESS,
                            ),
                        )
                        var outputIndex = 0
                        while ((enumOutputs.invokeExact(adapter, outputIndex++, outputSlot) as Int) >= 0) {
                            val output = outputSlot.get(ValueLayout.ADDRESS, 0L)
                            if (output.address() == 0L) continue
                            try {
                                val qi = comMethod(
                                    output,
                                    VTABLE_QUERY_INTERFACE,
                                    FunctionDescriptor.of(
                                        ValueLayout.JAVA_INT,
                                        ValueLayout.ADDRESS,
                                        ValueLayout.ADDRESS,
                                        ValueLayout.ADDRESS,
                                    ),
                                )
                                if ((qi.invokeExact(output, iidOutput6, output6Slot) as Int) < 0) continue
                                val output6 = output6Slot.get(ValueLayout.ADDRESS, 0L)
                                if (output6.address() == 0L) continue
                                try {
                                    val getDesc1 = comMethod(
                                        output6,
                                        VTABLE_GET_DESC1,
                                        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
                                    )
                                    if ((getDesc1.invokeExact(output6, desc1) as Int) < 0) continue
                                    val monitor = desc1.get(ValueLayout.ADDRESS, DXGI_DESC1_MONITOR_OFFSET)
                                    if (monitor.address() != hMonitor.address()) continue
                                    val colorSpace = desc1.get(ValueLayout.JAVA_INT, DXGI_DESC1_COLOR_SPACE_OFFSET)
                                    val maxLum = desc1.get(ValueLayout.JAVA_FLOAT, DXGI_DESC1_MAX_LUMINANCE_OFFSET)
                                    return DxgiOutputResult(
                                        hdrEnabled = colorSpace == DXGI_COLOR_SPACE_RGB_FULL_G2084_NONE_P2020,
                                        peakNits = maxLum,
                                    )
                                } finally {
                                    comRelease(output6)
                                }
                            } finally {
                                comRelease(output)
                            }
                        }
                    } finally {
                        comRelease(adapter)
                    }
                }
            } finally {
                comRelease(factory)
            }
            return null
        }
    }

    private fun writeHeader(seg: MemorySegment, type: Int, size: Int, adapterLow: Int, adapterHigh: Int, id: Int) {
        seg.set(ValueLayout.JAVA_INT, 0L, type)
        seg.set(ValueLayout.JAVA_INT, 4L, size)
        seg.set(ValueLayout.JAVA_INT, 8L, adapterLow)
        seg.set(ValueLayout.JAVA_INT, 12L, adapterHigh)
        seg.set(ValueLayout.JAVA_INT, 16L, id)
    }

    private fun readWideString(seg: MemorySegment, offset: Long, maxChars: Int): String {
        val sb = StringBuilder(maxChars)
        for (i in 0 until maxChars) {
            val ch = seg.get(ValueLayout.JAVA_CHAR, offset + i * 2L)
            if (ch == '\u0000') break
            sb.append(ch)
        }
        return sb.toString()
    }

    private fun allocateGuid(
        arena: Arena,
        d1: Int,
        d2: Int,
        d3: Int,
        b0: Int,
        b1: Int,
        b2: Int,
        b3: Int,
        b4: Int,
        b5: Int,
        b6: Int,
        b7: Int,
    ): MemorySegment {
        val seg = arena.allocate(16L, 4L)
        seg.set(ValueLayout.JAVA_INT, 0L, d1)
        seg.set(ValueLayout.JAVA_SHORT, 4L, d2.toShort())
        seg.set(ValueLayout.JAVA_SHORT, 6L, d3.toShort())
        val bytes =
            byteArrayOf(b0.toByte(), b1.toByte(), b2.toByte(), b3.toByte(), b4.toByte(), b5.toByte(), b6.toByte(), b7.toByte())
        for (i in bytes.indices) seg.set(ValueLayout.JAVA_BYTE, 8L + i, bytes[i])
        return seg
    }

    private fun comMethod(comObject: MemorySegment, slot: Long, descriptor: FunctionDescriptor): MethodHandle {
        val vtable = comObject.reinterpret(ValueLayout.ADDRESS.byteSize()).get(ValueLayout.ADDRESS, 0L)
        val fn = vtable.reinterpret((slot + 1L) * ValueLayout.ADDRESS.byteSize())
            .get(ValueLayout.ADDRESS, slot * ValueLayout.ADDRESS.byteSize())
        return linker.downcallHandle(fn, descriptor)
    }

    private fun comRelease(comObject: MemorySegment) {
        val release = comMethod(comObject, VTABLE_RELEASE, FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
        release.invokeExact(comObject) as Int
    }

    private fun downcall(lookup: SymbolLookup?, name: String, descriptor: FunctionDescriptor): MethodHandle? =
        lookup?.find(name)?.map { linker.downcallHandle(it, descriptor) }?.orElse(null)
}
