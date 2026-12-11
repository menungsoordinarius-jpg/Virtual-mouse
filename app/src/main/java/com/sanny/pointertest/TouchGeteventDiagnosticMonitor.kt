package com.sanny.pointertest

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.InvocationTargetException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.hypot

/**
 * Pembaca sentuhan langsung dari "getevent -lt" (device touchscreen / gcore) lewat Shizuku.newProcess
 * untuk menghasilkan delta geseran jari ke mouse virtual UHID saat uhidMouse=true.
 *
 * Fitur:
 * - Tracking posisi ABS_MT_POSITION_X / ABS_MT_POSITION_Y per slot (ABS_MT_SLOT / ABS_MT_TRACKING_ID).
 * - Konversi koordinat mentah ke layar sesuai rotasi (portrait 0/180 dan landscape 90/270).
 * - Mengabaikan jari yang memulai sentuhan di dalam area tombol controller.
 * - Tanpa log per-event agar bebas lag; jika getevent gagal/berhenti, status rawTouchMouseActive
 *   dimatikan agar otomatis kembali ke jalur TouchZone lama.
 */
class TouchGeteventDiagnosticMonitor(
    private val appContext: Context,
    private val onRelativeMouseMove: (dx: Float, dy: Float) -> Unit
) {

    private companion object {
        private const val MAX_SLOTS = 32
        private val MIN_MAX_REGEX = Regex("""min\s+(-?\d+)\s*,\s*max\s+(-?\d+)""")
        private val HEX_0035_REGEX = Regex("""\b0035\b""")
        private val HEX_0036_REGEX = Regex("""\b0036\b""")
    }

    private data class InputDeviceCandidate(
        val path: String,
        val name: String,
        val hasMtX: Boolean,
        val hasMtY: Boolean,
        val minX: Int,
        val maxX: Int,
        val hasXRange: Boolean,
        val minY: Int,
        val maxY: Int,
        val hasYRange: Boolean,
        val hasDirectProp: Boolean
    ) {
        val isGcore: Boolean get() = name.contains("gcore", ignoreCase = true)
        val isMultitouch: Boolean get() = hasMtX && hasMtY
    }

    private class SlotState {
        var isActive: Boolean = false
        var trackingId: Int = -1
        var rawX: Int = 0
        var rawY: Int = 0
        var hasRawX: Boolean = false
        var hasRawY: Boolean = false
        var dirtyInFrame: Boolean = false
        var decisionMade: Boolean = false
        var ignoredAsButton: Boolean = false
        var prevScreenX: Float = Float.NaN
        var prevScreenY: Float = Float.NaN

        fun reset() {
            isActive = false
            trackingId = -1
            rawX = 0
            rawY = 0
            hasRawX = false
            hasRawY = false
            dirtyInFrame = false
            decisionMade = false
            ignoredAsButton = false
            prevScreenX = Float.NaN
            prevScreenY = Float.NaN
        }
    }

    private val lifecycleLock = Any()
    private val touchLock = Any()

    @Volatile
    private var activeSessionId = 0L

    private var activeProcess: Process? = null
    private var workerThread: Thread? = null
    private var stderrThread: Thread? = null
    private var activeStopFlag: AtomicBoolean? = null

    private var displayManager: DisplayManager? = null
    private var displayListener: DisplayManager.DisplayListener? = null

    // Geometri layar & range mentah (dilindungi touchLock)
    private var screenWidthPx = 1080
    private var screenHeightPx = 2400
    private var displayRotation = Surface.ROTATION_0
    private var rawMinX = 0
    private var rawMaxX = 1079
    private var rawMinY = 0
    private var rawMaxY = 2399

    // State multi-touch per slot (dilindungi touchLock)
    private val slots = Array(MAX_SLOTS) { SlotState() }
    private var currentSlot = 0
    private var cameraSlot = -1
    private var prevSynKernelMs = Double.NaN

    fun start() {
        stop()

        val stopFlag = AtomicBoolean(false)
        val sessionId: Long
        synchronized(lifecycleLock) {
            sessionId = ++activeSessionId
            activeStopFlag = stopFlag
        }

        resetTouchState()
        refreshDisplayGeometry()
        registerDisplayListener()

        val worker = Thread({
            runGeteventSession(sessionId, stopFlag)
        }, "GeteventTouchWorker").apply {
            isDaemon = true
        }

        synchronized(lifecycleLock) {
            if (sessionId == activeSessionId && !stopFlag.get()) {
                workerThread = worker
                worker.start()
            }
        }
    }

    fun requestStopSignal() {
        ControllerStateController.setRawTouchMouseActive(false)
        ControllerStateController.setRawTouchFingerDown(false)
        synchronized(lifecycleLock) {
            activeSessionId++
            activeStopFlag?.set(true)
        }
    }

    fun stop() {
        ControllerStateController.setRawTouchMouseActive(false)
        ControllerStateController.setRawTouchFingerDown(false)

        val proc: Process?
        val worker: Thread?
        val errT: Thread?
        val stopFlag: AtomicBoolean?

        synchronized(lifecycleLock) {
            activeSessionId++
            stopFlag = activeStopFlag
            activeStopFlag = null
            proc = activeProcess
            activeProcess = null
            worker = workerThread
            workerThread = null
            errT = stderrThread
            stderrThread = null
        }

        stopFlag?.set(true)
        unregisterDisplayListener()

        if (proc != null) {
            terminateProcessQuietly(proc)
        }

        joinQuietly(worker, 350L)
        joinQuietly(errT, 200L)
        resetTouchState()
    }

    private fun resetTouchState() {
        synchronized(touchLock) {
            currentSlot = 0
            cameraSlot = -1
            prevSynKernelMs = Double.NaN
            for (slot in slots) {
                slot.reset()
            }
        }
    }

    private fun invalidatePreviousScreenAnchorsLocked() {
        for (slot in slots) {
            slot.prevScreenX = Float.NaN
            slot.prevScreenY = Float.NaN
        }
    }

    private fun registerDisplayListener() {
        val dm = appContext.getSystemService(DisplayManager::class.java) ?: return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) {
                    refreshDisplayGeometry()
                }
            }
        }
        synchronized(lifecycleLock) {
            displayManager = dm
            displayListener = listener
        }
        try {
            dm.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
        } catch (_: Throwable) {
        }
    }

    private fun unregisterDisplayListener() {
        val dm: DisplayManager?
        val listener: DisplayManager.DisplayListener?
        synchronized(lifecycleLock) {
            dm = displayManager
            listener = displayListener
            displayManager = null
            displayListener = null
        }
        if (dm != null && listener != null) {
            try {
                dm.unregisterDisplayListener(listener)
            } catch (_: Throwable) {
            }
        }
    }

    private fun refreshDisplayGeometry() {
        val wm = appContext.getSystemService(WindowManager::class.java)
        val dm = appContext.getSystemService(DisplayManager::class.java)
        val w: Int
        val h: Int
        if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            w = bounds.width().coerceAtLeast(1)
            h = bounds.height().coerceAtLeast(1)
        } else if (wm != null) {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            w = metrics.widthPixels.coerceAtLeast(1)
            h = metrics.heightPixels.coerceAtLeast(1)
        } else {
            val dmRes = appContext.resources.displayMetrics
            w = dmRes.widthPixels.coerceAtLeast(1)
            h = dmRes.heightPixels.coerceAtLeast(1)
        }

        val rot = try {
            dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation
                ?: @Suppress("DEPRECATION") wm?.defaultDisplay?.rotation
                ?: Surface.ROTATION_0
        } catch (_: Throwable) {
            Surface.ROTATION_0
        }

        synchronized(touchLock) {
            val rotationChanged = displayRotation != rot || screenWidthPx != w || screenHeightPx != h
            screenWidthPx = w
            screenHeightPx = h
            displayRotation = rot
            if (rotationChanged) {
                invalidatePreviousScreenAnchorsLocked()
            }
        }
    }

    private fun runGeteventSession(sessionId: Long, stopFlag: AtomicBoolean) {
        if (stopFlag.get() || sessionId != activeSessionId) return

        val probeResult = runGeteventProbe()
        if (stopFlag.get() || sessionId != activeSessionId) return

        val probeOutput = probeResult.first
        if (probeOutput == null) {
            ControllerStateController.setRawTouchMouseActive(false)
            Logger.log("GeteventTouch", "Gagal probe getevent -lp (pakai fallback TouchZone): ${probeResult.second}")
            return
        }

        val candidates = parseGeteventProbe(probeOutput)
        val selected = selectTouchCandidate(candidates)
        if (selected == null) {
            ControllerStateController.setRawTouchMouseActive(false)
            Logger.log("GeteventTouch", "Device touchscreen/gcore tidak ditemukan; tetap pakai jalur TouchZone.")
            return
        }

        synchronized(touchLock) {
            val isLandscape = displayRotation == Surface.ROTATION_90 || displayRotation == Surface.ROTATION_270
            val naturalW = if (isLandscape) screenHeightPx else screenWidthPx
            val naturalH = if (isLandscape) screenWidthPx else screenHeightPx
            rawMinX = if (selected.hasXRange) selected.minX else 0
            rawMaxX = if (selected.hasXRange && selected.maxX > selected.minX) selected.maxX else (naturalW - 1).coerceAtLeast(1)
            rawMinY = if (selected.hasYRange) selected.minY else 0
            rawMaxY = if (selected.hasYRange && selected.maxY > selected.minY) selected.maxY else (naturalH - 1).coerceAtLeast(1)
        }

        val commands = listOf(
            arrayOf("/system/bin/getevent", "-lt", selected.path),
            arrayOf("getevent", "-lt", selected.path)
        )

        var startedProc: Process? = null
        var lastStartErr = ""

        for (cmd in commands) {
            if (stopFlag.get() || sessionId != activeSessionId) return
            try {
                startedProc = invokeShizukuNewProcess(cmd)
                break
            } catch (t: Throwable) {
                val actual = unwrapThrowable(t)
                lastStartErr = "${actual.javaClass.simpleName}: ${actual.message}"
            }
        }

        val proc = startedProc
        if (proc == null) {
            ControllerStateController.setRawTouchMouseActive(false)
            Logger.log("GeteventTouch", "Gagal menjalankan getevent -lt (pakai fallback TouchZone): $lastStartErr")
            return
        }

        val errReader = Thread({
            readStderrLoop(proc, stopFlag)
        }, "GeteventTouchErr").apply {
            isDaemon = true
        }

        var attached = false
        synchronized(lifecycleLock) {
            if (!stopFlag.get() && sessionId == activeSessionId) {
                activeProcess = proc
                stderrThread = errReader
                attached = true
            }
        }

        if (!attached) {
            terminateProcessQuietly(proc)
            return
        }

        ControllerStateController.setRawTouchMouseActive(true)
        Logger.log(
            "GeteventTouch",
            "Jalur geseran getevent aktif: ${selected.path} (${selected.name}) | " +
                "rangeX=$rawMinX..$rawMaxX rangeY=$rawMinY..$rawMaxY | rot=${rotationLabel(displayRotation)}"
        )
        errReader.start()

        var unexpectedStopReason: String? = null
        try {
            BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use { reader ->
                while (!stopFlag.get() && sessionId == activeSessionId) {
                    val line = reader.readLine() ?: break
                    handleGeteventLine(line, sessionId)
                }
            }
        } catch (t: Throwable) {
            if (!stopFlag.get() && sessionId == activeSessionId) {
                unexpectedStopReason = "${t.javaClass.simpleName}: ${t.message}"
            }
        } finally {
            val wasIntentionalStop = stopFlag.get() || sessionId != activeSessionId
            stopFlag.set(true)
            terminateProcessQuietly(proc)
            val exitCode = try {
                proc.waitFor()
            } catch (_: Throwable) {
                -1
            }
            joinQuietly(errReader, 150L)
            synchronized(lifecycleLock) {
                if (activeProcess === proc) activeProcess = null
                if (stderrThread === errReader) stderrThread = null
            }
            if (sessionId == activeSessionId) {
                ControllerStateController.setRawTouchMouseActive(false)
                ControllerStateController.setRawTouchFingerDown(false)
            }
            if (!wasIntentionalStop) {
                val detail = unexpectedStopReason ?: "stream EOF (exitCode=$exitCode)"
                Logger.log("GeteventTouch", "getevent -lt berhenti ($detail); kembali ke jalur TouchZone.")
            }
        }
    }

    private fun readStderrLoop(proc: Process, stopFlag: AtomicBoolean) {
        try {
            BufferedReader(InputStreamReader(proc.errorStream, StandardCharsets.UTF_8)).use { reader ->
                while (!stopFlag.get()) {
                    val line = reader.readLine() ?: break
                    if (line.isNotBlank()) {
                        Logger.log("GeteventTouch", "STDERR: $line")
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun handleGeteventLine(rawLine: String, sessionId: Long) {
        val len = rawLine.length
        if (len == 0) return

        var idx = skipSpaces(rawLine, 0, len)
        if (idx >= len) return

        var kernelMs = Double.NaN
        if (rawLine[idx] == '[') {
            val closeIdx = rawLine.indexOf(']', idx + 1)
            if (closeIdx > idx + 1) {
                kernelMs = parseKernelTimestampMs(rawLine, idx + 1, closeIdx)
                idx = skipSpaces(rawLine, closeIdx + 1, len)
            }
        }
        if (idx >= len) return

        val t1Start = idx
        val t1End = findSpace(rawLine, t1Start, len)
        idx = skipSpaces(rawLine, t1End, len)
        if (idx >= len) return

        val typeStart: Int
        val typeEnd: Int
        if (rawLine.startsWith("/dev/input/", t1Start)) {
            typeStart = idx
            typeEnd = findSpace(rawLine, typeStart, len)
            idx = skipSpaces(rawLine, typeEnd, len)
            if (idx >= len) return
        } else {
            typeStart = t1Start
            typeEnd = t1End
        }

        val codeStart = idx
        val codeEnd = findSpace(rawLine, codeStart, len)
        idx = skipSpaces(rawLine, codeEnd, len)
        if (idx >= len) return

        val valStart = idx
        val valEnd = findSpace(rawLine, valStart, len)

        val isEvAbs = tokenEquals(rawLine, typeStart, typeEnd, "EV_ABS") ||
            tokenEquals(rawLine, typeStart, typeEnd, "0003")
        val isEvKey = !isEvAbs && (tokenEquals(rawLine, typeStart, typeEnd, "EV_KEY") ||
            tokenEquals(rawLine, typeStart, typeEnd, "0001"))
        val isEvSyn = !isEvAbs && !isEvKey && (tokenEquals(rawLine, typeStart, typeEnd, "EV_SYN") ||
            tokenEquals(rawLine, typeStart, typeEnd, "0000"))

        if (!isEvAbs && !isEvKey && !isEvSyn) return

        var pendingMoveDx = 0f
        var pendingMoveDy = 0f

        synchronized(touchLock) {
            if (sessionId != activeSessionId) return

            if (isEvAbs) {
                when {
                    tokenEquals(rawLine, codeStart, codeEnd, "ABS_MT_SLOT") ||
                        tokenEquals(rawLine, codeStart, codeEnd, "002f") -> {
                        val parsedSlot = parseHexIntSlice(rawLine, valStart, valEnd) ?: 0
                        if (parsedSlot in 0 until MAX_SLOTS) {
                            currentSlot = parsedSlot
                        }
                    }

                    tokenEquals(rawLine, codeStart, codeEnd, "ABS_MT_TRACKING_ID") ||
                        tokenEquals(rawLine, codeStart, codeEnd, "0039") -> {
                        val slot = slots[currentSlot]
                        val tid = parseHexIntSlice(rawLine, valStart, valEnd)
                        if (tid == null || tid == -1) {
                            slot.reset()
                            if (cameraSlot == currentSlot) {
                                cameraSlot = -1
                            }
                        } else {
                            if (slot.isActive && slot.trackingId != -1 && slot.trackingId != tid) {
                                slot.reset()
                            }
                            if (!slot.isActive || slot.trackingId != tid) {
                                slot.isActive = true
                                slot.trackingId = tid
                                slot.decisionMade = false
                                slot.ignoredAsButton = false
                                slot.prevScreenX = Float.NaN
                                slot.prevScreenY = Float.NaN
                            }
                        }
                    }

                    tokenEquals(rawLine, codeStart, codeEnd, "ABS_MT_POSITION_X") ||
                        tokenEquals(rawLine, codeStart, codeEnd, "0035") -> {
                        val parsedX = parseHexIntSlice(rawLine, valStart, valEnd) ?: return
                        val slot = slots[currentSlot]
                        if (!slot.isActive) {
                            slot.isActive = true
                        }
                        slot.rawX = parsedX
                        slot.hasRawX = true
                        slot.dirtyInFrame = true
                    }

                    tokenEquals(rawLine, codeStart, codeEnd, "ABS_MT_POSITION_Y") ||
                        tokenEquals(rawLine, codeStart, codeEnd, "0036") -> {
                        val parsedY = parseHexIntSlice(rawLine, valStart, valEnd) ?: return
                        val slot = slots[currentSlot]
                        if (!slot.isActive) {
                            slot.isActive = true
                        }
                        slot.rawY = parsedY
                        slot.hasRawY = true
                        slot.dirtyInFrame = true
                    }
                }
            } else if (isEvKey) {
                if (tokenEquals(rawLine, codeStart, codeEnd, "BTN_TOUCH") ||
                    tokenEquals(rawLine, codeStart, codeEnd, "014a")
                ) {
                    val isUp = tokenEqualsIgnoreCase(rawLine, valStart, valEnd, "UP") ||
                        tokenEquals(rawLine, valStart, valEnd, "0") ||
                        tokenEquals(rawLine, valStart, valEnd, "00000000")
                    if (isUp) {
                        for (slot in slots) {
                            slot.reset()
                        }
                        cameraSlot = -1
                        ControllerStateController.setRawTouchFingerDown(false)
                    }
                }
            } else {
                val isSynReport = tokenEquals(rawLine, codeStart, codeEnd, "SYN_REPORT") ||
                    tokenEquals(rawLine, codeStart, codeEnd, "0000")
                if (!isSynReport) return

                val dtMs = if (!prevSynKernelMs.isNaN() && !kernelMs.isNaN()) {
                    (kernelMs - prevSynKernelMs).toFloat().coerceIn(1f, 100f)
                } else {
                    8f
                }
                if (!kernelMs.isNaN()) {
                    prevSynKernelMs = kernelMs
                }

                val buttonRects = ControllerStateController.controllerButtonRects.value
                val canEmit = shouldEmitRawMouseMove()
                var anyNonButtonFingerDown = false

                for (s in 0 until MAX_SLOTS) {
                    val slot = slots[s]
                    if (!slot.isActive) continue
                    if (!slot.hasRawX || !slot.hasRawY) {
                        if (!slot.decisionMade || !slot.ignoredAsButton) {
                            anyNonButtonFingerDown = true
                        }
                        slot.dirtyInFrame = false
                        continue
                    }

                    val screenPt = convertRawToScreenLocked(slot.rawX, slot.rawY)
                    val sx = screenPt.first
                    val sy = screenPt.second

                    if (!slot.decisionMade) {
                        slot.decisionMade = true
                        val ix = sx.toInt()
                        val iy = sy.toInt()
                        var hitButton = false
                        for (i in 0 until buttonRects.size) {
                            if (buttonRects[i].contains(ix, iy)) {
                                hitButton = true
                                break
                            }
                        }
                        slot.ignoredAsButton = hitButton
                        slot.prevScreenX = sx
                        slot.prevScreenY = sy
                        if (!hitButton) {
                            anyNonButtonFingerDown = true
                            if (cameraSlot == -1) {
                                cameraSlot = s
                            }
                        }
                    } else if (!slot.ignoredAsButton) {
                        anyNonButtonFingerDown = true
                        if (slot.prevScreenX.isNaN() || slot.prevScreenY.isNaN()) {
                            slot.prevScreenX = sx
                            slot.prevScreenY = sy
                            if (cameraSlot == -1) {
                                cameraSlot = s
                            }
                        } else if (slot.dirtyInFrame) {
                            val dx = sx - slot.prevScreenX
                            val dy = sy - slot.prevScreenY
                            slot.prevScreenX = sx
                            slot.prevScreenY = sy

                            if (cameraSlot == -1) {
                                cameraSlot = s
                            } else if (cameraSlot == s && canEmit && (dx != 0f || dy != 0f)) {
                                val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                                val speed = dist / dtMs
                                val gain = PointerConfig.calculateGain(speed)
                                pendingMoveDx += dx * gain
                                pendingMoveDy += dy * gain
                            }
                        }
                    }

                    slot.dirtyInFrame = false
                }
                ControllerStateController.setRawTouchFingerDown(anyNonButtonFingerDown)
            }
        }

        if (pendingMoveDx != 0f || pendingMoveDy != 0f) {
            onRelativeMouseMove(pendingMoveDx, pendingMoveDy)
        }
    }

    private fun shouldEmitRawMouseMove(): Boolean {
        return ControllerStateController.isControllerOn.value &&
            !ControllerStateController.isEditMode.value &&
            ControllerStateController.isUhidMouseActive.value &&
            ControllerStateController.isRawTouchMouseActive.value &&
            PointerModeController.mode.value == PointerMode.MOUSE &&
            PointerServiceController.isServiceRunning.value
    }

    private fun convertRawToScreenLocked(rawX: Int, rawY: Int): Pair<Float, Float> {
        val spanX = (rawMaxX - rawMinX).coerceAtLeast(1).toFloat()
        val spanY = (rawMaxY - rawMinY).coerceAtLeast(1).toFloat()
        val normX = ((rawX - rawMinX).toFloat() / spanX).coerceIn(0f, 1f)
        val normY = ((rawY - rawMinY).toFloat() / spanY).coerceIn(0f, 1f)

        val w = screenWidthPx.toFloat()
        val h = screenHeightPx.toFloat()

        return when (displayRotation) {
            Surface.ROTATION_90 -> Pair(normY * w, (1f - normX) * h)
            Surface.ROTATION_180 -> Pair((1f - normX) * w, (1f - normY) * h)
            Surface.ROTATION_270 -> Pair((1f - normY) * w, normX * h)
            else -> Pair(normX * w, normY * h)
        }
    }

    private fun rotationLabel(rot: Int): String {
        return when (rot) {
            Surface.ROTATION_90 -> "90(landscape)"
            Surface.ROTATION_180 -> "180(portrait-terbalik)"
            Surface.ROTATION_270 -> "270(landscape-terbalik)"
            else -> "0(portrait)"
        }
    }

    private fun skipSpaces(s: String, start: Int, end: Int): Int {
        var i = start
        while (i < end && s[i].isWhitespace()) i++
        return i
    }

    private fun findSpace(s: String, start: Int, end: Int): Int {
        var i = start
        while (i < end && !s[i].isWhitespace()) i++
        return i
    }

    private fun tokenEquals(s: String, start: Int, end: Int, target: String): Boolean {
        val tLen = target.length
        if (end - start != tLen) return false
        return s.regionMatches(start, target, 0, tLen, ignoreCase = false)
    }

    private fun tokenEqualsIgnoreCase(s: String, start: Int, end: Int, target: String): Boolean {
        val tLen = target.length
        if (end - start != tLen) return false
        return s.regionMatches(start, target, 0, tLen, ignoreCase = true)
    }

    private fun parseKernelTimestampMs(s: String, start: Int, end: Int): Double {
        var i = skipSpaces(s, start, end)
        var sec = 0L
        var hasSec = false
        while (i < end && s[i] in '0'..'9') {
            hasSec = true
            sec = sec * 10L + (s[i] - '0')
            i++
        }
        if (!hasSec) return Double.NaN
        if (i >= end || s[i] != '.') {
            return sec * 1000.0
        }
        i++
        var frac = 0L
        var scale = 1.0
        while (i < end && s[i] in '0'..'9') {
            frac = frac * 10L + (s[i] - '0')
            scale *= 10.0
            i++
        }
        return (sec * 1000.0) + (frac.toDouble() / scale) * 1000.0
    }

    private fun parseHexIntSlice(s: String, start: Int, end: Int): Int? {
        var i = start
        if (end - i >= 2 && s[i] == '0' && (s[i + 1] == 'x' || s[i + 1] == 'X')) {
            i += 2
        }
        if (i >= end) return null

        var acc = 0L
        var validHex = true
        for (p in i until end) {
            val c = s[p]
            val digit = when (c) {
                in '0'..'9' -> c - '0'
                in 'a'..'f' -> 10 + (c - 'a')
                in 'A'..'F' -> 10 + (c - 'A')
                else -> -1
            }
            if (digit < 0) {
                validHex = false
                break
            }
            acc = (acc shl 4) or digit.toLong()
        }
        if (validHex) return acc.toInt()
        return s.substring(start, end).toIntOrNull()
    }

    private fun runGeteventProbe(): Pair<String?, String> {
        val cmds = listOf(
            arrayOf("/system/bin/getevent", "-lp"),
            arrayOf("getevent", "-lp")
        )
        var lastErr = "getevent tidak tersedia"
        for (cmd in cmds) {
            var proc: Process? = null
            try {
                proc = invokeShizukuNewProcess(cmd)
                val out = BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use {
                    it.readText()
                }
                val err = BufferedReader(InputStreamReader(proc.errorStream, StandardCharsets.UTF_8)).use {
                    it.readText()
                }
                val code = proc.waitFor()
                if (out.isNotBlank()) {
                    return Pair(out, "")
                }
                lastErr = "${cmd.joinToString(" ")} kosong (exit=$code, err=${err.trim()})"
            } catch (t: Throwable) {
                val actual = unwrapThrowable(t)
                lastErr = "${cmd.joinToString(" ")} gagal: ${actual.javaClass.simpleName} - ${actual.message}"
            } finally {
                if (proc != null) terminateProcessQuietly(proc)
            }
        }
        return Pair(null, lastErr)
    }

    private fun parseGeteventProbe(output: String): List<InputDeviceCandidate> {
        val list = ArrayList<InputDeviceCandidate>()
        var currentPath: String? = null
        var currentName = ""
        var hasMtX = false
        var hasMtY = false
        var minX = 0
        var maxX = 0
        var hasXRange = false
        var minY = 0
        var maxY = 0
        var hasYRange = false
        var hasDirect = false

        fun flush() {
            val path = currentPath ?: return
            list.add(
                InputDeviceCandidate(
                    path = path,
                    name = currentName,
                    hasMtX = hasMtX,
                    hasMtY = hasMtY,
                    minX = minX,
                    maxX = maxX,
                    hasXRange = hasXRange,
                    minY = minY,
                    maxY = maxY,
                    hasYRange = hasYRange,
                    hasDirectProp = hasDirect
                )
            )
        }

        for (raw in output.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("add device ")) {
                flush()
                val colonIdx = line.indexOf(':')
                currentPath = if (colonIdx >= 0) line.substring(colonIdx + 1).trim() else null
                currentName = ""
                hasMtX = false
                hasMtY = false
                minX = 0
                maxX = 0
                hasXRange = false
                minY = 0
                maxY = 0
                hasYRange = false
                hasDirect = false
            } else if (currentPath != null) {
                if (line.startsWith("name:")) {
                    currentName = line.substringAfter("name:").trim().trim('"')
                } else {
                    if (line.contains("ABS_MT_POSITION_X") || HEX_0035_REGEX.containsMatchIn(line)) {
                        hasMtX = true
                        val m = MIN_MAX_REGEX.find(line)
                        if (m != null) {
                            val lo = m.groupValues[1].toIntOrNull()
                            val hi = m.groupValues[2].toIntOrNull()
                            if (lo != null && hi != null && hi > lo) {
                                minX = lo
                                maxX = hi
                                hasXRange = true
                            }
                        }
                    }
                    if (line.contains("ABS_MT_POSITION_Y") || HEX_0036_REGEX.containsMatchIn(line)) {
                        hasMtY = true
                        val m = MIN_MAX_REGEX.find(line)
                        if (m != null) {
                            val lo = m.groupValues[1].toIntOrNull()
                            val hi = m.groupValues[2].toIntOrNull()
                            if (lo != null && hi != null && hi > lo) {
                                minY = lo
                                maxY = hi
                                hasYRange = true
                            }
                        }
                    }
                    if (line.contains("INPUT_PROP_DIRECT") || line.contains("DIRECT")) {
                        hasDirect = true
                    }
                }
            }
        }
        flush()
        return list
    }

    private fun selectTouchCandidate(candidates: List<InputDeviceCandidate>): InputDeviceCandidate? {
        return candidates.firstOrNull { it.isGcore && it.isMultitouch }
            ?: candidates.firstOrNull { it.isGcore }
            ?: candidates.firstOrNull { it.isMultitouch && it.hasDirectProp }
            ?: candidates.firstOrNull { it.isMultitouch }
    }

    private fun invokeShizukuNewProcess(cmd: Array<String>): Process {
        val method = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java
        ).apply {
            isAccessible = true
        }
        return method.invoke(null, cmd, null, null) as Process
    }

    private fun unwrapThrowable(t: Throwable): Throwable {
        return (t as? InvocationTargetException)?.targetException ?: t
    }

    private fun terminateProcessQuietly(proc: Process) {
        try { proc.outputStream.close() } catch (_: Throwable) {}
        try { proc.inputStream.close() } catch (_: Throwable) {}
        try { proc.errorStream.close() } catch (_: Throwable) {}
        try { proc.destroy() } catch (_: Throwable) {}
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                if (proc.isAlive) {
                    proc.destroyForcibly()
                }
            } catch (_: Throwable) {}
        }
    }

    private fun joinQuietly(thread: Thread?, timeoutMs: Long) {
        if (thread == null || thread === Thread.currentThread()) return
        try {
            thread.join(timeoutMs)
        } catch (_: InterruptedException) {
        }
    }
}
