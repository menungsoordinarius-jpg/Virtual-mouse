package com.sanny.pointertest

import rikka.shizuku.Shizuku
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.InvocationTargetException
import java.nio.charset.StandardCharsets

/**
 * Cadangan mouse virtual UHID tanpa UserService menggunakan /system/bin/hid melalui proses shell Shizuku.
 */
class HidShellMouseFallback {

    companion object {
        private const val DEVICE_ID = 1
        private const val VENDOR_ID = 0x1234
        private const val PRODUCT_ID = 0x5679
        private const val DEVICE_NAME = "PointerTest Controller Mouse"
    }

    private val lock = Any()
    private var process: Process? = null
    private var outputStream: BufferedOutputStream? = null

    @Volatile
    private var lastStdoutLine: String = ""

    @Volatile
    private var lastStderrLine: String = ""

    @Volatile
    private var reportOkCount: Long = 0L

    @Volatile
    private var reportFailCount: Long = 0L

    fun start(descriptor: ByteArray): Boolean {
        stop()
        lastStdoutLine = ""
        lastStderrLine = ""
        reportOkCount = 0L
        reportFailCount = 0L

        Logger.log("HidShell", "Menjalankan cadangan /system/bin/hid via proses shell Shizuku...")

        val proc: Process = try {
            val newProcessMethod = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply {
                isAccessible = true
            }
            newProcessMethod.invoke(
                null,
                arrayOf("sh", "-c", "if [ -x /system/bin/hid ]; then exec /system/bin/hid -; else echo 'HID_BIN_NOT_FOUND' >&2; exit 127; fi"),
                null,
                null
            ) as Process
        } catch (t: Throwable) {
            val actual = (t as? InvocationTargetException)?.targetException ?: t
            Logger.log(
                "HidShell",
                "Gagal memulai proses shell Shizuku untuk /system/bin/hid: ${actual.javaClass.simpleName} - ${actual.message}"
            )
            return false
        }

        val out = BufferedOutputStream(proc.outputStream)
        synchronized(lock) {
            process = proc
            outputStream = out
        }

        startStreamReaderThread(proc, isError = false)
        startStreamReaderThread(proc, isError = true)

        val descriptorCsv = descriptor.joinToString(",") { (it.toInt() and 0xFF).toString() }
        val registerJson =
            "{\"id\":$DEVICE_ID,\"command\":\"register\",\"name\":\"$DEVICE_NAME\"," +
                "\"vid\":$VENDOR_ID,\"pid\":$PRODUCT_ID,\"bus\":\"usb\",\"descriptor\":[$descriptorCsv]}\n"

        try {
            out.write(registerJson.toByteArray(StandardCharsets.UTF_8))
            out.flush()
            Logger.log("HidShell", "Perintah register mouse virtual dikirim ke /system/bin/hid (descriptor=${descriptor.size} byte).")
        } catch (t: Throwable) {
            Logger.log(
                "HidShell",
                "Gagal menulis perintah register ke /system/bin/hid: ${t.javaClass.simpleName} - ${t.message}"
            )
            stop()
            return false
        }

        try {
            Thread.sleep(300L)
        } catch (_: InterruptedException) {}

        val alive = try {
            proc.isAlive
        } catch (_: Throwable) {
            false
        }

        if (!alive) {
            val exitCode = try {
                proc.exitValue()
            } catch (_: Throwable) {
                -1
            }
            val outMsg = lastStdoutLine.ifBlank { "none" }
            val errMsg = lastStderrLine.ifBlank { "none" }
            Logger.log(
                "HidShell",
                "Cadangan /system/bin/hid berhenti dini | exitCode=$exitCode | stdout=$outMsg | stderr=$errMsg"
            )
            stop()
            return false
        }

        Logger.log(
            "HidShell",
            "Cadangan /system/bin/hid aktif (proses hidup & register diterima | stdout=${lastStdoutLine.ifBlank { "none" }} | stderr=${lastStderrLine.ifBlank { "none" }})."
        )
        return true
    }

    fun sendReport(buttonsMask: Int, dx: Int, dy: Int, wheel: Int): Boolean {
        val out = synchronized(lock) { outputStream }
        val proc = synchronized(lock) { process }
        if (out == null || proc == null || !proc.isAlive) {
            reportFailCount++
            Logger.log(
                "HidShell",
                "Gagal kirim report ke /system/bin/hid: proses tidak aktif (lastErr=${lastStderrLine.ifBlank { "none" }})"
            )
            return false
        }

        return try {
            var remX = dx
            var remY = dy
            var remWheel = wheel
            var first = true

            while (first || remX != 0 || remY != 0 || remWheel != 0) {
                first = false
                val stepX = remX.coerceIn(-127, 127)
                val stepY = remY.coerceIn(-127, 127)
                val stepWheel = remWheel.coerceIn(-127, 127)
                remX -= stepX
                remY -= stepY
                remWheel -= stepWheel

                val b0 = buttonsMask and 0x07
                val b1 = stepX.toByte().toInt() and 0xFF
                val b2 = stepY.toByte().toInt() and 0xFF
                val b3 = stepWheel.toByte().toInt() and 0xFF

                val reportJson = "{\"id\":$DEVICE_ID,\"command\":\"report\",\"report\":[$b0,$b1,$b2,$b3]}\n"
                synchronized(lock) {
                    val activeOut = outputStream ?: throw IllegalStateException("OutputStream ditutup")
                    activeOut.write(reportJson.toByteArray(StandardCharsets.UTF_8))
                    activeOut.flush()
                }
            }
            reportOkCount++
            true
        } catch (t: Throwable) {
            reportFailCount++
            Logger.log(
                "HidShell",
                "Gagal menulis report mouse ke /system/bin/hid: ${t.javaClass.simpleName} - ${t.message} | stderr=${lastStderrLine.ifBlank { "none" }}"
            )
            false
        }
    }

    fun getStatusSummary(): String {
        val alive = synchronized(lock) { process?.isAlive == true }
        return "hidShellAlive=$alive | sentOk=$reportOkCount | sentFail=$reportFailCount | lastErr=${lastStderrLine.ifBlank { "none" }}"
    }

    fun stop() {
        val proc: Process?
        val out: BufferedOutputStream?
        synchronized(lock) {
            proc = process
            out = outputStream
            process = null
            outputStream = null
        }

        if (out != null) {
            try {
                if (proc?.isAlive == true) {
                    val zeroJson = "{\"id\":$DEVICE_ID,\"command\":\"report\",\"report\":[0,0,0,0]}\n"
                    out.write(zeroJson.toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                }
            } catch (_: Throwable) {}
            try {
                out.close()
            } catch (_: Throwable) {}
        }

        if (proc != null) {
            try {
                Thread.sleep(60L)
            } catch (_: InterruptedException) {}
            try {
                if (proc.isAlive) {
                    proc.destroy()
                    try {
                        Thread.sleep(60L)
                    } catch (_: InterruptedException) {}
                }
            } catch (_: Throwable) {}
            val exitCode = try {
                if (!proc.isAlive) proc.exitValue() else -1
            } catch (_: Throwable) {
                -1
            }
            Logger.log(
                "HidShell",
                "Proses /system/bin/hid ditutup | exitCode=$exitCode | stdout=${lastStdoutLine.ifBlank { "none" }} | stderr=${lastStderrLine.ifBlank { "none" }}"
            )
        }
    }

    private fun startStreamReaderThread(proc: Process, isError: Boolean) {
        val stream = if (isError) proc.errorStream else proc.inputStream
        val threadName = if (isError) "HidShellStderr" else "HidShellStdout"
        val label = if (isError) "STDERR" else "STDOUT"
        Thread({
            try {
                BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        val trimmed = line.trim()
                        if (trimmed.isNotEmpty()) {
                            if (isError) {
                                lastStderrLine = trimmed
                            } else {
                                lastStdoutLine = trimmed
                            }
                            Logger.log("HidShell", "$label: $trimmed")
                        }
                    }
                }
            } catch (_: Throwable) {}
        }, threadName).apply {
            isDaemon = true
            start()
        }
    }
}
