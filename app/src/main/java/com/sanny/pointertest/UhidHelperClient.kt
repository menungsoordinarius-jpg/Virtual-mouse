package com.sanny.pointertest

import android.content.Context
import rikka.shizuku.Shizuku
import java.io.BufferedOutputStream
import java.io.BufferedReader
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

    private var process: Process? = null
    private var stdinStream: BufferedOutputStream? = null
    private var stdoutThread: Thread? = null
    private var stderrThread: Thread? = null
    private var heartbeatThread: Thread? = null
    private var readyFuture: CompletableFuture<Boolean>? = null

    @Volatile
    private var lastStderrLines: String = ""

    @Volatile
    var lastError: String = ""
        private set

    @Volatile
    var absRange: IntArray = intArrayOf(0, 0, 0, 0)
        private set

    fun start(): Boolean {
        synchronized(lifecycleLock) {
            if (isAlive()) return true
            cleanupProcessInternal(sendShutdown = false, notifyDeath = false)
            closedFlag.set(false)
            lastError = ""
            lastStderrLines = ""
            absRange = intArrayOf(0, 0, 0, 0)

            val apkPath = appContext.packageCodePath
            val nativeLibDir = appContext.applicationInfo.nativeLibraryDir ?: ""
            val cmd = arrayOf(
                "app_process",
                "-Djava.class.path=$apkPath",
                "/system/bin",
                UhidHelperMain::class.java.name,
                nativeLibDir
            )

            Logger.log(
                "UhidHelper",
                "Menjalankan Helper mode: ${cmd.joinToString(" ")}"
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
                lastError = "Gagal Shizuku.newProcess app_process: ${actual.javaClass.simpleName}: ${actual.message}"
                Logger.log("UhidHelper", lastError)
                return false
            }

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
            lastError = "Helper mode timeout/gagal startup (${t.javaClass.simpleName}: ${t.message}) | stderr=$stderrNote"
            false
        }

        if (!readyOk) {
            Logger.log("UhidHelper", "Gagal memulai Helper mode: $lastError")
            close(sendShutdown = false)
            return false
        }
        return true
    }

    fun isAlive(): Boolean {
        val proc = process ?: return false
        if (closedFlag.get()) return false
        return try {
            proc.isAlive
        } catch (_: Throwable) {
            false
        }
    }

    fun ping(): Boolean = sendCommand("PING", timeoutMs = 1500L)?.ok == true

    fun openKeyboard(): Boolean {
        val rsp = sendCommand("OPEN_KBD") ?: return false
        if (!rsp.ok) lastError = rsp.payload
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
        if (!rsp.ok) lastError = rsp.payload
        return rsp.ok
    }

    fun closeKeyboard() {
        sendCommand("CLOSE_KBD", timeoutMs = 1000L)
    }

    fun openMouse(): Boolean {
        val rsp = sendCommand("OPEN_MOUSE") ?: return false
        if (!rsp.ok) lastError = rsp.payload
        return rsp.ok
    }

    fun sendMouseReport(buttonsMask: Int, dx: Int, dy: Int, wheel: Int): Boolean {
        val rsp = sendCommand("MOUSE|$buttonsMask|$dx|$dy|$wheel") ?: return false
        if (!rsp.ok) lastError = rsp.payload
        return rsp.ok
    }

    fun closeMouse() {
        sendCommand("CLOSE_MOUSE", timeoutMs = 1000L)
    }

    fun getMouseDebugInfo(): String {
        val rsp = sendCommand("MOUSE_DEBUG", timeoutMs = 1500L)
        return rsp?.payload ?: "helperClosed | lastErr=${lastError.ifBlank { "none" }}"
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

    private fun sendCommand(cmdWithArgs: String, timeoutMs: Long = COMMAND_TIMEOUT_MS): HelperResponse? {
        if (closedFlag.get() || !isAlive()) {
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
            lastError = "Timeout/error perintah Helper ($cmdWithArgs): ${t.javaClass.simpleName}: ${t.message}"
            null
        }
    }

    private fun writeRawLine(line: String): Boolean {
        return synchronized(writeLock) {
            val out = stdinStream ?: return@synchronized false
            try {
                out.write(line.toByteArray(StandardCharsets.UTF_8))
                out.write('\n'.code)
                out.flush()
                true
            } catch (t: Throwable) {
                lastError = "Gagal menulis ke stdin Helper: ${t.message}"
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
        try {
            BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    handleProtocolLine(line, ready)
                }
            }
        } catch (t: Throwable) {
            if (!closedFlag.get()) {
                unexpectedReason = "${t.javaClass.simpleName}: ${t.message}"
            }
        } finally {
            if (!ready.isDone) {
                val errSuffix = lastStderrLines.ifBlank { unexpectedReason ?: "stdout EOF" }
                lastError = "Helper berhenti sebelum siap ($errSuffix)"
                ready.complete(false)
            }
            failAllPending("Helper stdout berakhir")
            val wasIntentional = closedFlag.get()
            if (!wasIntentional) {
                val reason = unexpectedReason ?: if (lastStderrLines.isNotBlank()) {
                    "stderr=${lastStderrLines}"
                } else {
                    "process_eof"
                }
                synchronized(lifecycleLock) {
                    if (process === proc) {
                        cleanupProcessInternal(sendShutdown = false, notifyDeath = false)
                    }
                }
                onProcessDied(reason)
            }
        }
    }

    private fun handleProtocolLine(line: String, ready: CompletableFuture<Boolean>) {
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
            Logger.log(
                "UhidHelper",
                "Helper siap (pid=$pid | jniTouchGrab=$jniReady | detail=$jniDetail)"
            )
            ready.complete(true)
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
        }
    }

    private fun readStderrLoop(proc: Process) {
        val recent = ArrayList<String>(8)
        try {
            BufferedReader(InputStreamReader(proc.errorStream, StandardCharsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty()) {
                        if (recent.size >= 8) recent.removeAt(0)
                        recent.add(trimmed)
                        lastStderrLines = recent.joinToString(" | ")
                        Logger.log("UhidHelper", "STDERR: $trimmed")
                    }
                }
            }
        } catch (_: Throwable) {}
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
                if (proc.isAlive) {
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
