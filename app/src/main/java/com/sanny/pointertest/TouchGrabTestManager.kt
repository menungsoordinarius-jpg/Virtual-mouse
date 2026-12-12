package com.sanny.pointertest

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Binder
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt

enum class TouchGrabPhase {
    IDLE,
    RUNNING,
    SUCCESS,
    FAILED,
    CANCELLED
}

data class TouchGrabUiState(
    val phase: TouchGrabPhase = TouchGrabPhase.IDLE,
    val isLockedNow: Boolean = false,
    val remainingMs: Long = 0L,
    val devicePath: String = "",
    val deviceName: String = "",
    val ioctlMethod: String = "",
    val totalEvents: Long = 0L,
    val synEvents: Long = 0L,
    val absEvents: Long = 0L,
    val keyEvents: Long = 0L,
    val androidTouchesDuringLock: Int = 0,
    val releaseReason: String = "",
    val errorMessage: String = "",
    val screenRestored: Boolean = false,
    val awaitingPostUnlockTouchConfirm: Boolean = false,
    val postUnlockTouchConfirmed: Boolean = false
)

/**
 * Mengelola tes kelayakan kunci layar sentuh 5 detik melalui Shizuku UserService (EVIOCGRAB).
 * Mendukung pelepasan otomatis setelah 5 detik, saat aplikasi ditutup, saat UserService crash,
 * atau saat HP digoyang.
 */
object TouchGrabTestManager {

    private const val TEST_DURATION_MS = 5_000L
    private const val BIND_TIMEOUT_MS = 10_000L
    private const val USER_SERVICE_SUFFIX = "touch_grab_test"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _uiState = MutableStateFlow(TouchGrabUiState())
    val uiState: StateFlow<TouchGrabUiState> = _uiState.asStateFlow()

    private val stateLock = Any()
    private var activeJob: Job? = null
    private var activeService: IControllerUhidService? = null
    private var activeServiceArgs: Shizuku.UserServiceArgs? = null
    private var activeServiceConn: ServiceConnection? = null
    private var activeClientToken: Binder? = null

    @Volatile
    private var isTestActive = false

    @Volatile
    private var androidTouchLeakCount = 0

    @Volatile
    private var waitingPostUnlockConfirm = false

    private var sensorManager: SensorManager? = null
    private var shakeThread: HandlerThread? = null
    private var isShakeRegistered = false
    private var hasTriggeredShake = false
    private var lastShakePeakMs = 0L
    private val shakeTimes = ArrayDeque<Long>()

    private val shakeListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            if (event == null || event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
            if (!isTestActive || hasTriggeredShake) return

            val x = event.values[0].toDouble()
            val y = event.values[1].toDouble()
            val z = event.values[2].toDouble()
            val mag = sqrt(x * x + y * y + z * z)
            val linear = abs(mag - SensorManager.GRAVITY_EARTH.toDouble())
            if (linear <= PointerConfig.shakeThreshold.toDouble()) return

            val now = SystemClock.uptimeMillis()
            if (lastShakePeakMs > 0L && (now - lastShakePeakMs) < PointerConfig.shakeMinGapMs) return
            lastShakePeakMs = now

            while (shakeTimes.isNotEmpty() && (now - shakeTimes.first()) > PointerConfig.shakeWindowMs) {
                shakeTimes.removeFirst()
            }
            shakeTimes.addLast(now)
            if (shakeTimes.size >= PointerConfig.shakeCount) {
                hasTriggeredShake = true
                shakeTimes.clear()
                Logger.log("TouchGrabTest", "Goyang HP terdeteksi! Melepas kunci layar sentuh segera.")
                stopTest("HP digoyang")
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    fun start5SecondTest(context: Context) {
        val appCtx = context.applicationContext
        if (isTestActive) {
            Logger.log("TouchGrabTest", "Tes kunci sentuh sudah berjalan; mengabaikan klik ganda.")
            return
        }

        val shizukuRunning = try { Shizuku.pingBinder() } catch (_: Throwable) { false }
        val shizukuGranted = try {
            shizukuRunning && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) { false }

        if (!shizukuRunning || !shizukuGranted) {
            val err = if (!shizukuRunning) {
                "Shizuku tidak berjalan. Jalankan Shizuku terlebih dahulu."
            } else {
                "Izin Shizuku belum diberikan untuk aplikasi ini."
            }
            Logger.log("TouchGrabTest", "GAGAL memulai tes: $err")
            _uiState.value = TouchGrabUiState(
                phase = TouchGrabPhase.FAILED,
                isLockedNow = false,
                errorMessage = err,
                screenRestored = true,
                releaseReason = "shizuku_belum_siap"
            )
            return
        }

        isTestActive = true
        androidTouchLeakCount = 0
        waitingPostUnlockConfirm = false
        _uiState.value = TouchGrabUiState(
            phase = TouchGrabPhase.RUNNING,
            isLockedNow = false,
            remainingMs = TEST_DURATION_MS,
            releaseReason = "",
            errorMessage = ""
        )

        Logger.log("TouchGrabTest", "=== Memulai Tes Kelayakan Kunci Layar Sentuh (EVIOCGRAB 5 detik) ===")
        registerShakeDetector(appCtx)

        activeJob?.cancel()
        activeJob = scope.launch {
            executeTestFlow()
        }
    }

    fun stopTest(reason: String) {
        if (!isTestActive && activeService == null) return
        Logger.log("TouchGrabTest", "Permintaan lepas kunci sentuh: alasan=$reason")
        isTestActive = false
        val svc = activeService
        if (svc != null) {
            scope.launch(Dispatchers.IO) {
                try {
                    svc.stopTouchGrabTest(reason)
                } catch (_: Throwable) {}
            }
        }
    }

    fun onActivityTouchEventDuringOrAfterTest(actionMasked: Int) {
        if (isTestActive && _uiState.value.isLockedNow) {
            androidTouchLeakCount++
            _uiState.value = _uiState.value.copy(androidTouchesDuringLock = androidTouchLeakCount)
            return
        }
        if (!isTestActive && waitingPostUnlockConfirm &&
            (actionMasked == android.view.MotionEvent.ACTION_DOWN ||
                actionMasked == android.view.MotionEvent.ACTION_UP)
        ) {
            waitingPostUnlockConfirm = false
            Logger.log("TouchGrabTest", "Konfirmasi UI Android: layar merespons sentuhan kembali dengan normal.")
            _uiState.value = _uiState.value.copy(
                awaitingPostUnlockTouchConfirm = false,
                postUnlockTouchConfirmed = true
            )
        }
    }

    private suspend fun executeTestFlow() {
        var boundService: IControllerUhidService? = null
        var lastSeqSeen = 0L
        var lastSnapshot: JSONObject? = null
        var abortError = ""

        try {
            boundService = withContext(Dispatchers.IO) {
                bindUserServiceWithTimeout()
            }
            if (boundService == null) {
                abortError = "Gagal menyambungkan Shizuku UserService (timeout/ditolak)."
                Logger.log("TouchGrabTest", "GAGAL: $abortError")
                _uiState.value = TouchGrabUiState(
                    phase = TouchGrabPhase.FAILED,
                    isLockedNow = false,
                    errorMessage = abortError,
                    screenRestored = true,
                    releaseReason = "gagal_bind_userservice"
                )
                return
            }

            if (!isTestActive) {
                _uiState.value = TouchGrabUiState(
                    phase = TouchGrabPhase.CANCELLED,
                    isLockedNow = false,
                    releaseReason = "dibatalkan_sebelum_mulai",
                    screenRestored = true
                )
                return
            }

            val token = Binder()
            activeClientToken = token
            val started = withContext(Dispatchers.IO) {
                try {
                    boundService.startTouchGrabTest(token, TEST_DURATION_MS)
                } catch (t: Throwable) {
                    abortError = "startTouchGrabTest gagal: ${t.javaClass.simpleName}: ${t.message}"
                    false
                }
            }

            if (!started) {
                if (abortError.isBlank()) {
                    abortError = "UserService menolak memulai tes kunci sentuh."
                }
                Logger.log("TouchGrabTest", "GAGAL: $abortError")
                _uiState.value = TouchGrabUiState(
                    phase = TouchGrabPhase.FAILED,
                    isLockedNow = false,
                    errorMessage = abortError,
                    screenRestored = true,
                    releaseReason = "gagal_mulai"
                )
                return
            }

            val pollStartMs = SystemClock.elapsedRealtime()
            val hardTimeoutMs = TEST_DURATION_MS + 3500L
            while ((SystemClock.elapsedRealtime() - pollStartMs) < hardTimeoutMs) {
                val rawJson = withContext(Dispatchers.IO) {
                    try {
                        boundService.getTouchGrabTestStatus()
                    } catch (t: Throwable) {
                        abortError = "Koneksi UserService terputus saat tes: ${t.message}"
                        null
                    }
                }
                if (rawJson == null) {
                    Logger.log("TouchGrabTest", "Peringatan: $abortError (kernel otomatis melepas fd jika proses mati).")
                    break
                }

                val json = try {
                    JSONObject(rawJson)
                } catch (_: Throwable) {
                    null
                }
                if (json != null) {
                    lastSnapshot = json
                    lastSeqSeen = drainUserServiceLogs(json, lastSeqSeen)

                    val running = json.optBoolean("running", false)
                    val completed = json.optBoolean("completed", false)
                    val grabRc = json.optInt("grabRc", -1)
                    val lockedNow = running && grabRc == 0

                    _uiState.value = TouchGrabUiState(
                        phase = if (completed) TouchGrabPhase.IDLE else TouchGrabPhase.RUNNING,
                        isLockedNow = lockedNow,
                        remainingMs = json.optLong("remainingMs", 0L),
                        devicePath = json.optString("devicePath", ""),
                        deviceName = json.optString("deviceName", ""),
                        ioctlMethod = json.optString("ioctlMethod", ""),
                        totalEvents = json.optLong("totalEvents", 0L),
                        synEvents = json.optLong("synEvents", 0L),
                        absEvents = json.optLong("absEvents", 0L),
                        keyEvents = json.optLong("keyEvents", 0L),
                        androidTouchesDuringLock = androidTouchLeakCount,
                        releaseReason = json.optString("releaseReason", ""),
                        errorMessage = json.optString("errorMessage", ""),
                        screenRestored = json.optBoolean("screenRestored", false)
                    )

                    if (completed) {
                        break
                    }
                }
                delay(150L)
            }

            val snap = lastSnapshot
            if (snap != null && snap.optBoolean("completed", false)) {
                val success = snap.optBoolean("success", false)
                val reason = snap.optString("releaseReason", "")
                val errMsg = snap.optString("errorMessage", "")
                val restored = snap.optBoolean("screenRestored", true)
                val cancelledBySafety = reason == "HP digoyang" ||
                    reason == "aplikasi ditutup" ||
                    reason == "aplikasi_ditutup_mendadak" ||
                    reason.contains("dibatalkan", ignoreCase = true)

                val phase = when {
                    success && cancelledBySafety -> TouchGrabPhase.CANCELLED
                    success -> TouchGrabPhase.SUCCESS
                    else -> TouchGrabPhase.FAILED
                }
                waitingPostUnlockConfirm = restored

                _uiState.value = TouchGrabUiState(
                    phase = phase,
                    isLockedNow = false,
                    remainingMs = 0L,
                    devicePath = snap.optString("devicePath", ""),
                    deviceName = snap.optString("deviceName", ""),
                    ioctlMethod = snap.optString("ioctlMethod", ""),
                    totalEvents = snap.optLong("totalEvents", 0L),
                    synEvents = snap.optLong("synEvents", 0L),
                    absEvents = snap.optLong("absEvents", 0L),
                    keyEvents = snap.optLong("keyEvents", 0L),
                    androidTouchesDuringLock = androidTouchLeakCount,
                    releaseReason = reason,
                    errorMessage = errMsg,
                    screenRestored = restored,
                    awaitingPostUnlockTouchConfirm = restored,
                    postUnlockTouchConfirmed = false
                )

                Logger.log(
                    "TouchGrabTest",
                    String.format(
                        Locale.US,
                        "Hasil akhir: status=%s | device=%s (%s) | ioctl=%s | rawEvents=%d | androidTouchLeak=%d | restored=%s | err=%s",
                        phase.name,
                        snap.optString("devicePath", "-"),
                        snap.optString("deviceName", "-"),
                        snap.optString("ioctlMethod", "-"),
                        snap.optLong("totalEvents", 0L),
                        androidTouchLeakCount,
                        restored,
                        errMsg.ifBlank { "none" }
                    )
                )
            } else {
                val err = abortError.ifBlank { "Timeout menunggu konfirmasi selesai dari UserService." }
                waitingPostUnlockConfirm = true
                _uiState.value = TouchGrabUiState(
                    phase = TouchGrabPhase.FAILED,
                    isLockedNow = false,
                    devicePath = snap?.optString("devicePath", "") ?: "",
                    deviceName = snap?.optString("deviceName", "") ?: "",
                    ioctlMethod = snap?.optString("ioctlMethod", "") ?: "",
                    totalEvents = snap?.optLong("totalEvents", 0L) ?: 0L,
                    androidTouchesDuringLock = androidTouchLeakCount,
                    errorMessage = err,
                    screenRestored = true,
                    awaitingPostUnlockTouchConfirm = true,
                    releaseReason = "timeout_atau_crash"
                )
                Logger.log("TouchGrabTest", "GAGAL: $err")
            }
        } finally {
            isTestActive = false
            activeClientToken = null
            unregisterShakeDetector()
            withContext(Dispatchers.IO) {
                unbindUserServiceInternal(boundService)
            }
        }
    }

    private fun drainUserServiceLogs(json: JSONObject, lastSeqSeen: Long): Long {
        var latest = lastSeqSeen
        val arr = json.optJSONArray("logs") ?: return latest
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val seq = item.optLong("seq", 0L)
            if (seq > latest) {
                latest = seq
                val msg = item.optString("msg", "")
                if (msg.isNotBlank()) {
                    Logger.log("TouchGrabUserSvc", msg)
                }
            }
        }
        return latest
    }

    private suspend fun bindUserServiceWithTimeout(): IControllerUhidService? {
        val deferred = CompletableDeferred<IControllerUhidService?>()
        val component = ComponentName(
            BuildConfig.APPLICATION_ID,
            ControllerUhidUserService::class.java.name
        )
        val args = Shizuku.UserServiceArgs(component)
            .daemon(false)
            .processNameSuffix(USER_SERVICE_SUFFIX)
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE * 100 + 7)

        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val stub = if (service != null) IControllerUhidService.Stub.asInterface(service) else null
                activeService = stub
                if (!deferred.isCompleted) deferred.complete(stub)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                activeService = null
                if (!deferred.isCompleted) deferred.complete(null)
            }

            override fun onBindingDied(name: ComponentName?) {
                activeService = null
                if (!deferred.isCompleted) deferred.complete(null)
            }

            override fun onNullBinding(name: ComponentName?) {
                activeService = null
                if (!deferred.isCompleted) deferred.complete(null)
            }
        }

        synchronized(stateLock) {
            activeServiceArgs = args
            activeServiceConn = conn
        }

        try {
            Shizuku.bindUserService(args, conn)
        } catch (t: Throwable) {
            Logger.log("TouchGrabTest", "Shizuku.bindUserService error: ${t.message}")
            synchronized(stateLock) {
                activeServiceArgs = null
                activeServiceConn = null
            }
            return null
        }

        return withTimeoutOrNull(BIND_TIMEOUT_MS) {
            deferred.await()
        }
    }

    private fun unbindUserServiceInternal(service: IControllerUhidService?) {
        if (service != null) {
            try {
                service.stopTouchGrabTest("cleanup_unbind")
            } catch (_: Throwable) {}
        }
        activeService = null
        val args: Shizuku.UserServiceArgs?
        val conn: ServiceConnection?
        synchronized(stateLock) {
            args = activeServiceArgs
            conn = activeServiceConn
            activeServiceArgs = null
            activeServiceConn = null
        }
        if (args != null && conn != null) {
            try {
                Shizuku.unbindUserService(args, conn, true)
            } catch (_: Throwable) {}
        }
    }

    private fun registerShakeDetector(context: Context) {
        if (isShakeRegistered) return
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val accel = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (sm == null || accel == null) return

        hasTriggeredShake = false
        lastShakePeakMs = 0L
        shakeTimes.clear()

        val thread = HandlerThread("TouchGrabShakeSafety").apply { start() }
        val handler = Handler(thread.looper)
        val ok = sm.registerListener(shakeListener, accel, SensorManager.SENSOR_DELAY_GAME, handler)
        if (ok) {
            sensorManager = sm
            shakeThread = thread
            isShakeRegistered = true
        } else {
            thread.quitSafely()
        }
    }

    private fun unregisterShakeDetector() {
        if (!isShakeRegistered) {
            shakeThread?.quitSafely()
            shakeThread = null
            sensorManager = null
            return
        }
        try {
            sensorManager?.unregisterListener(shakeListener)
        } catch (_: Throwable) {}
        shakeThread?.quitSafely()
        shakeThread = null
        sensorManager = null
        isShakeRegistered = false
        shakeTimes.clear()
    }
}
