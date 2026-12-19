package com.sanny.pointertest

import android.content.Context
import android.os.DeadObjectException
import android.os.RemoteException
import rikka.shizuku.Shizuku
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.lang.reflect.InvocationTargetException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Klien sisi aplikasi untuk berkomunikasi dengan [UhidHelperMain] via stdin / stdout
 * proses Shizuku.newProcess (`app_process`). Mengirim detak jantung berkala (< 3 detik)
 * dan meneruskan event sentuh mentah tanpa socket.
 */
class UhidHelperClient(
    private val appContext: Context,
    private val onTouchLockCallbacks: UhidCoreEngine.TouchLockCallbacks,
    private val onProcessDied: (reason: String) -> Unit
) {

    data class HelperResponse(
        val ok: Boolean,
        val payload: String
    )

    companion object {
        private const val LOG_TAG = "Helper"
        private const val STARTUP_READY_TIMEOUT_MS = 4500L
        private const val COMMAND_TIMEOUT_MS = 2500L
        private const val TOUCH_LOCK_START_TIMEOUT_MS = 4000L
        private const val HEARTBEAT_INTERVAL_MS = 800L
    }

    private val lifecycleLock = Any()
    private val writeLock = Any()
    private val nextReqId = AtomicLong(1L)
    private val pendingResponses = ConcurrentHashMap<Long, CompletableFuture<HelperResponse>>()
    private val closedFlag = AtomicBoolean(false)
    private val stdoutEofFlag = AtomicBoolean(false)
    private val readyReceivedFlag = AtomicBoolean(false)
    private val remoteDeadFlag = AtomicBoolean(false)

    private data class ProcessStatus(
        val isAlive: Boolean,
        val exitLabel: String,
        val remoteDead: Boolean = false
    )

    private var process: Process? = null
    private var stdinStream: BufferedOutputStream? = null
    private var stdoutThread: Thread? = null
    private var stderrThread: Thread? = null
    private var heartbeatThread: Thread? = null
    private var readyFuture: CompletableFuture<Boolean>? = null

    @Volatile
    private var lastStderrLines: String = ""

    @Volatile
    private var firstStdoutLine: String? = null

    @Volatile
    private var firstStderrLine: String? = null

    @Volatile
    var lastError: String = ""
        private set

    @Volatile
    var absRange: IntArray = intArrayOf(0, 0, 0, 0)
        private set

    fun start(): Boolean {
        var spawnedProc: Process? = null
        synchronized(lifecycleLock) {
            if (isAlive() && readyReceivedFlag.get()) return true
            cleanupProcessInternal(sendShutdown = false, notifyDeath = false)
            closedFlag.set(false)
            stdoutEofFlag.set(false)
            readyReceivedFlag.set(false)
            remoteDeadFlag.set(false)
            lastError = ""
            lastStderrLines = ""
            firstStdoutLine = null
            firstStderrLine = null
            absRange = intArrayOf(0, 0, 0, 0)

            val apkPath = appContext.packageCodePath
            val apkFile = File(apkPath)
            val nativeLibDir = appContext.applicationInfo.nativeLibraryDir ?: ""
            val cmd = arrayOf(
                "app_process",
                "-Djava.class.path=$apkPath",
                "/system/bin",
                UhidHelperMain::class.java.name,
                nativeLibDir
            )

            Logger.log(
                LOG_TAG,
                "Perintah dijalankan: ${cmd.joinToString(" ")} | " +
                    "apkAda=${apkFile.exists()} (${apkFile.length()} B) | nativeLibDir=$nativeLibDir"
            )

            val proc = try {
                val method = Shizuku::class.java.getDeclaredMethod(
                    "newProcess",
                    Array<String>::class.java,
                    Array<String>::class.java,
                    String::class.java
                ).apply {
                    isAccessible = true
                }
                method.invoke(null, cmd, null, null) as Process
            } catch (t: Throwable) {
                val actual = (t as? InvocationTargetException)?.targetException ?: t
                lastError = "Gagal Shizuku.newProcess app_process: ${UhidCoreEngine.formatShortStackTrace(actual)}"
                Logger.log(LOG_TAG, lastError)
                return false
            }

            spawnedProc = proc
            val statusNow = checkProcessStatus(
                proc = proc,
                waitMs = 0L,
                ignoreClientFlags = true,
                knownStdoutEof = false
            )
            Logger.log(
                LOG_TAG,
                "Proses dibuat: prosesHidup=${statusNow.isAlive} | exitCode=${statusNow.exitLabel} | info=$proc"
            )

            val ready = CompletableFuture<Boolean>()
            readyFuture = ready
            process = proc
            stdinStream = BufferedOutputStream(proc.outputStream, 4096)

            stdoutThread = Thread({
                readStdoutLoop(proc, ready)
            }, "UhidHelperStdout").apply {
                isDaemon = true
                priority = Thread.MAX_PRIORITY
                start()
            }

            stderrThread = Thread({
                readStderrLoop(proc)
            }, "UhidHelperStderr").apply {
                isDaemon = true
                start()
            }

            heartbeatThread = Thread({
                heartbeatLoop(proc)
            }, "UhidHelperHeartbeat").apply {
                isDaemon = true
                start()
            }
        }

        val readyOk = try {
            readyFuture?.get(STARTUP_READY_TIMEOUT_MS, TimeUnit.MILLISECONDS) == true
        } catch (t: Throwable) {
            val stderrNote = lastStderrLines.ifBlank { "none" }
            val status = spawnedProc?.let { checkProcessStatus(it, waitMs = 100L) }
            val alive = status?.isAlive ?: false
            val exitCode = status?.exitLabel ?: "?"
            lastError = "Helper gagal/timeout startup (${UhidCoreEngine.formatShortStackTrace(t)}) | " +
                "prosesHidup=$alive | exitCode=$exitCode | stdoutEof=${stdoutEofFlag.get()} | " +
                "firstStdout=${firstStdoutLine ?: "<tidak ada>"} | " +
                "firstStderr=${firstStderrLine ?: "<tidak ada>"} | stderr=$stderrNote"
            false
        }

        if (!readyOk) {
            try {
                stderrThread?.join(200L)
            } catch (_: InterruptedException) {}
            val statusAfter = spawnedProc?.let { checkProcessStatus(it, waitMs = 50L) }
            val aliveAfter = statusAfter?.isAlive ?: false
            val exitAfter = statusAfter?.exitLabel ?: "?"
            if (lastError.isBlank()) {
                lastError = "Helper gagal siap | prosesHidup=$aliveAfter | exitCode=$exitAfter | " +
                    "stdoutEof=${stdoutEofFlag.get()} | stderr=${lastStderrLines.ifBlank { "none" }}"
            }
            Logger.log(
                LOG_TAG,
                "Gagal memulai Helper: $lastError | prosesHidup=$aliveAfter | exitCode=$exitAfter | " +
                    "firstStdout=${firstStdoutLine ?: "<tidak ada>"} | firstStderr=${firstStderrLine ?: "<tidak ada>"}"
            )
            close(sendShutdown = false)
            return false
        }
        return true
    }

    fun isAlive(): Boolean {
        val proc = process ?: return false
        if (closedFlag.get() || stdoutEofFlag.get() || remoteDeadFlag.get()) return false
        return safeIsProcessAlive(proc)
    }

    fun ping(): Boolean = sendCommand("PING", timeoutMs = 1500L)?.ok == true

    fun openKeyboard(): Boolean {
        val rsp = sendCommand("OPEN_KBD")
        if (rsp == null) {
            val err = lastError.ifBlank { "Tidak ada respon OPEN_KBD (prosesHidup=${isAlive()})" }
            lastError = err
            Logger.log(LOG_TAG, "OPEN_KBD gagal: $err | prosesHidup=${isAlive()}")
            return false
        }
        if (!rsp.ok) {
            lastError = rsp.payload
        }
        Logger.log(
            LOG_TAG,
            "Hasil buka /dev/uhid & buat keyboard: ok=${rsp.ok} | prosesHidup=${isAlive()} | ${rsp.payload}"
        )
        return rsp.ok
    }

    fun sendKeyReport(modifierMask: Int, keyCodes: ByteArray?): Boolean {
        val csv = if (keyCodes != null && keyCodes.isNotEmpty()) {
            val count = keyCodes.size.coerceAtMost(6)
            buildString {
                for (i in 0 until count) {
                    if (i > 0) append(',')
                    append(keyCodes[i].toInt())
                }
            }
        } else {
            ""
        }
        val rsp = sendCommand("KEY|$modifierMask|$csv") ?: return false
        if (!rsp.ok) {
            lastError = rsp.payload
            Logger.log(LOG_TAG, "KEY gagal: ${rsp.payload}")
        }
        return rsp.ok
    }

    fun closeKeyboard() {
        sendCommand("CLOSE_KBD", timeoutMs = 1000L)
    }

    fun openMouse(): Boolean {
        val rsp = sendCommand("OPEN_MOUSE")
        if (rsp == null) {
            val err = lastError.ifBlank { "Tidak ada respon OPEN_MOUSE (prosesHidup=${isAlive()})" }
            lastError = err
            Logger.log(LOG_TAG, "OPEN_MOUSE gagal: $err | prosesHidup=${isAlive()}")
            return false
        }
        if (!rsp.ok) {
            lastError = rsp.payload
        }
        Logger.log(
            LOG_TAG,
            "Hasil buka /dev/uhid & buat mouse: ok=${rsp.ok} | prosesHidup=${isAlive()} | ${rsp.payload}"
        )
        return rsp.ok
    }

    fun sendMouseReport(buttonsMask: Int, dx: Int, dy: Int, wheel: Int): Boolean {
        val rsp = sendCommand("MOUSE|$buttonsMask|$dx|$dy|$wheel") ?: return false
        if (!rsp.ok) {
            lastError = rsp.payload
            Logger.log(LOG_TAG, "MOUSE gagal: ${rsp.payload}")
        }
        return rsp.ok
    }

    fun closeMouse() {
        sendCommand("CLOSE_MOUSE", timeoutMs = 1000L)
    }

    fun getMouseDebugInfo(): String {
        val rsp = sendCommand("MOUSE_DEBUG", timeoutMs = 1500L)
        return rsp?.payload ?: "helperClosed | prosesHidup=${isAlive()} | lastErr=${lastError.ifBlank { "none" }}"
    }

    fun queryLastError(): String {
        val rsp = sendCommand("LAST_ERR", timeoutMs = 1000L)
        val remote = rsp?.payload ?: ""
        return remote.ifBlank { lastError }
    }

    fun startSystemTouchLock(): Boolean {
        val rsp = sendCommand("LOCK_START", timeoutMs = TOUCH_LOCK_START_TIMEOUT_MS) ?: return false
        if (!rsp.ok) {
            lastError = rsp.payload
            Logger.log(LOG_TAG, "LOCK_START gagal: ${rsp.payload}")
            return false
        }
        val parts = rsp.payload.split(',')
        if (parts.size == 4) {
            val parsed = IntArray(4) { i -> parts[i].trim().toIntOrNull() ?: 0 }
            absRange = parsed
        }
        return true
    }

    fun sendTouchLockHeartbeat() {
        writeRawLine("HB")
    }

    fun stopSystemTouchLock(reason: String) {
        val clean = reason.replace('\r', ' ').replace('\n', ' ').replace('|', '/')
        sendCommand("LOCK_STOP|$clean", timeoutMs = 1500L)
    }

    fun close(sendShutdown: Boolean = true) {
        synchronized(lifecycleLock) {
            cleanupProcessInternal(sendShutdown = sendShutdown, notifyDeath = false)
        }
    }

    private fun isRemoteDeathException(t: Throwable): Boolean {
        return t is DeadObjectException ||
            t is RemoteException ||
            t.cause is DeadObjectException ||
            t.cause is RemoteException
    }

    private fun checkProcessStatus(
        proc: Process,
        waitMs: Long = 0L,
        ignoreClientFlags: Boolean = false,
        knownStdoutEof: Boolean? = null
    ): ProcessStatus {
        val isCurrent = proc === process
        val stdoutEof = knownStdoutEof ?: (isCurrent && stdoutEofFlag.get())
        if (!ignoreClientFlags && isCurrent && (closedFlag.get() || remoteDeadFlag.get())) {
            val label = when {
                closedFlag.get() -> "ditutup client"
                else -> "mati (remote exception)"
            }
            return ProcessStatus(isAlive = false, exitLabel = label, remoteDead = remoteDeadFlag.get())
        }

        var waitFinished = false
        if (waitMs > 0L) {
            try {
                waitFinished = proc.waitFor(waitMs, TimeUnit.MILLISECONDS)
            } catch (_: IllegalArgumentException) {
                // ShizukuRemoteProcess dapat melempar IllegalArgumentException pada waitFor/exitValue saat masih berjalan
                waitFinished = false
            } catch (t: Throwable) {
                if (isRemoteDeathException(t)) {
                    if (!ignoreClientFlags && isCurrent) {
                        remoteDeadFlag.set(true)
                    }
                    return ProcessStatus(
                        isAlive = false,
                        exitLabel = "mati:${t.javaClass.simpleName}",
                        remoteDead = true
                    )
                }
                waitFinished = false
            }
        }

        return try {
            val code = proc.exitValue()
            ProcessStatus(isAlive = false, exitLabel = code.toString())
        } catch (_: IllegalThreadStateException) {
            if (stdoutEof) {
                ProcessStatus(isAlive = false, exitLabel = "masih berjalan (namun stdout EOF)")
            } else {
                ProcessStatus(isAlive = true, exitLabel = "masih berjalan")
            }
        } catch (_: IllegalArgumentException) {
            // Pada ShizukuRemoteProcess di beberapa perangkat/versi, exitValue() melempar
            // IllegalArgumentException saat proses masih jalan. Anggap hidup kecuali stdout
            // sudah EOF atau waitFor singkat memastikan proses sudah selesai.
            when {
                stdoutEof -> ProcessStatus(
                    isAlive = false,
                    exitLabel = "tidak terbaca (IllegalArgumentException, stdout EOF)"
                )
                waitFinished -> ProcessStatus(
                    isAlive = false,
                    exitLabel = "selesai (exitValue IllegalArgumentException)"
                )
                else -> ProcessStatus(
                    isAlive = true,
                    exitLabel = "masih berjalan (exitValue IllegalArgumentException)"
                )
            }
        } catch (t: Throwable) {
            val remoteDead = isRemoteDeathException(t)
            if (remoteDead && !ignoreClientFlags && isCurrent) {
                remoteDeadFlag.set(true)
            }
            val label = if (remoteDead) {
                "mati:${t.javaClass.simpleName}"
            } else {
                "err:${t.javaClass.simpleName}"
            }
            ProcessStatus(isAlive = false, exitLabel = label, remoteDead = remoteDead)
        }
    }

    private fun safeIsProcessAlive(
        proc: Process,
        ignoreClientFlags: Boolean = false
    ): Boolean {
        return checkProcessStatus(proc = proc, waitMs = 0L, ignoreClientFlags = ignoreClientFlags).isAlive
    }

    private fun sendCommand(cmdWithArgs: String, timeoutMs: Long = COMMAND_TIMEOUT_MS): HelperResponse? {
        val proc = process
        val status = proc?.let { checkProcessStatus(it, waitMs = 0L) }
        val trulyDead = closedFlag.get() ||
            stdoutEofFlag.get() ||
            remoteDeadFlag.get() ||
            proc == null ||
            status?.isAlive != true
        if (trulyDead) {
            val procNote = proc?.let {
                val diagStatus = checkProcessStatus(it, waitMs = 50L)
                "prosesHidup=${diagStatus.isAlive}, stdoutEof=${stdoutEofFlag.get()}, siap=${readyReceivedFlag.get()}, exit=${diagStatus.exitLabel}"
            } ?: "process=null"
            lastError = "Perintah $cmdWithArgs dibatalkan: Helper tidak hidup ($procNote | lastErr=${lastError.ifBlank { "none" }})"
            Logger.log(LOG_TAG, lastError)
            return null
        }
        val id = nextReqId.getAndIncrement()
        val future = CompletableFuture<HelperResponse>()
        pendingResponses[id] = future
        val line = "REQ|$id|$cmdWithArgs"
        if (!writeRawLine(line)) {
            pendingResponses.remove(id)
            return null
        }
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (t: Throwable) {
            pendingResponses.remove(id)
            val diagStatus = process?.let { checkProcessStatus(it, waitMs = 50L) }
            val procAlive = diagStatus?.isAlive ?: false
            val exitCode = diagStatus?.exitLabel ?: "?"
            lastError = "Timeout/error perintah ($cmdWithArgs): ${UhidCoreEngine.formatShortStackTrace(t)} | " +
                "prosesHidup=$procAlive | stdoutEof=${stdoutEofFlag.get()} | exitCode=$exitCode | " +
                "stderr=${lastStderrLines.ifBlank { "none" }}"
            Logger.log(LOG_TAG, lastError)
            null
        }
    }

    private fun writeRawLine(line: String): Boolean {
        return synchronized(writeLock) {
            val out = stdinStream
            if (out == null) {
                lastError = "stdin Helper null saat mengirim perintah"
                return@synchronized false
            }
            try {
                out.write(line.toByteArray(StandardCharsets.UTF_8))
                out.write('\n'.code)
                out.flush()
                true
            } catch (t: Throwable) {
                if (isRemoteDeathException(t)) {
                    remoteDeadFlag.set(true)
                }
                lastError = "Gagal menulis ke stdin Helper: ${UhidCoreEngine.formatShortStackTrace(t)}"
                Logger.log(LOG_TAG, lastError)
                false
            }
        }
    }

    private fun heartbeatLoop(proc: Process) {
        while (!closedFlag.get() && process === proc) {
            try {
                Thread.sleep(HEARTBEAT_INTERVAL_MS)
            } catch (_: InterruptedException) {
                if (closedFlag.get()) break
            }
            if (closedFlag.get() || process !== proc) break
            if (!isAlive()) break
            writeRawLine("HB")
        }
    }

    private fun readStdoutLoop(proc: Process, ready: CompletableFuture<Boolean>) {
        var unexpectedReason: String? = null
        var sawAnyLine = false
        try {
            BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (!sawAnyLine) {
                        sawAnyLine = true
                        firstStdoutLine = line
                        Logger.log(LOG_TAG, "Baris pertama stdout: $line")
                    }
                    handleProtocolLine(proc, line, ready)
                }
                if (!sawAnyLine) {
                    firstStdoutLine = "<EOF kosong>"
                    Logger.log(LOG_TAG, "Baris pertama stdout: <EOF kosong> (tidak ada output stdout)")
                }
            }
        } catch (t: Throwable) {
            if (!closedFlag.get()) {
                val trace = UhidCoreEngine.formatShortStackTrace(t)
                unexpectedReason = trace
                Logger.log(LOG_TAG, "Error membaca stdout Helper: $trace")
            }
        } finally {
            if (process === proc) {
                stdoutEofFlag.set(true)
            }
            val wasIntentional = closedFlag.get()
            if (!wasIntentional) {
                try {
                    stderrThread?.join(250L)
                } catch (_: InterruptedException) {}
            }
            val status = checkProcessStatus(
                proc = proc,
                waitMs = if (wasIntentional) 0L else 150L,
                knownStdoutEof = true
            )
            val exitCode = status.exitLabel
            val aliveNow = status.isAlive
            if (!ready.isDone) {
                val errSuffix = lastStderrLines.ifBlank { unexpectedReason ?: "stdout EOF" }
                lastError = "Helper berhenti sebelum siap ($errSuffix) | prosesHidup=$aliveNow | exitCode=$exitCode"
                Logger.log(LOG_TAG, lastError)
                ready.complete(false)
            }
            failAllPending("Helper stdout berakhir (exitCode=$exitCode)")
            if (!wasIntentional) {
                val reason = buildString {
                    append("exitCode=").append(exitCode)
                    append(" | prosesHidup=").append(aliveNow)
                    if (!unexpectedReason.isNullOrBlank()) {
                        append(" | ").append(unexpectedReason)
                    } else if (lastStderrLines.isNotBlank()) {
                        append(" | stderr=").append(lastStderrLines)
                    } else {
                        append(" | stdout_eof")
                    }
                }
                Logger.log(LOG_TAG, "Proses Helper keluar/berhenti tak terduga: $reason")
                synchronized(lifecycleLock) {
                    if (process === proc) {
                        cleanupProcessInternal(sendShutdown = false, notifyDeath = false)
                    }
                }
                onProcessDied(reason)
            }
        }
    }

    private fun handleProtocolLine(proc: Process, line: String, ready: CompletableFuture<Boolean>) {
        if (line.startsWith("RSP|")) {
            val parts = line.split('|', limit = 4)
            if (parts.size >= 3) {
                val reqId = parts[1].toLongOrNull() ?: return
                val ok = parts[2] == "1"
                val payload = if (parts.size >= 4) parts[3] else ""
                val future = pendingResponses.remove(reqId)
                future?.complete(HelperResponse(ok, payload))
            }
            return
        }

        if (line.startsWith("EVT|READY|")) {
            val parts = line.split('|', limit = 5)
            val pid = parts.getOrNull(2) ?: "?"
            val jniReady = parts.getOrNull(3) == "1"
            val jniDetail = parts.getOrNull(4) ?: ""
            if (process === proc) {
                readyReceivedFlag.set(true)
            }
            val status = checkProcessStatus(proc, waitMs = 0L, knownStdoutEof = false)
            Logger.log(
                LOG_TAG,
                "Helper siap (pid=$pid | prosesHidup=${status.isAlive} | siap=true | exitCode=${status.exitLabel} | jniTouchGrab=$jniReady | detail=$jniDetail)"
            )
            ready.complete(true)
            return
        }

        if (line.startsWith("EVT|ERR|")) {
            val detail = line.removePrefix("EVT|ERR|")
            lastError = "Error di proses Helper: $detail"
            Logger.log(LOG_TAG, lastError)
            if (!ready.isDone) {
                ready.complete(false)
            }
            return
        }

        if (line.startsWith("EVT|TOUCH|")) {
            val parts = line.split('|', limit = 10)
            if (parts.size >= 10) {
                val rawDelta = parts[2].toIntOrNull() ?: 0
                val synDelta = parts[3].toIntOrNull() ?: 0
                val slots = parseIntCsv(parts[4])
                val tids = parseIntCsv(parts[5])
                val xs = parseIntCsv(parts[6])
                val ys = parseIntCsv(parts[7])
                val acts = parseIntCsv(parts[8])
                val elapsedMs = parts[9].toLongOrNull() ?: 0L
                onTouchLockCallbacks.onTouchBatch(
                    rawDelta,
                    synDelta,
                    slots,
                    tids,
                    xs,
                    ys,
                    acts,
                    elapsedMs
                )
            }
            return
        }

        if (line.startsWith("EVT|LOCK_DONE|")) {
            val parts = line.split('|', limit = 6)
            val success = parts.getOrNull(2) == "1"
            val reason = parts.getOrNull(3) ?: ""
            val restored = parts.getOrNull(4) == "1"
            val errMsg = parts.getOrNull(5) ?: ""
            onTouchLockCallbacks.onTouchLockCompleted(success, reason, errMsg, restored)
            return
        }

        Logger.log(LOG_TAG, "Stdout Helper lain: $line")
    }

    private fun readStderrLoop(proc: Process) {
        val recent = ArrayList<String>(12)
        var loggedFirst = false
        try {
            BufferedReader(InputStreamReader(proc.errorStream, StandardCharsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    val clean = line.trimEnd('\r')
                    if (!loggedFirst) {
                        loggedFirst = true
                        firstStderrLine = clean.ifBlank { "<baris kosong>" }
                        Logger.log(LOG_TAG, "Baris pertama stderr: ${firstStderrLine}")
                    }
                    if (recent.size >= 12) recent.removeAt(0)
                    recent.add(clean)
                    lastStderrLines = recent.joinToString(" | ")
                    Logger.log(LOG_TAG, "STDERR: $clean")
                }
            }
        } catch (t: Throwable) {
            if (!closedFlag.get()) {
                Logger.log(
                    LOG_TAG,
                    "Error membaca stderr Helper: ${UhidCoreEngine.formatShortStackTrace(t)}"
                )
            }
        }
    }

    private fun parseIntCsv(csv: String): IntArray {
        if (csv.isEmpty()) return IntArray(0)
        var count = 1
        for (i in csv.indices) {
            if (csv[i] == ',') count++
        }
        val arr = IntArray(count)
        var idx = 0
        var acc = 0
        var sign = 1
        var hasDigit = false
        for (i in 0..csv.length) {
            val ch = if (i < csv.length) csv[i] else ','
            if (ch == ',') {
                arr[idx++] = if (hasDigit) acc * sign else 0
                acc = 0
                sign = 1
                hasDigit = false
            } else if (ch == '-' && !hasDigit) {
                sign = -1
            } else if (ch in '0'..'9') {
                acc = acc * 10 + (ch - '0')
                hasDigit = true
            }
        }
        return if (idx == arr.size) arr else arr.copyOf(idx)
    }

    private fun failAllPending(reason: String) {
        val entries = pendingResponses.entries.toList()
        for ((id, future) in entries) {
            pendingResponses.remove(id, future)
            if (!future.isDone) {
                future.complete(HelperResponse(false, reason))
            }
        }
    }

    private fun cleanupProcessInternal(sendShutdown: Boolean, @Suppress("UNUSED_PARAMETER") notifyDeath: Boolean) {
        val proc = process
        if (sendShutdown && proc != null && !closedFlag.get()) {
            try {
                val id = nextReqId.getAndIncrement()
                val future = CompletableFuture<HelperResponse>()
                pendingResponses[id] = future
                if (writeRawLine("REQ|$id|SHUTDOWN")) {
                    try {
                        future.get(350L, TimeUnit.MILLISECONDS)
                    } catch (_: Throwable) {}
                }
                pendingResponses.remove(id)
            } catch (_: Throwable) {}
        }

        closedFlag.set(true)
        process = null
        readyFuture = null
        failAllPending("Helper ditutup")

        val out = stdinStream
        stdinStream = null
        if (out != null) {
            try { out.close() } catch (_: Throwable) {}
        }

        if (proc != null) {
            try { proc.inputStream.close() } catch (_: Throwable) {}
            try { proc.errorStream.close() } catch (_: Throwable) {}
            try { proc.destroy() } catch (_: Throwable) {}
            try {
                if (safeIsProcessAlive(proc, ignoreClientFlags = true)) {
                    proc.destroyForcibly()
                }
            } catch (_: Throwable) {}
        }

        heartbeatThread?.interrupt()
        heartbeatThread = null
        stdoutThread = null
        stderrThread = null
    }
}
