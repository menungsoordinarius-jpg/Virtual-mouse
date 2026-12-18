package com.sanny.pointertest

import androidx.annotation.Keep
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * Titik masuk Helper Mode mandiri yang dijalankan lewat Shizuku newProcess:
 * `app_process -Djava.class.path=<packageCodePath> /system/bin com.sanny.pointertest.UhidHelperMain <nativeLibDir>`
 *
 * TIDAK memakai Context, Application, atau Android Resource sama sekali agar
 * berjalan stabil pada ROM yang gagal memulai UserService (LoadedApk.makeApplication NPE).
 * Komunikasi murni melalui stdin dan stdout (tanpa socket).
 */
@Keep
object UhidHelperMain {

    private const val HEARTBEAT_TIMEOUT_MS = 3000L
    private const val WATCHDOG_POLL_MS = 200L

    private val protoWriteLock = Any()
    private val shuttingDown = AtomicBoolean(false)

    @Volatile
    private var lastAppHeartbeatMs: Long = monotonicMs()

    private lateinit var protoOut: PrintStream
    private lateinit var coreEngine: UhidCoreEngine

    @Keep
    @JvmStatic
    fun main(args: Array<String>) {
        val rawStdout = PrintStream(
            BufferedOutputStream(FileOutputStream(FileDescriptor.out), 8192),
            false,
            StandardCharsets.UTF_8.name()
        )
        protoOut = rawStdout
        // Redirect System.out ke stderr agar log sistem tidak mencemari protokol stdout
        try {
            System.setOut(System.err)
        } catch (_: Throwable) {}

        try {
            val nativeLibDir = args.firstOrNull()?.takeIf { it.isNotBlank() }
            val jniLoaded = TouchGrabNative.ensureLoadedFromNativeLibDir(nativeLibDir)
            val jniDetail = TouchGrabNative.loadDetail

            coreEngine = UhidCoreEngine {
                TouchGrabNative.ensureLoadedFromNativeLibDir(nativeLibDir)
            }

            Runtime.getRuntime().addShutdownHook(Thread {
                runCatching {
                    if (::coreEngine.isInitialized) {
                        coreEngine.destroyAll("shutdown_hook")
                    }
                }
            })

            lastAppHeartbeatMs = monotonicMs()
            startWatchdogThread()

            val pid = try {
                android.os.Process.myPid()
            } catch (_: Throwable) {
                -1
            }
            writeProtoLine("EVT|READY|$pid|${if (jniLoaded) 1 else 0}|${sanitizeField(jniDetail)}")

            BufferedReader(InputStreamReader(System.`in`, StandardCharsets.UTF_8)).use { reader ->
                while (!shuttingDown.get()) {
                    val rawLine = reader.readLine() ?: break
                    lastAppHeartbeatMs = monotonicMs()
                    val line = rawLine.trim()
                    if (line.isEmpty()) continue
                    if (line == "HB") {
                        coreEngine.sendSystemTouchLockHeartbeat()
                        continue
                    }
                    handleCommandLine(line)
                }
            }
        } catch (t: Throwable) {
            try {
                t.printStackTrace(System.err)
                System.err.flush()
            } catch (_: Throwable) {}
            writeProtoLine("EVT|ERR|${sanitizeField(UhidCoreEngine.formatShortStackTrace(t))}")
        } finally {
            shutdownAndExit("stdin_closed")
        }
    }

    private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L

    private fun startWatchdogThread() {
        Thread({
            while (!shuttingDown.get()) {
                try {
                    Thread.sleep(WATCHDOG_POLL_MS)
                } catch (_: InterruptedException) {
                    if (shuttingDown.get()) break
                }
                val elapsedSinceHeartbeat = monotonicMs() - lastAppHeartbeatMs
                if (elapsedSinceHeartbeat > HEARTBEAT_TIMEOUT_MS) {
                    shutdownAndExit("heartbeat_timeout_3s")
                    break
                }
            }
        }, "UhidHelperWatchdog").apply {
            isDaemon = true
            start()
        }
    }

    private fun shutdownAndExit(reason: String) {
        if (!shuttingDown.compareAndSet(false, true)) return
        try {
            if (::coreEngine.isInitialized) {
                coreEngine.destroyAll(reason)
            }
        } catch (_: Throwable) {}
        try {
            protoOut.flush()
        } catch (_: Throwable) {}
        try {
            System.err.flush()
        } catch (_: Throwable) {}
        exitProcess(0)
    }

    private fun handleCommandLine(line: String) {
        val parts = line.split('|', limit = 4)
        if (parts.size < 3 || parts[0] != "REQ") {
            return
        }
        val reqId = parts[1]
        val cmd = parts[2]
        val argStr = if (parts.size >= 4) parts[3] else ""

        when (cmd) {
            "PING" -> {
                writeResponse(reqId, true, "PONG")
            }

            "OPEN_KBD" -> {
                val ok = coreEngine.openKeyboard()
                val detail = "uhidOpen=${coreEngine.lastOpenUhidResult}; " +
                    "createKbd=${coreEngine.lastCreateKeyboardResult}; " +
                    "err=${coreEngine.lastErrorMessage.ifBlank { "none" }}"
                writeResponse(reqId, ok, detail)
            }

            "KEY" -> {
                val sepIdx = argStr.indexOf('|')
                val modStr = if (sepIdx >= 0) argStr.substring(0, sepIdx) else argStr
                val keysStr = if (sepIdx >= 0) argStr.substring(sepIdx + 1) else ""
                val modMask = modStr.toIntOrNull() ?: 0
                val keyBytes = parseSignedByteCsv(keysStr)
                val ok = coreEngine.sendKeyReport(modMask, keyBytes)
                writeResponse(reqId, ok, if (ok) "" else coreEngine.lastErrorMessage)
            }

            "CLOSE_KBD" -> {
                coreEngine.closeKeyboard()
                writeResponse(reqId, true, "")
            }

            "OPEN_MOUSE" -> {
                val ok = coreEngine.openMouse()
                val info = "uhidOpen=${coreEngine.lastOpenUhidResult}; " +
                    "createMouse=${coreEngine.lastCreateMouseResult}; " +
                    "err=${coreEngine.lastErrorMessage.ifBlank { "none" }}; " +
                    coreEngine.getMouseDebugInfo()
                writeResponse(reqId, ok, info)
            }

            "MOUSE" -> {
                val mParts = argStr.split('|')
                val mask = mParts.getOrNull(0)?.toIntOrNull() ?: 0
                val dx = mParts.getOrNull(1)?.toIntOrNull() ?: 0
                val dy = mParts.getOrNull(2)?.toIntOrNull() ?: 0
                val wheel = mParts.getOrNull(3)?.toIntOrNull() ?: 0
                val ok = coreEngine.sendMouseReport(mask, dx, dy, wheel)
                writeResponse(reqId, ok, if (ok) "" else coreEngine.lastErrorMessage)
            }

            "CLOSE_MOUSE" -> {
                coreEngine.closeMouse()
                writeResponse(reqId, true, "")
            }

            "MOUSE_DEBUG" -> {
                writeResponse(reqId, true, coreEngine.getMouseDebugInfo())
            }

            "LAST_ERR" -> {
                writeResponse(reqId, true, coreEngine.lastErrorMessage)
            }

            "LOCK_START" -> {
                val ok = coreEngine.startSystemTouchLock(object : UhidCoreEngine.TouchLockCallbacks {
                    override fun onTouchBatch(
                        rawEventsDelta: Int,
                        synFramesDelta: Int,
                        slots: IntArray,
                        trackingIds: IntArray,
                        posX: IntArray,
                        posY: IntArray,
                        fingerActions: IntArray,
                        elapsedMs: Long
                    ): Boolean {
                        if (shuttingDown.get()) return false
                        val sb = StringBuilder(96)
                        sb.append("EVT|TOUCH|")
                        sb.append(rawEventsDelta).append('|')
                        sb.append(synFramesDelta).append('|')
                        appendIntCsv(sb, slots).append('|')
                        appendIntCsv(sb, trackingIds).append('|')
                        appendIntCsv(sb, posX).append('|')
                        appendIntCsv(sb, posY).append('|')
                        appendIntCsv(sb, fingerActions).append('|')
                        sb.append(elapsedMs)
                        return writeProtoLine(sb.toString())
                    }

                    override fun onTouchLockCompleted(
                        success: Boolean,
                        releaseReason: String,
                        errorMessage: String,
                        screenRestored: Boolean
                    ) {
                        val lineOut = "EVT|LOCK_DONE|${if (success) 1 else 0}|" +
                            "${sanitizeField(releaseReason)}|${if (screenRestored) 1 else 0}|" +
                            sanitizeField(errorMessage)
                        writeProtoLine(lineOut)
                    }
                })
                if (ok) {
                    val range = coreEngine.getSystemTouchLockAbsRange()
                    val rangeCsv = range.joinToString(",")
                    writeResponse(reqId, true, rangeCsv)
                } else {
                    writeResponse(reqId, false, coreEngine.lastErrorMessage)
                }
            }

            "LOCK_STOP" -> {
                val reason = argStr.ifBlank { "dihentikan" }
                coreEngine.stopSystemTouchLock(reason)
                writeResponse(reqId, true, "")
            }

            "SHUTDOWN" -> {
                writeResponse(reqId, true, "BYE")
                shutdownAndExit("shutdown_cmd")
            }

            else -> {
                writeResponse(reqId, false, "Perintah tidak dikenal: $cmd")
            }
        }
    }

    private fun parseSignedByteCsv(csv: String): ByteArray {
        if (csv.isBlank()) return ByteArray(0)
        val tokens = csv.split(',')
        val out = ByteArray(tokens.size.coerceAtMost(6))
        var count = 0
        for (t in tokens) {
            val v = t.trim().toIntOrNull() ?: continue
            out[count++] = v.toByte()
            if (count >= 6) break
        }
        return if (count == out.size) out else out.copyOf(count)
    }

    private fun appendIntCsv(sb: StringBuilder, arr: IntArray): StringBuilder {
        for (i in arr.indices) {
            if (i > 0) sb.append(',')
            sb.append(arr[i])
        }
        return sb
    }

    private fun sanitizeField(value: String): String {
        return value.replace('\r', ' ').replace('\n', ' ').replace('|', '/')
    }

    private fun writeResponse(reqId: String, ok: Boolean, payload: String) {
        val cleanPayload = payload.replace('\r', ' ').replace('\n', ' ')
        writeProtoLine("RSP|$reqId|${if (ok) 1 else 0}|$cleanPayload")
    }

    private fun writeProtoLine(line: String): Boolean {
        return synchronized(protoWriteLock) {
            try {
                protoOut.println(line)
                protoOut.flush()
                !protoOut.checkError()
            } catch (_: Throwable) {
                false
            }
        }
    }
}
