package com.sanny.pointertest

import android.os.Build
import android.os.SystemClock
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.InvocationTargetException
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Monitor diagnostik sementara (v1.7):
 * Menjalankan "getevent -lt" pada perangkat touchscreen (prioritas gcore) lewat Shizuku.newProcess
 * di thread terpisah dan hanya mencatat ke log: kapan jari turun, jumlah event per 200 ms,
 * kapan jari diangkat, dan jedanya. Tidak memengaruhi pergerakan mouse atau fitur lain.
 */
class TouchGeteventDiagnosticMonitor {

    private data class InputDeviceCandidate(
        val path: String,
        val name: String,
        val hasMtX: Boolean,
        val hasMtY: Boolean,
        val hasDirectProp: Boolean
    ) {
        val isGcore: Boolean get() = name.contains("gcore", ignoreCase = true)
        val isMultitouch: Boolean get() = hasMtX && hasMtY
    }

    private val lifecycleLock = Any()
    private val statsLock = Any()

    @Volatile
    private var activeSessionId = 0L

    private var activeProcess: Process? = null
    private var workerThread: Thread? = null
    private var stderrThread: Thread? = null
    private var tickerThread: Thread? = null
    private var activeStopFlag: AtomicBoolean? = null

    // State parsing sentuhan dan metrik jeda (dilindungi statsLock)
    private var currentSlot = 0
    private val activeSlots = HashSet<Int>()
    private var btnTouchDown: Boolean? = null

    private var isTouching = false
    private var downUptimeMs = 0L
    private var downKernelMs: Double? = null
    private var lastUpUptimeMs = 0L
    private var lastUpKernelMs: Double? = null

    private var lastEventUptimeMs = 0L
    private var prevSynUptimeMs = 0L
    private var prevSynKernelMs: Double? = null

    private var bucketIndex = 0
    private var bucketEventCount = 0
    private var bucketSynCount = 0
    private var bucketMinSynGapKernelMs = Double.MAX_VALUE
    private var bucketMaxSynGapKernelMs = 0.0
    private var bucketMaxSynGapUptimeMs = 0L

    private var totalEventCount = 0
    private var totalSynCount = 0
    private var touchMaxSynGapKernelMs = 0.0
    private var touchMaxSynGapUptimeMs = 0L
    private var touchSumSynGapKernelMs = 0.0
    private var touchSynGapSamples = 0

    fun start() {
        stop()

        val stopFlag = AtomicBoolean(false)
        val sessionId: Long
        synchronized(lifecycleLock) {
            sessionId = ++activeSessionId
            activeStopFlag = stopFlag
        }
        resetTouchStateLockedWrap()

        val worker = Thread({
            runDiagnosticSession(sessionId, stopFlag)
        }, "GeteventDiagWorker").apply {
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
        synchronized(lifecycleLock) {
            activeSessionId++
            activeStopFlag?.set(true)
        }
    }

    fun stop() {
        val proc: Process?
        val worker: Thread?
        val errT: Thread?
        val tickT: Thread?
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
            tickT = tickerThread
            tickerThread = null
        }

        stopFlag?.set(true)
        tickT?.interrupt()

        if (proc != null) {
            terminateProcessQuietly(proc)
        }

        joinQuietly(tickT, 200L)
        joinQuietly(worker, 350L)
        joinQuietly(errT, 200L)
        resetTouchStateLockedWrap()
    }

    private fun resetTouchStateLockedWrap() {
        synchronized(statsLock) {
            currentSlot = 0
            activeSlots.clear()
            btnTouchDown = null
            isTouching = false
            downUptimeMs = 0L
            downKernelMs = null
            lastUpUptimeMs = 0L
            lastUpKernelMs = null
            lastEventUptimeMs = 0L
            prevSynUptimeMs = 0L
            prevSynKernelMs = null
            resetBucketCountersLocked()
            bucketIndex = 0
            totalEventCount = 0
            totalSynCount = 0
            touchMaxSynGapKernelMs = 0.0
            touchMaxSynGapUptimeMs = 0L
            touchSumSynGapKernelMs = 0.0
            touchSynGapSamples = 0
        }
    }

    private fun resetBucketCountersLocked() {
        bucketEventCount = 0
        bucketSynCount = 0
        bucketMinSynGapKernelMs = Double.MAX_VALUE
        bucketMaxSynGapKernelMs = 0.0
        bucketMaxSynGapUptimeMs = 0L
    }

    private fun runDiagnosticSession(sessionId: Long, stopFlag: AtomicBoolean) {
        if (stopFlag.get() || sessionId != activeSessionId) return

        val probeResult = runGeteventProbe()
        if (stopFlag.get() || sessionId != activeSessionId) return

        val probeOutput = probeResult.first
        if (probeOutput == null) {
            Logger.log("GeteventDiag", "Gagal probe getevent -lp: ${probeResult.second}")
            return
        }

        val candidates = parseGeteventProbe(probeOutput)
        val selected = selectTouchCandidate(candidates)
        if (selected == null) {
            val summary = if (candidates.isEmpty()) {
                "tidak ada device /dev/input/event*"
            } else {
                candidates.joinToString("; ") { "${it.path}(${it.name})" }
            }
            Logger.log("GeteventDiag", "Device touchscreen/gcore tidak ditemukan. Daftar: $summary")
            return
        }

        Logger.log(
            "GeteventDiag",
            "Device terpilih: ${selected.path} | name=\"${selected.name}\" | gcore=${selected.isGcore} | mt=${selected.isMultitouch}"
        )

        val commands = listOf(
            arrayOf("/system/bin/getevent", "-lt", selected.path),
            arrayOf("getevent", "-lt", selected.path)
        )

        var startedProc: Process? = null
        var startedCmdLabel = ""
        var lastStartErr = ""

        for (cmd in commands) {
            if (stopFlag.get() || sessionId != activeSessionId) return
            try {
                startedProc = invokeShizukuNewProcess(cmd)
                startedCmdLabel = cmd.joinToString(" ")
                break
            } catch (t: Throwable) {
                val actual = unwrapThrowable(t)
                lastStartErr = "${actual.javaClass.simpleName}: ${actual.message}"
            }
        }

        val proc = startedProc
        if (proc == null) {
            Logger.log("GeteventDiag", "Gagal menjalankan getevent -lt: $lastStartErr")
            return
        }

        val errReader = Thread({
            readStderrLoop(proc, stopFlag)
        }, "GeteventDiagErr").apply {
            isDaemon = true
        }

        val ticker = Thread({
            run200msTickerLoop(sessionId, stopFlag)
        }, "GeteventDiagTick").apply {
            isDaemon = true
        }

        var attached = false
        synchronized(lifecycleLock) {
            if (!stopFlag.get() && sessionId == activeSessionId) {
                activeProcess = proc
                stderrThread = errReader
                tickerThread = ticker
                attached = true
            }
        }

        if (!attached) {
            terminateProcessQuietly(proc)
            return
        }

        Logger.log("GeteventDiag", "Mulai stream: $startedCmdLabel (mode diagnostik saja, tidak menggerakkan mouse)")
        errReader.start()
        ticker.start()

        try {
            BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use { reader ->
                while (!stopFlag.get() && sessionId == activeSessionId) {
                    val line = reader.readLine() ?: break
                    handleGeteventLine(line, sessionId)
                }
            }
        } catch (t: Throwable) {
            if (!stopFlag.get() && sessionId == activeSessionId) {
                Logger.log("GeteventDiag", "Stream getevent berhenti/error: ${t.javaClass.simpleName} - ${t.message}")
            }
        } finally {
            stopFlag.set(true)
            ticker.interrupt()
            terminateProcessQuietly(proc)
            val exitCode = try {
                proc.waitFor()
            } catch (_: Throwable) {
                -1
            }
            joinQuietly(errReader, 150L)
            joinQuietly(ticker, 150L)
            synchronized(lifecycleLock) {
                if (activeProcess === proc) activeProcess = null
                if (stderrThread === errReader) stderrThread = null
                if (tickerThread === ticker) tickerThread = null
            }
            Logger.log("GeteventDiag", "Proses getevent -lt ditutup (exitCode=$exitCode)")
        }
    }

    private fun readStderrLoop(proc: Process, stopFlag: AtomicBoolean) {
        try {
            BufferedReader(InputStreamReader(proc.errorStream, StandardCharsets.UTF_8)).use { reader ->
                while (!stopFlag.get()) {
                    val line = reader.readLine() ?: break
                    if (line.isNotBlank()) {
                        Logger.log("GeteventDiag", "STDERR: $line")
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun run200msTickerLoop(sessionId: Long, stopFlag: AtomicBoolean) {
        while (!stopFlag.get() && sessionId == activeSessionId) {
            try {
                Thread.sleep(200L)
            } catch (_: InterruptedException) {
                if (stopFlag.get() || sessionId != activeSessionId) break
                continue
            }
            if (stopFlag.get() || sessionId != activeSessionId) break
            flush200msBucketIfTouching(sessionId)
        }
    }

    private fun flush200msBucketIfTouching(sessionId: Long) {
        val logMsg: String?
        synchronized(statsLock) {
            if (sessionId != activeSessionId || !isTouching) {
                return
            }
            bucketIndex++
            val idx = bucketIndex
            val evCount = bucketEventCount
            val synCount = bucketSynCount
            val minGapK = if (bucketMinSynGapKernelMs == Double.MAX_VALUE) null else bucketMinSynGapKernelMs
            val maxGapK = bucketMaxSynGapKernelMs
            val maxGapA = bucketMaxSynGapUptimeMs
            val silentMs = (SystemClock.uptimeMillis() - lastEventUptimeMs).coerceAtLeast(0L)
            resetBucketCountersLocked()

            logMsg = if (evCount == 0) {
                "200ms #$idx | event=0 | syn=0 | jedaDiam=${silentMs}ms"
            } else {
                val minLabel = if (minGapK != null) String.format(Locale.US, "%.1f", minGapK) else "n/a"
                val maxKLabel = String.format(Locale.US, "%.1f", maxGapK)
                "200ms #$idx | event=$evCount | syn=$synCount | " +
                    "jedaSynMin=${minLabel}ms | jedaSynMaxKernel=${maxKLabel}ms | jedaSynMaxApp=${maxGapA}ms"
            }
        }
        if (logMsg != null) {
            Logger.log("GeteventDiag", logMsg)
        }
    }

    private fun handleGeteventLine(rawLine: String, sessionId: Long) {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty()) return

        var kernelMs: Double? = null
        var rest = trimmed
        if (rest.startsWith("[")) {
            val closeIdx = rest.indexOf(']')
            if (closeIdx > 1) {
                val tsStr = rest.substring(1, closeIdx).trim()
                kernelMs = parseKernelTimestampMs(tsStr)
                rest = rest.substring(closeIdx + 1).trimStart()
            }
        }

        if (rest.isEmpty()) return
        val tokens = rest.split(Regex("\\s+"))
        val offset = if (tokens.size >= 4 && tokens[0].startsWith("/dev/input/")) 1 else 0
        if (tokens.size - offset < 3) return

        val typeStr = tokens[offset]
        val codeStr = tokens[offset + 1]
        val valStr = tokens[offset + 2]

        if (!typeStr.startsWith("EV_") && !typeStr.matches(Regex("[0-9a-fA-F]{4}"))) {
            return
        }

        val nowUptimeMs = SystemClock.uptimeMillis()
        var downLogMsg: String? = null
        var upLogMsg: String? = null

        synchronized(statsLock) {
            if (sessionId != activeSessionId) return

            var downTrigger: String? = null
            var upTrigger: String? = null

            val isEvAbs = typeStr == "EV_ABS" || typeStr == "0003"
            val isEvKey = typeStr == "EV_KEY" || typeStr == "0001"
            val isEvSyn = typeStr == "EV_SYN" || typeStr == "0000"

            if (isEvAbs) {
                when (codeStr) {
                    "ABS_MT_SLOT", "002f" -> {
                        currentSlot = parseHexInt(valStr) ?: 0
                    }
                    "ABS_MT_TRACKING_ID", "0039" -> {
                        val isLift = isTrackingLift(valStr)
                        if (isLift) {
                            activeSlots.remove(currentSlot)
                            if (isTouching && activeSlots.isEmpty() && btnTouchDown != true) {
                                upTrigger = "ABS_MT_TRACKING_ID_LIFT"
                            }
                        } else {
                            activeSlots.add(currentSlot)
                            if (!isTouching) {
                                downTrigger = "ABS_MT_TRACKING_ID"
                            }
                        }
                    }
                }
            } else if (isEvKey) {
                if (codeStr == "BTN_TOUCH" || codeStr == "014a") {
                    val isDown = valStr.equals("DOWN", ignoreCase = true) ||
                        valStr == "1" ||
                        valStr == "00000001"
                    val isUp = valStr.equals("UP", ignoreCase = true) ||
                        valStr == "0" ||
                        valStr == "00000000"
                    if (isDown) {
                        btnTouchDown = true
                        if (!isTouching) {
                            downTrigger = "BTN_TOUCH_DOWN"
                        }
                    } else if (isUp) {
                        btnTouchDown = false
                        activeSlots.clear()
                        if (isTouching) {
                            upTrigger = "BTN_TOUCH_UP"
                        }
                    }
                }
            }

            if (downTrigger != null && !isTouching) {
                isTouching = true
                downUptimeMs = nowUptimeMs
                downKernelMs = kernelMs
                lastEventUptimeMs = nowUptimeMs
                prevSynUptimeMs = 0L
                prevSynKernelMs = null
                resetBucketCountersLocked()
                bucketIndex = 0
                totalEventCount = 0
                totalSynCount = 0
                touchMaxSynGapKernelMs = 0.0
                touchMaxSynGapUptimeMs = 0L
                touchSumSynGapKernelMs = 0.0
                touchSynGapSamples = 0

                val gapSinceUpStr = when {
                    lastUpKernelMs != null && kernelMs != null -> {
                        val gapK = (kernelMs - lastUpKernelMs!!).coerceAtLeast(0.0)
                        String.format(Locale.US, "%.1fms", gapK)
                    }
                    lastUpUptimeMs > 0L -> "${(nowUptimeMs - lastUpUptimeMs).coerceAtLeast(0L)}ms"
                    else -> "pertama"
                }
                val kLabel = if (kernelMs != null) String.format(Locale.US, "%.3fs", kernelMs / 1000.0) else "n/a"
                downLogMsg = "Jari TURUN | trigger=$downTrigger | kTime=$kLabel | jedaSejakAngkat=$gapSinceUpStr | slotAktif=${activeSlots.size}"
            }

            if (isTouching) {
                bucketEventCount++
                totalEventCount++
                lastEventUptimeMs = nowUptimeMs

                val isSynReport = isEvSyn && (codeStr == "SYN_REPORT" || codeStr == "0000")
                if (isSynReport) {
                    bucketSynCount++
                    totalSynCount++

                    if (prevSynKernelMs != null && kernelMs != null) {
                        val gapK = (kernelMs - prevSynKernelMs!!).coerceAtLeast(0.0)
                        if (gapK < bucketMinSynGapKernelMs) bucketMinSynGapKernelMs = gapK
                        if (gapK > bucketMaxSynGapKernelMs) bucketMaxSynGapKernelMs = gapK
                        if (gapK > touchMaxSynGapKernelMs) touchMaxSynGapKernelMs = gapK
                        touchSumSynGapKernelMs += gapK
                        touchSynGapSamples++
                    }
                    if (prevSynUptimeMs > 0L) {
                        val gapA = (nowUptimeMs - prevSynUptimeMs).coerceAtLeast(0L)
                        if (gapA > bucketMaxSynGapUptimeMs) bucketMaxSynGapUptimeMs = gapA
                        if (gapA > touchMaxSynGapUptimeMs) touchMaxSynGapUptimeMs = gapA
                    }
                    prevSynKernelMs = kernelMs
                    prevSynUptimeMs = nowUptimeMs

                    val shouldLiftAtSyn = (btnTouchDown == false && activeSlots.isEmpty()) ||
                        (btnTouchDown == null && activeSlots.isEmpty())
                    if (shouldLiftAtSyn) {
                        upTrigger = upTrigger ?: "SYN_ALL_UP"
                    }
                }
            }

            if (upTrigger != null && isTouching && (isEvSyn || upTrigger == "BTN_TOUCH_UP" || activeSlots.isEmpty())) {
                // Tunggu SYN_REPORT jika baru menerima ABS_MT_TRACKING_ID_LIFT / BTN_TOUCH_UP agar event penutup ikut terhitung
                val finalizeNow = isEvSyn
                if (finalizeNow) {
                    isTouching = false
                    lastUpUptimeMs = nowUptimeMs
                    lastUpKernelMs = kernelMs

                    val durApp = (nowUptimeMs - downUptimeMs).coerceAtLeast(0L)
                    val durKernelStr = if (downKernelMs != null && kernelMs != null) {
                        String.format(Locale.US, "%.1fms", (kernelMs - downKernelMs!!).coerceAtLeast(0.0))
                    } else {
                        "n/a"
                    }
                    val maxKStr = String.format(Locale.US, "%.1fms", touchMaxSynGapKernelMs)
                    val avgKStr = if (touchSynGapSamples > 0) {
                        String.format(Locale.US, "%.1fms", touchSumSynGapKernelMs / touchSynGapSamples)
                    } else {
                        "n/a"
                    }
                    upLogMsg = "Jari DIANGKAT | trigger=$upTrigger | durasiKernel=$durKernelStr | durasiApp=${durApp}ms | " +
                        "totalEvent=$totalEventCount | totalSyn=$totalSynCount | " +
                        "jedaSynMaxKernel=$maxKStr | jedaSynMaxApp=${touchMaxSynGapUptimeMs}ms | jedaSynRata2=$avgKStr"
                    resetBucketCountersLocked()
                }
            }
        }

        if (downLogMsg != null) {
            Logger.log("GeteventDiag", downLogMsg!!)
        }
        if (upLogMsg != null) {
            Logger.log("GeteventDiag", upLogMsg!!)
        }
    }

    private fun parseKernelTimestampMs(ts: String): Double? {
        val dotIdx = ts.indexOf('.')
        if (dotIdx <= 0) return ts.toDoubleOrNull()?.times(1000.0)
        val sec = ts.substring(0, dotIdx).toLongOrNull() ?: return null
        val fracStr = ts.substring(dotIdx + 1)
        val frac = fracStr.toDoubleOrNull() ?: return null
        val denom = Math.pow(10.0, (fracStr.length - 3).toDouble())
        return (sec * 1000.0) + (frac / denom)
    }

    private fun isTrackingLift(valStr: String): Boolean {
        if (valStr.equals("ffffffff", ignoreCase = true) || valStr == "-1") return true
        val cleaned = valStr.removePrefix("0x").removePrefix("0X")
        val parsed = cleaned.toLongOrNull(16) ?: return false
        return parsed == 0xffffffffL
    }

    private fun parseHexInt(valStr: String): Int? {
        val cleaned = valStr.removePrefix("0x").removePrefix("0X")
        return cleaned.toLongOrNull(16)?.toInt() ?: valStr.toIntOrNull()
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
        var hasDirect = false

        fun flush() {
            val path = currentPath ?: return
            list.add(
                InputDeviceCandidate(
                    path = path,
                    name = currentName,
                    hasMtX = hasMtX,
                    hasMtY = hasMtY,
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
                hasDirect = false
            } else if (currentPath != null) {
                if (line.startsWith("name:")) {
                    currentName = line.substringAfter("name:").trim().trim('"')
                } else {
                    if (line.contains("ABS_MT_POSITION_X") || Regex("\\b0035\\s*:").containsMatchIn(line)) {
                        hasMtX = true
                    }
                    if (line.contains("ABS_MT_POSITION_Y") || Regex("\\b0036\\s*:").containsMatchIn(line)) {
                        hasMtY = true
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
