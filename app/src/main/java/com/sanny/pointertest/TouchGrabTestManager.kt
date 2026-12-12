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
    val isStreamMode: Boolean = false,
    val durationMs: Long = 5_000L,
    val isLockedNow: Boolean = false,
    val remainingMs: Long = 0L,
    val devicePath: String = "",
    val deviceName: String = "",
    val ioctlMethod: String = "",
    val totalEvents: Long = 0L,
    val synEvents: Long = 0L,
    val absEvents: Long = 0L,
    val keyEvents: Long = 0L,
    val eventsPerSec: Int = 0,
    val peakEventsPerSec: Int = 0,
    val avgEventsPerSec: Double = 0.0,
    val activeFingerCount: Int = 0,
    val maxSimultaneousFingers: Int = 0,
    val totalDownCount: Int = 0,
    val distinctSlotsCount: Int = 0,
    val distinctTrackingIdsCount: Int = 0,
    val lastEventLabel: String = "",
    val perSlotSummary: String = "",
    val multiTouchSummary: String = "",
    val androidTouchesDuringLock: Int = 0,
    val releaseReason: String = "",
    val errorMessage: String = "",
    val screenRestored: Boolean = false,
    val awaitingPostUnlockTouchConfirm: Boolean = false,
    val postUnlockTouchConfirmed: Boolean = false
)

/**
 * Mengelola tes kelayakan kunci layar sentuh 5 detik (Tahap 1) & 10 detik callback (Tahap 2)
 * melalui Shizuku UserService (EVIOCGRAB).
 * Mendukung pelepasan otomatis setelah durasi habis, saat aplikasi ditutup, saat UserService mati,
 * atau saat HP digoyang.
 */
object TouchGrabTestManager {

    private const val TEST_DURATION_MS = 5_000L
    private const val TEST_10S_DURATION_MS = 10_000L
    private const val BIND_TIMEOUT_MS = 10_000L
    private const val USER_SERVICE_SUFFIX = "touch_grab_test"

    private data class FingerSnapshot(
        val slot: Int,
        val trackingId: Int,
        val x: Int,
        val y: Int,
        val action: Int,
        val active: Boolean
    )

    private data class StreamCompletion(
        val success: Boolean,
        val releaseReason: String,
        val errorMessage: String,
        val screenRestored: Boolean
    )

    private class StreamMetricsAccumulator {
        val lock = Any()
        var lockAcquired = false
        var lockStartUptimeMs = 0L
        var totalRawEvents = 0L
        var totalSynFrames = 0L
        var absEvents = 0L
        var keyEvents = 0L
        var devicePath = ""
        var deviceName = ""
        var ioctlMethod = ""

        private val rateWindow = ArrayDeque<Pair<Long, Int>>()
        private var currentWindowEvents = 0
        var peakEventsPerSec = 0

        val activeSlots = LinkedHashMap<Int, FingerSnapshot>()
        val lastSeenSlots = LinkedHashMap<Int, FingerSnapshot>()
        val distinctSlots = LinkedHashSet<Int>()
        val distinctTrackingIds = LinkedHashSet<Int>()
        var maxSimultaneousFingers = 0
        var maxSimultaneousDistinctPositions = 0
        var totalDownCount = 0

        var lastSlot = -1
        var lastTid = -1
        var lastX = 0
        var lastY = 0
        var lastAction = -1

        fun onBatch(
            totalRawEventsDelta: Int,
            synFramesDelta: Int,
            slots: IntArray?,
            trackingIds: IntArray?,
            posX: IntArray?,
            posY: IntArray?,
            fingerActions: IntArray?,
            elapsedMs: Long
        ) {
            val nowMs = SystemClock.uptimeMillis()
            synchronized(lock) {
                lockAcquired = true
                if (lockStartUptimeMs == 0L) {
                    lockStartUptimeMs = nowMs - elapsedMs.coerceAtLeast(0L)
                }
                val safeDelta = totalRawEventsDelta.coerceAtLeast(0)
                totalRawEvents += safeDelta
                totalSynFrames += synFramesDelta.coerceAtLeast(0)

                if (safeDelta > 0) {
                    rateWindow.addLast(nowMs to safeDelta)
                    currentWindowEvents += safeDelta
                }
                pruneRateWindowLocked(nowMs)
                if (currentWindowEvents > peakEventsPerSec) {
                    peakEventsPerSec = currentWindowEvents
                }

                val count = minOf(
                    slots?.size ?: 0,
                    trackingIds?.size ?: 0,
                    posX?.size ?: 0,
                    posY?.size ?: 0,
                    fingerActions?.size ?: 0
                )
                for (i in 0 until count) {
                    val s = slots!![i]
                    val tid = trackingIds!![i]
                    val x = posX!![i]
                    val y = posY!![i]
                    val act = fingerActions!![i]

                    distinctSlots.add(s)
                    if (tid >= 0) {
                        distinctTrackingIds.add(tid)
                    }
                    lastSlot = s
                    lastTid = tid
                    lastX = x
                    lastY = y
                    lastAction = act

                    if (act == 1) {
                        totalDownCount++
                    }
                    if (act == 2) {
                        activeSlots.remove(s)
                        lastSeenSlots[s] = FingerSnapshot(s, tid, x, y, act, active = false)
                    } else {
                        val snap = FingerSnapshot(s, tid, x, y, act, active = true)
                        activeSlots[s] = snap
                        lastSeenSlots[s] = snap
                    }

                    if (activeSlots.size > maxSimultaneousFingers) {
                        maxSimultaneousFingers = activeSlots.size
                    }
                    if (activeSlots.size >= 2) {
                        val distinctCoords = activeSlots.values.map { it.x to it.y }.toSet().size
                        if (distinctCoords > maxSimultaneousDistinctPositions) {
                            maxSimultaneousDistinctPositions = distinctCoords
                        }
                    }
                }
            }
        }

        private fun pruneRateWindowLocked(nowMs: Long) {
            while (rateWindow.isNotEmpty() && (nowMs - rateWindow.first().first) > 1000L) {
                val removed = rateWindow.removeFirst()
                currentWindowEvents = (currentWindowEvents - removed.second).coerceAtLeast(0)
            }
        }

        fun applyMetadata(
            path: String,
            name: String,
            method: String,
            abs: Long,
            key: Long
        ) {
            synchronized(lock) {
                if (path.isNotBlank()) devicePath = path
                if (name.isNotBlank()) deviceName = name
                if (method.isNotBlank()) ioctlMethod = method
                if (abs > absEvents) absEvents = abs
                if (key > keyEvents) keyEvents = key
            }
        }

        fun buildMultiTouchVerdictLocked(): String {
            return when {
                maxSimultaneousFingers >= 2 && distinctSlots.size >= 2 && distinctTrackingIds.size >= 2 -> {
                    "YA — multi-sentuh $maxSimultaneousFingers jari terbaca terpisah " +
                        "(${distinctSlots.size} slot, ${distinctTrackingIds.size} trackingId, " +
                        "$maxSimultaneousDistinctPositions posisi berbeda bersamaan)"
                }
                maxSimultaneousFingers >= 2 -> {
                    "SEBAGIAN — $maxSimultaneousFingers jari bersamaan (slot=${distinctSlots.size}, trackingId=${distinctTrackingIds.size})"
                }
                totalDownCount > 0 || totalRawEvents > 0 -> {
                    "BELUM TERUJI (maks $maxSimultaneousFingers jari bersamaan — ketuk 2-3 jari serentak untuk uji)"
                }
                else -> {
                    "Belum ada sentuhan masuk (ketuk/geser 1-3 jari di layar)"
                }
            }
        }

        fun snapshotUiState(
            phase: TouchGrabPhase,
            isRunning: Boolean,
            durationMs: Long,
            androidLeakCount: Int,
            releaseReason: String,
            errorMessage: String,
            screenRestored: Boolean,
            awaitingPostUnlock: Boolean,
            postUnlockConfirmed: Boolean
        ): TouchGrabUiState {
            val nowMs = SystemClock.uptimeMillis()
            synchronized(lock) {
                pruneRateWindowLocked(nowMs)
                val elapsedMs = if (lockStartUptimeMs > 0L) (nowMs - lockStartUptimeMs).coerceAtLeast(0L) else 0L
                val remainingMs = if (isRunning) {
                    if (lockAcquired) (durationMs - elapsedMs).coerceIn(0L, durationMs) else durationMs
                } else {
                    0L
                }
                val avgRate = if (lockStartUptimeMs > 0L && elapsedMs > 0L) {
                    (totalRawEvents * 1000.0) / elapsedMs.coerceAtLeast(100L).toDouble()
                } else {
                    0.0
                }
                val lastLabel = if (lastSlot >= 0) {
                    val actName = when (lastAction) {
                        1 -> "TURUN"
                        2 -> "NAIK"
                        else -> "GESER"
                    }
                    "slot=$lastSlot | tid=$lastTid | ($lastX, $lastY) | $actName"
                } else {
                    "-"
                }
                val perSlotText = if (lastSeenSlots.isEmpty()) {
                    "-"
                } else {
                    lastSeenSlots.entries
                        .sortedBy { it.key }
                        .take(6)
                        .joinToString(" ; ") { (_, snap) ->
                            val st = if (snap.active) "aktif" else "lepas"
                            "S${snap.slot}(id=${snap.trackingId}):${snap.x},${snap.y}[$st]"
                        }
                }
                return TouchGrabUiState(
                    phase = phase,
                    isStreamMode = true,
                    durationMs = durationMs,
                    isLockedNow = isRunning && lockAcquired,
                    remainingMs = remainingMs,
                    devicePath = devicePath,
                    deviceName = deviceName,
                    ioctlMethod = ioctlMethod,
                    totalEvents = totalRawEvents,
                    synEvents = totalSynFrames,
                    absEvents = absEvents,
                    keyEvents = keyEvents,
                    eventsPerSec = if (isRunning) currentWindowEvents else 0,
                    peakEventsPerSec = peakEventsPerSec,
                    avgEventsPerSec = avgRate,
                    activeFingerCount = activeSlots.size,
                    maxSimultaneousFingers = maxSimultaneousFingers,
                    totalDownCount = totalDownCount,
                    distinctSlotsCount = distinctSlots.size,
                    distinctTrackingIdsCount = distinctTrackingIds.size,
                    lastEventLabel = lastLabel,
                    perSlotSummary = perSlotText,
                    multiTouchSummary = buildMultiTouchVerdictLocked(),
                    androidTouchesDuringLock = androidLeakCount,
                    releaseReason = releaseReason,
                    errorMessage = errorMessage,
                    screenRestored = screenRestored,
                    awaitingPostUnlockTouchConfirm = awaitingPostUnlock,
                    postUnlockTouchConfirmed = postUnlockConfirmed
                )
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _uiState = MutableStateFlow(TouchGrabUiState())
    val uiState: StateFlow<TouchGrabUiState> = _uiState.asStateFlow()

    private val stateLock = Any()
    private var activeJob: Job? = null
    private var activeService: IControllerUhidService? = null
    private var activeServiceArgs: Shizuku.UserServiceArgs? = null
    private var activeServiceConn: ServiceConnection? = null
    private var activeClientToken: Binder? = null
    private var activeDisconnectCallback: (() -> Unit)? = null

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

        if (!ensureShizukuReady(isStreamMode = false, durationMs = TEST_DURATION_MS)) {
            return
        }

        isTestActive = true
        androidTouchLeakCount = 0
        waitingPostUnlockConfirm = false
        _uiState.value = TouchGrabUiState(
            phase = TouchGrabPhase.RUNNING,
            isStreamMode = false,
            durationMs = TEST_DURATION_MS,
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

    fun start10SecondStreamTest(context: Context) {
        val appCtx = context.applicationContext
        if (isTestActive) {
            Logger.log("TouchGrabTest", "Tes kunci sentuh sudah berjalan; mengabaikan klik ganda.")
            return
        }

        if (!ensureShizukuReady(isStreamMode = true, durationMs = TEST_10S_DURATION_MS)) {
            return
        }

        isTestActive = true
        androidTouchLeakCount = 0
        waitingPostUnlockConfirm = false
        _uiState.value = TouchGrabUiState(
            phase = TouchGrabPhase.RUNNING,
            isStreamMode = true,
            durationMs = TEST_10S_DURATION_MS,
            isLockedNow = false,
            remainingMs = TEST_10S_DURATION_MS,
            multiTouchSummary = "Menyiapkan kunci sentuh 10 detik...",
            releaseReason = "",
            errorMessage = ""
        )

        Logger.log("TouchGrabTest", "=== Memulai Tes Kunci Sentuh Tahap 2 (10 detik, callback mentah) ===")
        registerShakeDetector(appCtx)

        activeJob?.cancel()
        activeJob = scope.launch {
            executeStreamTestFlow()
        }
    }

    private fun ensureShizukuReady(isStreamMode: Boolean, durationMs: Long): Boolean {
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
                isStreamMode = isStreamMode,
                durationMs = durationMs,
                isLockedNow = false,
                errorMessage = err,
                screenRestored = true,
                releaseReason = "shizuku_belum_siap"
            )
            return false
        }
        return true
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
                    isStreamMode = false,
                    durationMs = TEST_DURATION_MS,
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
                    isStreamMode = false,
                    durationMs = TEST_DURATION_MS,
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
                    isStreamMode = false,
                    durationMs = TEST_DURATION_MS,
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
                        isStreamMode = false,
                        durationMs = TEST_DURATION_MS,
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
                    reason == "layar_pengembang_ditutup" ||
                    reason.contains("dibatalkan", ignoreCase = true)

                val phase = when {
                    success && cancelledBySafety -> TouchGrabPhase.CANCELLED
                    success -> TouchGrabPhase.SUCCESS
                    else -> TouchGrabPhase.FAILED
                }
                waitingPostUnlockConfirm = restored

                _uiState.value = TouchGrabUiState(
                    phase = phase,
                    isStreamMode = false,
                    durationMs = TEST_DURATION_MS,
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
                    isStreamMode = false,
                    durationMs = TEST_DURATION_MS,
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
            activeDisconnectCallback = null
            unregisterShakeDetector()
            withContext(Dispatchers.IO) {
                unbindUserServiceInternal(boundService)
            }
        }
    }

    private suspend fun executeStreamTestFlow() {
        var boundService: IControllerUhidService? = null
        val accumulator = StreamMetricsAccumulator()
        val completionDeferred = CompletableDeferred<StreamCompletion?>()
        var tickerJob: Job? = null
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
                    isStreamMode = true,
                    durationMs = TEST_10S_DURATION_MS,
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
                    isStreamMode = true,
                    durationMs = TEST_10S_DURATION_MS,
                    isLockedNow = false,
                    releaseReason = "dibatalkan_sebelum_mulai",
                    screenRestored = true
                )
                return
            }

            activeDisconnectCallback = {
                if (!completionDeferred.isCompleted) {
                    completionDeferred.complete(
                        StreamCompletion(
                            success = false,
                            releaseReason = "service_mati_terputus",
                            errorMessage = "UserService mati atau terputus saat tes (kernel otomatis melepas grab).",
                            screenRestored = true
                        )
                    )
                }
            }

            val callbackStub = object : ITouchGrabEventCallback.Stub() {
                override fun onTouchBatch(
                    totalRawEventsDelta: Int,
                    synFramesDelta: Int,
                    slots: IntArray?,
                    trackingIds: IntArray?,
                    posX: IntArray?,
                    posY: IntArray?,
                    fingerActions: IntArray?,
                    elapsedMs: Long
                ) {
                    // Catatan penting: Tidak ada log per event di sini.
                    accumulator.onBatch(
                        totalRawEventsDelta,
                        synFramesDelta,
                        slots,
                        trackingIds,
                        posX,
                        posY,
                        fingerActions,
                        elapsedMs
                    )
                }

                override fun onTestLog(message: String?) {
                    if (!message.isNullOrBlank()) {
                        Logger.log("TouchGrabUserSvc", message)
                    }
                }

                override fun onTestCompleted(
                    success: Boolean,
                    releaseReason: String?,
                    errorMessage: String?,
                    screenRestored: Boolean
                ) {
                    if (!completionDeferred.isCompleted) {
                        completionDeferred.complete(
                            StreamCompletion(
                                success = success,
                                releaseReason = releaseReason ?: "",
                                errorMessage = errorMessage ?: "",
                                screenRestored = screenRestored
                            )
                        )
                    }
                }
            }

            val token = Binder()
            activeClientToken = token
            val started = withContext(Dispatchers.IO) {
                try {
                    boundService.startTouchGrabStreamTest(token, TEST_10S_DURATION_MS, callbackStub)
                } catch (t: Throwable) {
                    abortError = "startTouchGrabStreamTest gagal: ${t.javaClass.simpleName}: ${t.message}"
                    false
                }
            }

            if (!started) {
                if (abortError.isBlank()) {
                    abortError = "UserService menolak memulai tes kunci sentuh 10 detik."
                }
                Logger.log("TouchGrabTest", "GAGAL: $abortError")
                _uiState.value = TouchGrabUiState(
                    phase = TouchGrabPhase.FAILED,
                    isStreamMode = true,
                    durationMs = TEST_10S_DURATION_MS,
                    isLockedNow = false,
                    errorMessage = abortError,
                    screenRestored = true,
                    releaseReason = "gagal_mulai"
                )
                return
            }

            tickerJob = scope.launch {
                var metadataRefreshTick = 0
                while (!completionDeferred.isCompleted) {
                    if (metadataRefreshTick % 5 == 0) {
                        val rawJson = withContext(Dispatchers.IO) {
                            try {
                                boundService.getTouchGrabTestStatus()
                            } catch (_: Throwable) {
                                null
                            }
                        }
                        if (rawJson != null) {
                            try {
                                val json = JSONObject(rawJson)
                                accumulator.applyMetadata(
                                    path = json.optString("devicePath", ""),
                                    name = json.optString("deviceName", ""),
                                    method = json.optString("ioctlMethod", ""),
                                    abs = json.optLong("absEvents", 0L),
                                    key = json.optLong("keyEvents", 0L)
                                )
                            } catch (_: Throwable) {}
                        }
                    }
                    metadataRefreshTick++

                    _uiState.value = accumulator.snapshotUiState(
                        phase = TouchGrabPhase.RUNNING,
                        isRunning = true,
                        durationMs = TEST_10S_DURATION_MS,
                        androidLeakCount = androidTouchLeakCount,
                        releaseReason = "",
                        errorMessage = "",
                        screenRestored = false,
                        awaitingPostUnlock = false,
                        postUnlockConfirmed = false
                    )
                    delay(60L)
                }
            }

            val completion = withTimeoutOrNull(TEST_10S_DURATION_MS + 4500L) {
                completionDeferred.await()
            }
            tickerJob.cancel()

            val finalJson = withContext(Dispatchers.IO) {
                try {
                    boundService.getTouchGrabTestStatus()
                } catch (_: Throwable) {
                    null
                }
            }
            if (finalJson != null) {
                try {
                    val json = JSONObject(finalJson)
                    accumulator.applyMetadata(
                        path = json.optString("devicePath", ""),
                        name = json.optString("deviceName", ""),
                        method = json.optString("ioctlMethod", ""),
                        abs = json.optLong("absEvents", 0L),
                        key = json.optLong("keyEvents", 0L)
                    )
                } catch (_: Throwable) {}
            }

            if (completion != null) {
                val reason = completion.releaseReason
                val cancelledBySafety = reason == "HP digoyang" ||
                    reason == "aplikasi ditutup" ||
                    reason == "aplikasi_ditutup_mendadak" ||
                    reason == "layar_pengembang_ditutup" ||
                    reason.contains("dibatalkan", ignoreCase = true)

                val phase = when {
                    completion.success && cancelledBySafety -> TouchGrabPhase.CANCELLED
                    completion.success -> TouchGrabPhase.SUCCESS
                    else -> TouchGrabPhase.FAILED
                }
                waitingPostUnlockConfirm = completion.screenRestored

                val finalState = accumulator.snapshotUiState(
                    phase = phase,
                    isRunning = false,
                    durationMs = TEST_10S_DURATION_MS,
                    androidLeakCount = androidTouchLeakCount,
                    releaseReason = reason,
                    errorMessage = completion.errorMessage,
                    screenRestored = completion.screenRestored,
                    awaitingPostUnlock = completion.screenRestored,
                    postUnlockConfirmed = false
                )
                _uiState.value = finalState

                Logger.log(
                    "TouchGrabTest",
                    String.format(
                        Locale.US,
                        "Hasil Tahap 2 (10d): status=%s | alasan=%s | device=%s (%s) | event=%d (SYN=%d) | rateAvg=%.1f/s (peak=%d/s) | jariMax=%d (down=%d, slot=%d, tid=%d) | multiSentuh=%s | leak=%d | restored=%s",
                        phase.name,
                        reason.ifBlank { "-" },
                        finalState.devicePath.ifBlank { "-" },
                        finalState.deviceName.ifBlank { "-" },
                        finalState.totalEvents,
                        finalState.synEvents,
                        finalState.avgEventsPerSec,
                        finalState.peakEventsPerSec,
                        finalState.maxSimultaneousFingers,
                        finalState.totalDownCount,
                        finalState.distinctSlotsCount,
                        finalState.distinctTrackingIdsCount,
                        finalState.multiTouchSummary,
                        androidTouchLeakCount,
                        completion.screenRestored
                    )
                )
            } else {
                val err = abortError.ifBlank { "Timeout menunggu konfirmasi selesai 10 detik dari UserService." }
                waitingPostUnlockConfirm = true
                val finalState = accumulator.snapshotUiState(
                    phase = TouchGrabPhase.FAILED,
                    isRunning = false,
                    durationMs = TEST_10S_DURATION_MS,
                    androidLeakCount = androidTouchLeakCount,
                    releaseReason = "timeout_atau_crash",
                    errorMessage = err,
                    screenRestored = true,
                    awaitingPostUnlock = true,
                    postUnlockConfirmed = false
                )
                _uiState.value = finalState
                Logger.log("TouchGrabTest", "GAGAL Tahap 2: $err")
            }
        } finally {
            tickerJob?.cancel()
            isTestActive = false
            activeClientToken = null
            activeDisconnectCallback = null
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
            .version(BuildConfig.VERSION_CODE * 100 + 8)

        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val stub = if (service != null) IControllerUhidService.Stub.asInterface(service) else null
                activeService = stub
                if (!deferred.isCompleted) deferred.complete(stub)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                activeService = null
                if (!deferred.isCompleted) deferred.complete(null)
                activeDisconnectCallback?.invoke()
            }

            override fun onBindingDied(name: ComponentName?) {
                activeService = null
                if (!deferred.isCompleted) deferred.complete(null)
                activeDisconnectCallback?.invoke()
            }

            override fun onNullBinding(name: ComponentName?) {
                activeService = null
                if (!deferred.isCompleted) deferred.complete(null)
                activeDisconnectCallback?.invoke()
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
