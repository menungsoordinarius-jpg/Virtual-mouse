package com.sanny.pointertest

import android.content.Context
import android.os.Build
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.InvocationTargetException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pembaca sentuhan langsung dari "getevent -lt" (device touchscreen / gcore) lewat Shizuku.newProcess
 * untuk menghasilkan delta geseran jari dan deteksi gestur (tap, tahan, ketuk dua kali,
 * ketuk/tahan/scroll dua jari) ke mouse virtual UHID saat uhidMouse=true dan Kunci Sentuh OFF.
 */
class TouchGeteventDiagnosticMonitor(
    private val appContext: Context,
    private val callbacks: RawGestureCallbacks
) {

    interface RawGestureCallbacks {
        fun onRelativeMouseMove(dx: Float, dy: Float)
        fun onMoveStarted()
        fun onMoveEnded()
        fun onLeftClick()
        fun onRightClick()
        fun onDragStarted(button: Int)
        fun onDragEnded(button: Int)
        fun onScroll(vScroll: Float)
    }

    private val lifecycleLock = Any()

    @Volatile
    private var activeSessionId = 0L

    private var activeProcess: Process? = null
    private var workerThread: Thread? = null
    private var stderrThread: Thread? = null
    private var activeStopFlag: AtomicBoolean? = null

    private val processor = RawTouchGestureProcessor(
        appContext = appContext,
        hitTestMode = RawTouchGestureProcessor.SlotHitTestMode.IGNORE_CONTROLLER_AND_KEYBOARD,
        callbacks = object : RawTouchGestureProcessor.Callbacks {
            override fun canEmitRawMouseMove(): Boolean {
                return ControllerStateController.isUhidMouseActive.value &&
                    ControllerStateController.isRawTouchMouseActive.value &&
                    PointerModeController.mode.value == PointerMode.MOUSE &&
                    PointerServiceController.isServiceRunning.value
            }

            override fun onRelativeMouseMove(dx: Float, dy: Float) {
                callbacks.onRelativeMouseMove(dx, dy)
            }

            override fun onMoveStarted() {
                callbacks.onMoveStarted()
            }

            override fun onMoveEnded() {
                callbacks.onMoveEnded()
            }

            override fun onLeftClick() {
                callbacks.onLeftClick()
            }

            override fun onRightClick() {
                callbacks.onRightClick()
            }

            override fun onDragStarted(button: Int) {
                callbacks.onDragStarted(button)
            }

            override fun onDragEnded(button: Int) {
                callbacks.onDragEnded(button)
            }

            override fun onScroll(vScroll: Float) {
                callbacks.onScroll(vScroll)
            }
        }
    )

    fun start() {
        stop()

        val stopFlag = AtomicBoolean(false)
        val processorSessionId = processor.startSession()
        val sessionId: Long
        synchronized(lifecycleLock) {
            sessionId = ++activeSessionId
            activeStopFlag = stopFlag
        }

        val worker = Thread({
            runGeteventSession(sessionId, processorSessionId, stopFlag)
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
        processor.bumpSessionId()
        processor.resetState(cancelPendingTap = true)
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
        processor.stopSession()

        if (proc != null) {
            terminateProcessQuietly(proc)
        }

        joinQuietly(worker, 350L)
        joinQuietly(errT, 200L)
        processor.resetState(cancelPendingTap = true)
    }

    private fun runGeteventSession(
        sessionId: Long,
        processorSessionId: Long,
        stopFlag: AtomicBoolean
    ) {
        if (stopFlag.get() || sessionId != activeSessionId) return

        val probeResult = runGeteventProbe()
        if (stopFlag.get() || sessionId != activeSessionId) return

        val probeOutput = probeResult.first
        if (probeOutput == null) {
            ControllerStateController.setRawTouchMouseActive(false)
            Logger.log("GeteventTouch", "Gagal probe getevent -p (pakai fallback TouchZone): ${probeResult.second}")
            return
        }

        val candidates = UhidCoreEngine.parseGeteventOutput(probeOutput)
        val selected = UhidCoreEngine.selectBestTouchCandidate(candidates)
        if (selected == null) {
            ControllerStateController.setRawTouchMouseActive(false)
            Logger.log("GeteventTouch", "Device touchscreen/gcore tidak ditemukan; tetap pakai jalur TouchZone.")
            return
        }

        processor.setRawRange(
            hasXRange = selected.maxX > selected.minX,
            minX = selected.minX,
            maxX = selected.maxX,
            hasYRange = selected.maxY > selected.minY,
            minY = selected.minY,
            maxY = selected.maxY
        )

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
            "Jalur geseran & gestur getevent aktif: ${selected.path} (${selected.name}) | " +
                processor.getRawRangeSummary()
        )
        errReader.start()

        var unexpectedStopReason: String? = null
        try {
            BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use { reader ->
                while (!stopFlag.get() && sessionId == activeSessionId) {
                    val line = reader.readLine() ?: break
                    handleGeteventLine(line, sessionId, processorSessionId)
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
            processor.resetState(cancelPendingTap = true)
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

    private fun handleGeteventLine(rawLine: String, sessionId: Long, processorSessionId: Long) {
        if (sessionId != activeSessionId) return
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

        if (isEvAbs) {
            when {
                tokenEquals(rawLine, codeStart, codeEnd, "ABS_MT_SLOT") ||
                    tokenEquals(rawLine, codeStart, codeEnd, "002f") -> {
                    val parsedSlot = parseHexIntSlice(rawLine, valStart, valEnd) ?: 0
                    processor.selectSlot(parsedSlot)
                }

                tokenEquals(rawLine, codeStart, codeEnd, "ABS_MT_TRACKING_ID") ||
                    tokenEquals(rawLine, codeStart, codeEnd, "0039") -> {
                    val tid = parseHexIntSlice(rawLine, valStart, valEnd)
                    processor.onMtTrackingId(tid)
                }

                tokenEquals(rawLine, codeStart, codeEnd, "ABS_MT_POSITION_X") ||
                    tokenEquals(rawLine, codeStart, codeEnd, "0035") -> {
                    val parsedX = parseHexIntSlice(rawLine, valStart, valEnd) ?: return
                    processor.onMtPosX(parsedX)
                }

                tokenEquals(rawLine, codeStart, codeEnd, "ABS_MT_POSITION_Y") ||
                    tokenEquals(rawLine, codeStart, codeEnd, "0036") -> {
                    val parsedY = parseHexIntSlice(rawLine, valStart, valEnd) ?: return
                    processor.onMtPosY(parsedY)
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
                    processor.onBtnTouchUp()
                }
            }
        } else {
            val isSynReport = tokenEquals(rawLine, codeStart, codeEnd, "SYN_REPORT") ||
                tokenEquals(rawLine, codeStart, codeEnd, "0000")
            if (isSynReport && sessionId == activeSessionId) {
                processor.onSynReportFromGetevent(processorSessionId, kernelMs)
            }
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
            arrayOf("/system/bin/getevent", "-p"),
            arrayOf("getevent", "-p"),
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
