package com.sanny.pointertest

import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class ShizukuDiagStatus {
    IDLE,
    RUNNING,
    DONE,
    ERROR
}

data class ShizukuDiagnosticsUiState(
    val status: ShizukuDiagStatus = ShizukuDiagStatus.IDLE,
    val progressText: String = "Belum dijalankan",
    val reportText: String = "Tekan \"Jalankan diagnostik\" untuk memeriksa environment Shizuku, /dev/uhid, /dev/input, dan uji /system/bin/hid -.",
    val hasReport: Boolean = false
)

object ShizukuDeviceDiagnosticsRunner {

    private const val COMMAND_TIMEOUT_MS = 5000L
    private const val HID_TEST_WAIT_MS = 3000L

    private val DIAGNOSTIC_COMMANDS = listOf(
        "id ; getenforce ; uname -a",
        "getprop ro.product.manufacturer ; getprop ro.build.version.release",
        "ls -l /dev/uhid /dev/uinput",
        "ls -l /dev/input/",
        "sh -c 'exec 3<>/dev/uhid && echo OPEN_UHID_OK || echo OPEN_UHID_GAGAL'",
        "cat /proc/bus/input/devices",
        "ls -l /system/bin/hid"
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val isRunningFlag = AtomicBoolean(false)

    private val _uiState = MutableStateFlow(ShizukuDiagnosticsUiState())
    val uiState: StateFlow<ShizukuDiagnosticsUiState> = _uiState.asStateFlow()

    private val shizukuNewProcessMethod: Method by lazy {
        Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java
        ).apply {
            isAccessible = true
        }
    }

    fun runDiagnostics() {
        if (!isRunningFlag.compareAndSet(false, true)) {
            return
        }

        scope.launch {
            try {
                val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                val header = buildString {
                    appendLine("=== DIAGNOSTIK PERANGKAT (SHIZUKU) ===")
                    appendLine("Waktu: $timestamp")
                    appendLine("Aplikasi: v${BuildConfig.VERSION_NAME} (code=${BuildConfig.VERSION_CODE})")
                    appendLine("Perangkat: ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
                }

                if (!Shizuku.pingBinder()) {
                    val msg = "$header\nERROR: Shizuku tidak aktif / binder tidak merespons."
                    Logger.log("ShizukuDiag", "Gagal memulai diagnostik: Shizuku tidak aktif")
                    _uiState.value = ShizukuDiagnosticsUiState(
                        status = ShizukuDiagStatus.ERROR,
                        progressText = "Shizuku mati",
                        reportText = msg,
                        hasReport = true
                    )
                    return@launch
                }

                if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                    val msg = "$header\nERROR: Izin Shizuku belum diberikan untuk aplikasi ini."
                    Logger.log("ShizukuDiag", "Gagal memulai diagnostik: izin Shizuku belum diberikan")
                    _uiState.value = ShizukuDiagnosticsUiState(
                        status = ShizukuDiagStatus.ERROR,
                        progressText = "Izin ditolak",
                        reportText = msg,
                        hasReport = true
                    )
                    return@launch
                }

                Logger.log("ShizukuDiag", "Memulai diagnostik perangkat (${DIAGNOSTIC_COMMANDS.size} perintah + uji hid -)")

                val reportBuilder = StringBuilder(header)
                val totalSteps = DIAGNOSTIC_COMMANDS.size + 1

                for ((index, command) in DIAGNOSTIC_COMMANDS.withIndex()) {
                    val stepNum = index + 1
                    _uiState.value = ShizukuDiagnosticsUiState(
                        status = ShizukuDiagStatus.RUNNING,
                        progressText = "Menjalankan $stepNum/$totalSteps...",
                        reportText = reportBuilder.toString() + "\nMenjalankan [$stepNum/$totalSteps]: $command ...",
                        hasReport = true
                    )

                    val result = executeShellCommand(command, COMMAND_TIMEOUT_MS)
                    val isStillRunning = result.stillRunning ||
                        (result.errorMessage?.contains("process hasn't exited", ignoreCase = true) == true)
                    reportBuilder.appendLine()
                    reportBuilder.appendLine("=== [$stepNum/$totalSteps] $command ===")
                    reportBuilder.appendLine(
                        when {
                            result.timedOut && isStillRunning ->
                                "Exit code: TIMEOUT (>5 detik) | masih berjalan (${result.durationMs} ms)"
                            result.timedOut ->
                                "Exit code: TIMEOUT (>5 detik)${result.exitCode?.let { " | code akhir=$it" } ?: ""} (${result.durationMs} ms)"
                            isStillRunning ->
                                "Exit code: masih berjalan (${result.durationMs} ms)"
                            result.errorMessage != null ->
                                "Exit code: ERROR (${result.errorMessage}) (${result.durationMs} ms)"
                            else ->
                                "Exit code: ${result.exitCode ?: "tidak tersedia"} (${result.durationMs} ms)"
                        }
                    )
                    reportBuilder.appendLine("[stdout]")
                    reportBuilder.appendLine(result.stdout.ifEmpty { "(kosong)" })
                    reportBuilder.appendLine("[stderr]")
                    reportBuilder.appendLine(result.stderr.ifEmpty { "(kosong)" })
                }

                val hidStepNum = totalSteps
                _uiState.value = ShizukuDiagnosticsUiState(
                    status = ShizukuDiagStatus.RUNNING,
                    progressText = "Menjalankan $hidStepNum/$totalSteps (uji hid -)...",
                    reportText = reportBuilder.toString() + "\nMenjalankan [$hidStepNum/$totalSteps]: /system/bin/hid - (tunggu 3 detik)...",
                    hasReport = true
                )

                val hidResult = executeHidRegisterTest(HID_TEST_WAIT_MS)
                val hidStillRunning = hidResult.stillRunning ||
                    (hidResult.launchError?.contains("process hasn't exited", ignoreCase = true) == true)
                reportBuilder.appendLine()
                reportBuilder.appendLine("=== [$hidStepNum/$totalSteps] Uji lengkap: /system/bin/hid - ===")
                reportBuilder.appendLine("JSON register dikirim (${hidResult.descriptorBytesCount} byte descriptor):")
                reportBuilder.appendLine(hidResult.registerJsonTrimmed)
                if (hidResult.writeError != null) {
                    reportBuilder.appendLine("Error tulis stdin: ${hidResult.writeError}")
                }
                if (hidResult.launchError != null && !hidStillRunning) {
                    reportBuilder.appendLine("Error jalankan proses: ${hidResult.launchError}")
                }
                reportBuilder.appendLine(
                    "Status selama tunggu 3 detik: ${
                        if (hidResult.exitedWithinWait) "Proses keluar sebelum 3 detik"
                        else "Proses tetap berjalan hingga 3 detik, lalu stdin & proses ditutup"
                    } (${hidResult.durationMs} ms)"
                )
                val hidExitText = when {
                    hidResult.exitCode != null -> hidResult.exitCode.toString()
                    hidStillRunning -> "masih berjalan"
                    else -> "tidak tersedia"
                }
                reportBuilder.appendLine("Exit code: $hidExitText")
                reportBuilder.appendLine("[stdout]")
                reportBuilder.appendLine(hidResult.stdout.ifEmpty { "(kosong)" })
                reportBuilder.appendLine("[stderr]")
                reportBuilder.appendLine(hidResult.stderr.ifEmpty { "(kosong)" })

                val finalReport = reportBuilder.toString().trimEnd()
                Logger.log("ShizukuDiag", "Diagnostik selesai ($totalSteps langkah, panjang laporan=${finalReport.length} karakter)")
                _uiState.value = ShizukuDiagnosticsUiState(
                    status = ShizukuDiagStatus.DONE,
                    progressText = "Selesai ($totalSteps/$totalSteps)",
                    reportText = finalReport,
                    hasReport = true
                )
            } catch (t: Throwable) {
                Logger.log("ShizukuDiag", "Error diagnostik tak terduga: ${t.javaClass.simpleName} - ${t.message}")
                _uiState.value = ShizukuDiagnosticsUiState(
                    status = ShizukuDiagStatus.ERROR,
                    progressText = "Error",
                    reportText = "Error menjalankan diagnostik: ${t.javaClass.simpleName}: ${t.message}",
                    hasReport = true
                )
            } finally {
                isRunningFlag.set(false)
            }
        }
    }

    private fun startShizukuProcess(command: Array<String>): Process {
        return try {
            shizukuNewProcessMethod.invoke(null, command, null, null) as Process
        } catch (e: InvocationTargetException) {
            throw (e.targetException ?: e)
        }
    }

    private fun startDrainThread(
        threadName: String,
        stream: InputStream,
        output: ByteArrayOutputStream
    ): Thread {
        return Thread({
            val buffer = ByteArray(8192)
            try {
                while (true) {
                    val read = stream.read(buffer)
                    if (read == -1) break
                    if (read > 0) {
                        synchronized(output) {
                            output.write(buffer, 0, read)
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { stream.close() }
            }
        }, threadName).apply {
            isDaemon = true
            start()
        }
    }

    private data class CommandResult(
        val exitCode: Int?,
        val stdout: String,
        val stderr: String,
        val timedOut: Boolean,
        val durationMs: Long,
        val stillRunning: Boolean = false,
        val errorMessage: String? = null
    )

    private fun executeShellCommand(command: String, timeoutMs: Long): CommandResult {
        val startMs = System.currentTimeMillis()
        var proc: Process? = null
        val outBytes = ByteArrayOutputStream()
        val errBytes = ByteArrayOutputStream()
        var outThread: Thread? = null
        var errThread: Thread? = null

        return try {
            proc = startShizukuProcess(arrayOf("sh", "-c", command))
            runCatching { proc.outputStream.close() }

            outThread = startDrainThread("diag-stdout", proc.inputStream, outBytes)
            errThread = startDrainThread("diag-stderr", proc.errorStream, errBytes)

            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                runCatching { proc.destroyForcibly() }
                runCatching { proc.destroy() }
                runCatching { proc.waitFor(500L, TimeUnit.MILLISECONDS) }
            }

            runCatching { outThread.join(1000L) }
            runCatching { errThread.join(1000L) }

            var exitCode: Int? = null
            var stillRunning = false
            try {
                exitCode = proc.exitValue()
            } catch (_: IllegalThreadStateException) {
                stillRunning = true
            }
            if (!stillRunning && exitCode == null && runCatching { proc.isAlive }.getOrDefault(false)) {
                stillRunning = true
            }

            val stdout = synchronized(outBytes) {
                outBytes.toString(StandardCharsets.UTF_8.name()).trimEnd('\r', '\n')
            }
            val stderr = synchronized(errBytes) {
                errBytes.toString(StandardCharsets.UTF_8.name()).trimEnd('\r', '\n')
            }

            CommandResult(
                exitCode = exitCode,
                stdout = stdout,
                stderr = stderr,
                timedOut = !finished,
                durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                stillRunning = stillRunning
            )
        } catch (t: Throwable) {
            runCatching { outThread?.join(300L) }
            runCatching { errThread?.join(300L) }
            val stdout = synchronized(outBytes) {
                outBytes.toString(StandardCharsets.UTF_8.name()).trimEnd('\r', '\n')
            }
            val stderr = synchronized(errBytes) {
                errBytes.toString(StandardCharsets.UTF_8.name()).trimEnd('\r', '\n')
            }
            val isNotExitedException = t is IllegalThreadStateException ||
                (t.message?.contains("process hasn't exited", ignoreCase = true) == true)
            CommandResult(
                exitCode = null,
                stdout = stdout,
                stderr = stderr,
                timedOut = false,
                durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                stillRunning = isNotExitedException,
                errorMessage = if (isNotExitedException) null else "${t.javaClass.simpleName}: ${t.message}"
            )
        } finally {
            if (proc != null) {
                runCatching { proc.outputStream.close() }
                runCatching { proc.inputStream.close() }
                runCatching { proc.errorStream.close() }
                runCatching { proc.destroy() }
            }
        }
    }

    private data class HidTestResult(
        val registerJsonTrimmed: String,
        val descriptorBytesCount: Int,
        val exitedWithinWait: Boolean,
        val exitCode: Int?,
        val stdout: String,
        val stderr: String,
        val durationMs: Long,
        val stillRunning: Boolean = false,
        val launchError: String? = null,
        val writeError: String? = null
    )

    private fun executeHidRegisterTest(waitMs: Long): HidTestResult {
        val startMs = System.currentTimeMillis()
        val descriptor = ControllerUhidUserService.MOUSE_REPORT_DESCRIPTOR
        val descriptorCsv = descriptor.joinToString(",") { (it.toInt() and 0xFF).toString() }
        val registerJsonLine =
            "{\"id\":1,\"command\":\"register\",\"name\":\"PointerTest Controller Mouse\"," +
                "\"vid\":4660,\"pid\":22137,\"bus\":\"usb\",\"descriptor\":[$descriptorCsv]}\n"

        var proc: Process? = null
        val outBytes = ByteArrayOutputStream()
        val errBytes = ByteArrayOutputStream()
        var outThread: Thread? = null
        var errThread: Thread? = null
        var writeError: String? = null
        var exitedWithinWait = false

        return try {
            proc = startShizukuProcess(arrayOf("/system/bin/hid", "-"))
            outThread = startDrainThread("diag-hid-stdout", proc.inputStream, outBytes)
            errThread = startDrainThread("diag-hid-stderr", proc.errorStream, errBytes)

            try {
                proc.outputStream.write(registerJsonLine.toByteArray(StandardCharsets.UTF_8))
                proc.outputStream.flush()
            } catch (t: Throwable) {
                writeError = "${t.javaClass.simpleName}: ${t.message}"
            }

            exitedWithinWait = proc.waitFor(waitMs, TimeUnit.MILLISECONDS)

            // Tutup stdin agar /system/bin/hid - menyelesaikan prosesnya secara bersih, lalu pastikan proses tertutup
            runCatching { proc.outputStream.close() }
            var exited = exitedWithinWait || proc.waitFor(1000L, TimeUnit.MILLISECONDS)
            if (!exited) {
                runCatching { proc.destroy() }
                exited = proc.waitFor(400L, TimeUnit.MILLISECONDS)
            }
            if (!exited) {
                runCatching { proc.destroyForcibly() }
                runCatching { proc.waitFor(600L, TimeUnit.MILLISECONDS) }
            }

            runCatching { outThread.join(1500L) }
            runCatching { errThread.join(1500L) }

            var exitCode: Int? = null
            var stillRunning = false
            try {
                exitCode = proc.exitValue()
            } catch (_: IllegalThreadStateException) {
                stillRunning = true
            }
            if (!stillRunning && exitCode == null && runCatching { proc.isAlive }.getOrDefault(false)) {
                stillRunning = true
            }

            val stdout = synchronized(outBytes) {
                outBytes.toString(StandardCharsets.UTF_8.name()).trimEnd('\r', '\n')
            }
            val stderr = synchronized(errBytes) {
                errBytes.toString(StandardCharsets.UTF_8.name()).trimEnd('\r', '\n')
            }

            HidTestResult(
                registerJsonTrimmed = registerJsonLine.trimEnd(),
                descriptorBytesCount = descriptor.size,
                exitedWithinWait = exitedWithinWait,
                exitCode = exitCode,
                stdout = stdout,
                stderr = stderr,
                durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                stillRunning = stillRunning,
                writeError = writeError
            )
        } catch (t: Throwable) {
            runCatching { outThread?.join(500L) }
            runCatching { errThread?.join(500L) }
            val stdout = synchronized(outBytes) {
                outBytes.toString(StandardCharsets.UTF_8.name()).trimEnd('\r', '\n')
            }
            val stderr = synchronized(errBytes) {
                errBytes.toString(StandardCharsets.UTF_8.name()).trimEnd('\r', '\n')
            }
            val isNotExitedException = t is IllegalThreadStateException ||
                (t.message?.contains("process hasn't exited", ignoreCase = true) == true)
            HidTestResult(
                registerJsonTrimmed = registerJsonLine.trimEnd(),
                descriptorBytesCount = descriptor.size,
                exitedWithinWait = exitedWithinWait,
                exitCode = null,
                stdout = stdout,
                stderr = stderr,
                durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                stillRunning = isNotExitedException,
                launchError = if (isNotExitedException) null else "${t.javaClass.simpleName}: ${t.message}",
                writeError = writeError
            )
        } finally {
            if (proc != null) {
                runCatching { proc.outputStream.close() }
                runCatching { proc.inputStream.close() }
                runCatching { proc.errorStream.close() }
                runCatching { proc.destroy() }
            }
        }
    }
}
