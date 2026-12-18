package com.sanny.pointertest

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Foreground Service untuk mengelola jendela kursor virtual dan zona sentuh layar penuh.
 */
class PointerService : Service() {

    companion object {
        const val CHANNEL_ID = "pointer_service_channel"
        const val NOTIFICATION_ID = 2001
        const val ACTION_STOP_POINTER = "com.sanny.pointertest.ACTION_STOP_POINTER"
        const val ACTION_TOGGLE_MODE = "com.sanny.pointertest.ACTION_TOGGLE_MODE"
        const val ACTION_TOGGLE_HOVER_REALTIME = "com.sanny.pointertest.ACTION_TOGGLE_HOVER_REALTIME"

        private const val ZONE_NOT_TOUCHABLE_TIMEOUT_MS = 30_000L
        private const val POST_RESTORE_INJECT_DELAY_MS = 40L
        private const val UHID_TAP_PRE_CLICK_DELAY_MS = 60L
        private const val UHID_TAP_PRESS_HOLD_MS = 40L
        private const val UHID_DRAG_PRE_CLICK_DELAY_MS = 120L
        private const val UHID_FLAG_POST_RELEASE_DELAY_MS = 60L

        private val _windowTypeStatus = MutableStateFlow("Tidak aktif")
        val windowTypeStatus: StateFlow<String> = _windowTypeStatus.asStateFlow()

        @Volatile
        private var activeInstance: PointerService? = null

        fun controllerMouseButtonDown(button: Int): Boolean {
            val svc = activeInstance ?: return false
            if (svc.isServiceDestroyed) return false
            val x = svc.engine.pointerX
            val y = svc.engine.pointerY
            svc.injectionChannel.trySend(GestureCommand.MouseDragStart(x, y, button))
            return true
        }

        fun controllerMouseButtonUp(button: Int): Boolean {
            val svc = activeInstance ?: return false
            if (svc.isServiceDestroyed) return false
            val x = svc.engine.pointerX
            val y = svc.engine.pointerY
            svc.injectionChannel.trySend(
                GestureCommand.MouseDragEnd(
                    x = x,
                    y = y,
                    totalDx = 0f,
                    totalDy = 0f,
                    button = button,
                    isCancel = false
                )
            )
            return true
        }

        fun onRawTouchMoveStartedFromController(): Boolean {
            val svc = activeInstance ?: return false
            if (svc.isServiceDestroyed) return false
            if (ControllerStateController.isTouchLockGrabActive.value) return false
            if (!svc.isUhidMouseRoutingActive() || !ControllerStateController.isRawTouchMouseActive.value) {
                return false
            }
            svc.mainHandler.post {
                if (svc.isServiceDestroyed ||
                    ControllerStateController.isTouchLockGrabActive.value ||
                    !svc.isUhidMouseRoutingActive() ||
                    !ControllerStateController.isRawTouchMouseActive.value
                ) {
                    return@post
                }
                svc.uhidSwipeActive = true
                svc.uhidFlagRestoreJob?.cancel()
                svc.uhidFlagRestoreJob = null
                svc.zoneDisabledByUhidClickOrDrag = true
                svc.applyZoneTouchableOnMain(
                    touchable = false,
                    logTag = "Mouse",
                    logMessage = "Mouse UHID: flag NOT_TOUCHABLE aktif (jari mulai bergerak)"
                )
            }
            return true
        }

        fun onRawTouchMoveEndedFromController(): Boolean {
            val svc = activeInstance ?: return false
            if (svc.isServiceDestroyed) return false
            if (ControllerStateController.isTouchLockGrabActive.value) return false
            svc.mainHandler.post {
                if (svc.isServiceDestroyed) return@post
                svc.uhidSwipeActive = false
                if (ControllerStateController.isTouchLockGrabActive.value) {
                    svc.cancelUhidFlagRestoreAndRestoreNow("kunci sentuh aktif")
                    return@post
                }
                if (!svc.isUhidMouseRoutingActive() || !ControllerStateController.isRawTouchMouseActive.value) {
                    svc.cancelUhidFlagRestoreAndRestoreNow("controller/UHID nonaktif")
                    return@post
                }
                if (!svc.uhidClickInProgress &&
                    svc.uhidPendingClickCount.get() == 0 &&
                    !svc.uhidDragPendingStart &&
                    svc.activeUhidDragButtonInQueue == 0 &&
                    !ControllerStateController.hasRawTouchFingerDown.value
                ) {
                    svc.cancelUhidFlagRestoreAndRestoreNow("jari terangkat")
                }
            }
            return true
        }

        fun triggerUhidMouseClickFromRawTouch(button: Int): Boolean {
            val svc = activeInstance ?: return false
            if (svc.isServiceDestroyed) return false
            if (!svc.isUhidMouseRoutingActive()) return false
            svc.uhidPendingClickCount.incrementAndGet()
            svc.mainHandler.post {
                if (!svc.isServiceDestroyed) {
                    svc.uhidFlagRestoreJob?.cancel()
                    svc.uhidFlagRestoreJob = null
                }
            }
            val sent = svc.injectionChannel.trySend(GestureCommand.UhidMouseClick(button)).isSuccess
            if (!sent) {
                svc.uhidPendingClickCount.updateAndGet { (it - 1).coerceAtLeast(0) }
                return false
            }
            return true
        }

        fun onRawTouchDragStartedFromController(button: Int): Boolean {
            val svc = activeInstance ?: return false
            if (svc.isServiceDestroyed) return false
            val hasRawSource = ControllerStateController.isRawTouchMouseActive.value ||
                ControllerStateController.isTouchLockGrabActive.value
            if (!svc.isUhidMouseRoutingActive() || !hasRawSource) {
                return false
            }
            svc.uhidDragPendingStart = true
            svc.uhidDragAwaitingRawFingerUp = true
            svc.mainHandler.post {
                if (!svc.isServiceDestroyed) {
                    svc.uhidFlagRestoreJob?.cancel()
                    svc.uhidFlagRestoreJob = null
                    svc.isMouseButtonHeldInQueue = true
                }
            }
            val sent = svc.injectionChannel.trySend(GestureCommand.UhidMouseDragStart(button)).isSuccess
            if (!sent) {
                svc.uhidDragPendingStart = false
                svc.uhidDragAwaitingRawFingerUp = false
                svc.mainHandler.post {
                    svc.isMouseButtonHeldInQueue = false
                }
                return false
            }
            return true
        }

        fun onRawTouchDragEndedFromController(button: Int): Boolean {
            val svc = activeInstance ?: return false
            if (svc.isServiceDestroyed) return false
            return svc.injectionChannel.trySend(
                GestureCommand.UhidMouseDragEnd(
                    button = button,
                    totalDx = 0f,
                    totalDy = 0f,
                    isCancel = false
                )
            ).isSuccess
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var windowManager: WindowManager? = null
    private var cursorWindowManager: WindowManager? = null
    private var touchZoneWindowManager: WindowManager? = null
    private var displayManager: DisplayManager? = null

    private val engine = PointerEngine()
    private var cursorView: CursorView? = null
    private var touchZoneView: TouchZoneView? = null

    private var cursorLayoutParams: WindowManager.LayoutParams? = null
    private var touchZoneLayoutParams: WindowManager.LayoutParams? = null

    private var currentUsingAccessibilityOverlay: Boolean? = null
    private var pendingWindowRecreate: Boolean = false
    private var isHoldActive: Boolean = false
    private var isMouseButtonHeldInQueue: Boolean = false
    private var isServiceDestroyed: Boolean = false

    private var sensorManager: SensorManager? = null
    private var shakeHandlerThread: HandlerThread? = null
    private var shakeHandler: Handler? = null
    @Volatile
    private var isShakeListenerRegistered: Boolean = false
    @Volatile
    private var hasTriggeredShakeStop: Boolean = false
    private var isStoppingFromShake: Boolean = false
    private val shakeEventTimesMs = ArrayDeque<Long>()
    private val shakeEventPeaks = ArrayDeque<Double>()
    private var lastShakePeakTimeMs: Long = 0L

    @Volatile
    private var isZoneTouchable: Boolean = true
    @Volatile
    private var lastZoneRestoredTimeMs: Long = 0L
    @Volatile
    private var lastTouchDownTimeMs: Long = 0L
    @Volatile
    private var lastCursorUpdateViewLayoutMs: Long = 0L
    @Volatile
    private var lastZoneUpdateViewLayoutMs: Long = 0L
    @Volatile
    private var lastMouseInjectTimeMs: Long = 0L
    @Volatile
    private var lastMouseInjectAction: String = "belum ada"
    @Volatile
    private var gestureHoverRealtimeOn: Boolean = false
    @Volatile
    private var gestureFlagSetTimeMs: Long = 0L
    @Volatile
    private var gestureLastRealtimeHoverTimeMs: Long = 0L
    private var zoneDisabledByNoHole: Boolean = false
    private var zoneDisabledByMouseTouch: Boolean = false
    @Volatile
    private var zoneDisabledByUhidClickOrDrag: Boolean = false
    @Volatile
    private var uhidClickInProgress: Boolean = false
    private val uhidPendingClickCount = AtomicInteger(0)
    @Volatile
    private var uhidDragPendingStart: Boolean = false
    @Volatile
    private var activeUhidDragButtonInQueue: Int = 0
    @Volatile
    private var uhidDragAwaitingRawFingerUp: Boolean = false
    @Volatile
    private var uhidSwipeActive: Boolean = false
    private var uhidDragWatcherJob: Job? = null
    private var uhidFlagRestoreJob: Job? = null
    private var isTouchActiveInZone: Boolean = false
    private var appliedZoneKeyboardKind: KeyboardDisplayKind = KeyboardDisplayKind.NONE
    private var appliedZoneKeyboardHeightPx: Int = 0
    private val appliedZoneKeyboardHoleBounds: Rect = Rect()
    private var pendingZoneKeyboardResize: Boolean = false

    private enum class KeyboardDisplayKind {
        NONE,
        DOCKED,
        FLOATING
    }

    private data class KeyboardZonePlan(
        val kind: KeyboardDisplayKind,
        val rawKbHeightPx: Int,
        val zoneWidth: Int,
        val zoneHeight: Int,
        val loggedBounds: Rect,
        val floatingHoleBounds: Rect?
    )

    private class GesturePerfSession {
        @Volatile
        var actionUpTimeMs: Long = 0L

        @Volatile
        var flagReleaseMs: Long = -1L

        private var injectCount: Int = 0
        private var injectTotalNs: Long = 0L
        private var injectMaxNs: Long = 0L
        private var injectOver8MsCount: Int = 0
        private var injectThreadName: String? = null

        private var handlerDelayCount: Int = 0
        private var handlerDelayTotalMs: Long = 0L
        private var handlerDelayMaxMs: Long = 0L

        private var mainTickCount: Int = 0
        private var mainTickTotalLagMs: Long = 0L
        private var mainTickMaxLagMs: Long = 0L
        private var mainTickOver50MsCount: Int = 0
        private var watchdogCaptureCount: Int = 0

        @Synchronized
        fun recordInject(durationNs: Long, threadName: String) {
            injectCount++
            injectTotalNs += durationNs
            if (durationNs > injectMaxNs) {
                injectMaxNs = durationNs
            }
            if (durationNs > 8_000_000L) {
                injectOver8MsCount++
            }
            if (injectThreadName == null) {
                injectThreadName = threadName
            }
        }

        @Synchronized
        fun recordHandlerDelay(delayMs: Long) {
            val clamped = delayMs.coerceAtLeast(0L)
            handlerDelayCount++
            handlerDelayTotalMs += clamped
            if (clamped > handlerDelayMaxMs) {
                handlerDelayMaxMs = clamped
            }
        }

        @Synchronized
        fun recordMainTick(lagMs: Long) {
            val clamped = lagMs.coerceAtLeast(0L)
            mainTickCount++
            mainTickTotalLagMs += clamped
            if (clamped > mainTickMaxLagMs) {
                mainTickMaxLagMs = clamped
            }
            if (clamped > 50L) {
                mainTickOver50MsCount++
            }
        }

        @Synchronized
        fun recordWatchdogCapture() {
            watchdogCaptureCount++
        }

        @Synchronized
        fun formatPerfSummary(): String {
            val avgInjectMs = if (injectCount > 0) (injectTotalNs / 1_000_000.0) / injectCount else 0.0
            val maxInjectMs = if (injectCount > 0) injectMaxNs / 1_000_000.0 else 0.0
            val threadLabel = injectThreadName ?: "-"
            val avgHandlerMs = if (handlerDelayCount > 0) handlerDelayTotalMs.toDouble() / handlerDelayCount else 0.0
            val maxHandlerMs = if (handlerDelayCount > 0) handlerDelayMaxMs else 0L
            val avgMainMs = if (mainTickCount > 0) mainTickTotalLagMs.toDouble() / mainTickCount else 0.0
            val maxMainMs = if (mainTickCount > 0) mainTickMaxLagMs else 0L
            val flagReleaseStr = if (flagReleaseMs >= 0L) "$flagReleaseMs ms" else "-"
            return String.format(
                Locale.US,
                "suntik=%d %.2f/%.2fms/%d thread=%s | handlerTelat %.2f/%dms | threadUtamaTelat %.2f/%dms/%d | lepasFlag=%s | watchdog=%d",
                injectCount,
                avgInjectMs,
                maxInjectMs,
                injectOver8MsCount,
                threadLabel,
                avgHandlerMs,
                maxHandlerMs,
                avgMainMs,
                maxMainMs,
                mainTickOver50MsCount,
                flagReleaseStr,
                watchdogCaptureCount
            )
        }
    }

    @Volatile
    private var activeGesturePerfSession: GesturePerfSession? = null

    @Volatile
    private var pendingFlagReleasePerfSession: GesturePerfSession? = null

    private val mainHeartbeatHandler = Handler(Looper.getMainLooper())
    private var isHeartbeatRunning: Boolean = false
    private var nextHeartbeatScheduledAtMs: Long = 0L
    @Volatile
    private var lastMainHeartbeatTimeMs: Long = 0L
    private var initialGcCount: Long? = null
    private var initialProcessCpuMs: Long = 0L

    private var watchdogHandlerThread: HandlerThread? = null
    private var watchdogHandler: Handler? = null
    @Volatile
    private var isWatchdogRunning: Boolean = false
    private var lastWatchdogCaptureMs: Long = 0L

    private var powerManager: PowerManager? = null
    private var thermalStatusListener: Any? = null
    private var isThermalListenerRegistered: Boolean = false

    private val mainHeartbeatRunnable: Runnable = object : Runnable {
        override fun run() {
            if (!isHeartbeatRunning || isServiceDestroyed) return
            val now = SystemClock.uptimeMillis()
            lastMainHeartbeatTimeMs = now
            val scheduledAt = nextHeartbeatScheduledAtMs
            if (scheduledAt > 0L) {
                activeGesturePerfSession?.recordMainTick((now - scheduledAt).coerceAtLeast(0L))
            }
            nextHeartbeatScheduledAtMs = now + 16L
            mainHeartbeatHandler.postDelayed(this, 16L)
        }
    }

    private val watchdogRunnable: Runnable = object : Runnable {
        override fun run() {
            if (!isWatchdogRunning || isServiceDestroyed) return
            val lastBeat = lastMainHeartbeatTimeMs
            if (lastBeat > 0L) {
                val now = SystemClock.uptimeMillis()
                val stallMs = now - lastBeat
                if (stallMs > 100L && (lastWatchdogCaptureMs == 0L || (now - lastWatchdogCaptureMs) >= 2000L)) {
                    lastWatchdogCaptureMs = now
                    val mainThread = Looper.getMainLooper().thread
                    val threadState = mainThread.state
                    val stackTrace = mainThread.stackTrace
                    activeGesturePerfSession?.recordWatchdogCapture()

                    val topFrame = stackTrace.firstOrNull()
                    val topFrameLabel = if (topFrame != null) {
                        "${topFrame.className}.${topFrame.methodName}"
                    } else {
                        "tidak tersedia"
                    }
                    val isMainIdle = topFrame != null && (
                        (topFrame.className.endsWith("MessageQueue") && topFrame.methodName == "nativePollOnce") ||
                            (topFrame.className.endsWith("MessageQueue") && topFrame.methodName == "next")
                        )
                    val idleSuffix = if (isMainIdle) {
                        " (thread utama idle, penundaan kemungkinan dari penjadwalan CPU)"
                    } else {
                        ""
                    }
                    Logger.log(
                        "Watchdog",
                        "thread utama tertahan $stallMs ms | state=$threadState | frame teratas=$topFrameLabel$idleSuffix"
                    )
                    val maxFrames = minOf(14, stackTrace.size)
                    for (i in 0 until maxFrames) {
                        val element = stackTrace[i]
                        val prefix = if (element.className.startsWith("com.sanny.pointertest")) "[APP] " else ""
                        val fileName = element.fileName ?: "UnknownSource"
                        val location = when {
                            element.isNativeMethod -> "$fileName:Native"
                            element.lineNumber >= 0 -> "$fileName:${element.lineNumber}"
                            else -> fileName
                        }
                        Logger.log("Watchdog", "$prefix  at ${element.className}.${element.methodName}($location)")
                    }
                }
            }
            if (isWatchdogRunning && !isServiceDestroyed) {
                watchdogHandler?.postDelayed(this, 50L)
            }
        }
    }

    private fun startWatchdog() {
        if (isWatchdogRunning || isServiceDestroyed) return
        val thread = HandlerThread("PerfWatchdog").apply { start() }
        val handler = Handler(thread.looper)
        watchdogHandlerThread = thread
        watchdogHandler = handler
        lastWatchdogCaptureMs = 0L
        isWatchdogRunning = true
        handler.postDelayed(watchdogRunnable, 50L)
    }

    private fun stopWatchdog() {
        isWatchdogRunning = false
        watchdogHandler?.removeCallbacks(watchdogRunnable)
        watchdogHandlerThread?.quitSafely()
        watchdogHandler = null
        watchdogHandlerThread = null
    }

    private fun thermalStatusName(status: Int): String {
        return when (status) {
            PowerManager.THERMAL_STATUS_NONE -> "NONE"
            PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
            PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
            PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
            PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
            else -> "UNKNOWN($status)"
        }
    }

    private fun readCurrentThermalStatusString(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return "n/a"
        return try {
            val pm = powerManager ?: (getSystemService(Context.POWER_SERVICE) as? PowerManager)
            if (pm != null) {
                val status = pm.currentThermalStatus
                "${thermalStatusName(status)}($status)"
            } else {
                "n/a"
            }
        } catch (_: Throwable) {
            "n/a"
        }
    }

    private fun setupThermalMonitor() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Logger.log("Thermal", "Status termal awal: tidak didukung (API ${Build.VERSION.SDK_INT})")
            return
        }
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        powerManager = pm
        if (pm == null) {
            Logger.log("Thermal", "Status termal awal: PowerManager tidak tersedia")
            return
        }
        try {
            val current = pm.currentThermalStatus
            Logger.log("Thermal", "Status termal awal: ${thermalStatusName(current)} ($current)")
        } catch (t: Throwable) {
            Logger.log("Thermal", "Gagal membaca status termal awal: ${t.message}")
        }
        try {
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                if (!isServiceDestroyed) {
                    Logger.log("Thermal", "Status termal berubah: ${thermalStatusName(status)} ($status)")
                }
            }
            pm.addThermalStatusListener(listener)
            thermalStatusListener = listener
            isThermalListenerRegistered = true
        } catch (t: Throwable) {
            Logger.log("Thermal", "Gagal memasang listener termal: ${t.message}")
        }
    }

    private fun teardownThermalMonitor() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && isThermalListenerRegistered) {
            try {
                val listener = thermalStatusListener as? PowerManager.OnThermalStatusChangedListener
                if (listener != null) {
                    powerManager?.removeThermalStatusListener(listener)
                }
            } catch (_: Throwable) {}
        }
        isThermalListenerRegistered = false
        thermalStatusListener = null
        powerManager = null
    }

    private fun readBatteryTempCelsius(): Double? {
        return try {
            val batteryIntent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val tempTenths = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                ?: Int.MIN_VALUE
            if (tempTenths != Int.MIN_VALUE) tempTenths / 10.0 else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun readArtGcCount(): Long? {
        return try {
            Debug.getRuntimeStat("art.gc.gc-count")?.toLongOrNull()
        } catch (_: Throwable) {
            null
        }
    }

    private fun startMainHeartbeat() {
        if (isHeartbeatRunning || isServiceDestroyed) return
        isHeartbeatRunning = true
        val now = SystemClock.uptimeMillis()
        lastMainHeartbeatTimeMs = now
        nextHeartbeatScheduledAtMs = now + 16L
        mainHeartbeatHandler.postDelayed(mainHeartbeatRunnable, 16L)
    }

    private fun stopMainHeartbeat() {
        isHeartbeatRunning = false
        nextHeartbeatScheduledAtMs = 0L
        lastMainHeartbeatTimeMs = 0L
        mainHeartbeatHandler.removeCallbacks(mainHeartbeatRunnable)
    }

    private fun startPeriodicMemoryAndGcMonitor() {
        serviceScope.launch(Dispatchers.Default) {
            while (isActive && !isServiceDestroyed) {
                delay(10_000L)
                if (isServiceDestroyed) break
                val runtime = Runtime.getRuntime()
                val usedMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024.0 * 1024.0)
                val currentGc = readArtGcCount()
                val baseGc = initialGcCount
                val gcLabel = if (currentGc != null && baseGc != null) {
                    "${(currentGc - baseGc).coerceAtLeast(0L)}"
                } else {
                    "n/a"
                }
                val batteryTemp = readBatteryTempCelsius()
                val batteryLabel = if (batteryTemp != null) {
                    String.format(Locale.US, "%.1f°C", batteryTemp)
                } else {
                    "n/a"
                }
                val thermalLabel = readCurrentThermalStatusString()
                val processCpuMs = (Process.getElapsedCpuTime() - initialProcessCpuMs).coerceAtLeast(0L)
                Logger.log(
                    "Perf",
                    String.format(
                        Locale.US,
                        "Memori=%.2f MB | GC sejak mulai=%s | baterai=%s | termal=%s | cpuProses=%d ms",
                        usedMb,
                        gcLabel,
                        batteryLabel,
                        thermalLabel,
                        processCpuMs
                    )
                )
            }
        }
    }

    private val shakeSensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            if (event == null || event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
            if (isServiceDestroyed || hasTriggeredShakeStop) return
            if (!GeneralAppSettings.shakeToStopEnabled.value &&
                !ControllerStateController.isTouchLockGrabActive.value
            ) {
                return
            }

            val x = event.values[0].toDouble()
            val y = event.values[1].toDouble()
            val z = event.values[2].toDouble()
            val magnitude = sqrt(x * x + y * y + z * z)
            val linearAccel = abs(magnitude - SensorManager.GRAVITY_EARTH.toDouble())
            if (linearAccel <= PointerConfig.shakeThreshold.toDouble()) return

            val now = SystemClock.uptimeMillis()
            if (lastShakePeakTimeMs > 0L && (now - lastShakePeakTimeMs) < PointerConfig.shakeMinGapMs) {
                return
            }
            lastShakePeakTimeMs = now

            while (shakeEventTimesMs.isNotEmpty() &&
                (now - shakeEventTimesMs.first()) > PointerConfig.shakeWindowMs
            ) {
                shakeEventTimesMs.removeFirst()
                shakeEventPeaks.removeFirst()
            }

            shakeEventTimesMs.addLast(now)
            shakeEventPeaks.addLast(linearAccel)

            if (shakeEventTimesMs.size >= PointerConfig.shakeCount) {
                val triggeredCount = shakeEventTimesMs.size
                val windowDurationMs = (now - shakeEventTimesMs.first()).coerceAtLeast(0L)
                val peakAccel = shakeEventPeaks.maxOrNull() ?: linearAccel

                shakeEventTimesMs.clear()
                shakeEventPeaks.clear()
                lastShakePeakTimeMs = 0L
                hasTriggeredShakeStop = true

                Logger.log(
                    "Shake",
                    String.format(
                        Locale.US,
                        "Goyang terpicu: jumlah=%d | puncak=%.2f m/s² | jendela=%d ms",
                        triggeredCount,
                        peakAccel,
                        windowDurationMs
                    )
                )
                mainHandler.post {
                    handleShakeStopTriggered()
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private fun registerShakeDetector() {
        if (isShakeListenerRegistered || isServiceDestroyed) return
        val sm = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val accel = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (sm == null || accel == null) {
            Logger.log("Shake", "Sensor akselerometer tidak tersedia; fitur goyang untuk berhenti nonaktif.")
            return
        }
        val thread = HandlerThread("PointerShakeDetector").apply { start() }
        val handler = Handler(thread.looper)
        val registered = sm.registerListener(
            shakeSensorListener,
            accel,
            SensorManager.SENSOR_DELAY_GAME,
            handler
        )
        if (registered) {
            sensorManager = sm
            shakeHandlerThread = thread
            shakeHandler = handler
            isShakeListenerRegistered = true
            Logger.log("Shake", "Listener akselerometer (goyang untuk berhenti) dipasang.")
        } else {
            thread.quitSafely()
            Logger.log("Shake", "Gagal memasang listener akselerometer.")
        }
    }

    private fun unregisterShakeDetector() {
        if (!isShakeListenerRegistered) {
            shakeHandlerThread?.quitSafely()
            shakeHandlerThread = null
            shakeHandler = null
            sensorManager = null
            return
        }
        try {
            sensorManager?.unregisterListener(shakeSensorListener)
        } catch (_: Throwable) {}
        shakeHandlerThread?.quitSafely()
        shakeHandlerThread = null
        shakeHandler = null
        sensorManager = null
        isShakeListenerRegistered = false
        Logger.log("Shake", "Listener akselerometer (goyang untuk berhenti) dilepas.")
    }

    private fun handleShakeStopTriggered() {
        if (isServiceDestroyed || isStoppingFromShake) return
        isStoppingFromShake = true
        ControllerService.releaseTouchLockAndSafetyStop()

        serviceScope.launch {
            try {
                // 1. Jika sedang ada drag atau tombol mouse tertahan, suntik ACTION_BUTTON_RELEASE dan ACTION_UP dulu
                if (engine.isGestureActive) {
                    engine.forceReleaseActiveGesture(isCancel = true)
                }
                if (!isServiceDestroyed) {
                    val ack = CompletableDeferred<Unit>()
                    if (injectionChannel.trySend(GestureCommand.ShakeStopSync(ack)).isSuccess) {
                        withTimeoutOrNull(800L) {
                            ack.await()
                        }
                    }
                }

                // 2. Hapus flag NOT_TOUCHABLE jika sedang terpasang
                if (!isServiceDestroyed) {
                    restoreZoneTouchableOnCleanup(logIfMouseWasDisabled = true)
                }

                // 3. Panggil jalur berhenti yang sama dengan tombol Stop di aplikasi
                if (!isServiceDestroyed) {
                    stopService(Intent(this@PointerService, PointerService::class.java))
                }
            } catch (_: Throwable) {
                if (!isServiceDestroyed) {
                    restoreZoneTouchableOnCleanup(logIfMouseWasDisabled = true)
                    stopService(Intent(this@PointerService, PointerService::class.java))
                }
            }
        }
    }

    private fun formatSinceDownMs(nowMs: Long = SystemClock.uptimeMillis()): String {
        val downMs = lastTouchDownTimeMs
        return if (downMs > 0L) "${(nowMs - downMs).coerceAtLeast(0L)} ms" else "belum ada DOWN"
    }

    private fun recordAndLogUpdateViewLayout(windowName: String, @Suppress("UNUSED_PARAMETER") callerName: String) {
        val now = SystemClock.uptimeMillis()
        when (windowName) {
            "kursor" -> lastCursorUpdateViewLayoutMs = now
            "zona" -> lastZoneUpdateViewLayoutMs = now
        }
    }

    private fun timedUpdateViewLayout(
        wm: WindowManager,
        view: android.view.View,
        lp: WindowManager.LayoutParams,
        windowName: String,
        callerName: String
    ) {
        recordAndLogUpdateViewLayout(windowName, callerName)
        val startNs = System.nanoTime()
        try {
            wm.updateViewLayout(view, lp)
        } finally {
            touchZoneView?.recordUpdateViewLayoutDuration(System.nanoTime() - startNs)
        }
    }

    private fun recordMouseInjection(actionLabel: String, timestampMs: Long = SystemClock.uptimeMillis()) {
        lastMouseInjectAction = actionLabel
        lastMouseInjectTimeMs = timestampMs
    }

    private val zoneTouchableTimeoutRunnable = Runnable {
        if (!isZoneTouchable) {
            Logger.log(
                "TouchZone",
                "Pengaman 30 detik: zona NOT_TOUCHABLE terlalu lama, memulihkan touchable otomatis."
            )
            val wasMouseTouchDisabled = zoneDisabledByMouseTouch || zoneDisabledByUhidClickOrDrag
            uhidFlagRestoreJob?.cancel()
            uhidFlagRestoreJob = null
            uhidDragWatcherJob?.cancel()
            uhidDragWatcherJob = null
            uhidClickInProgress = false
            uhidPendingClickCount.set(0)
            uhidDragPendingStart = false
            activeUhidDragButtonInQueue = 0
            uhidDragAwaitingRawFingerUp = false
            uhidSwipeActive = false
            if (zoneDisabledByUhidClickOrDrag) {
                ControllerService.setUhidTouchMouseButton(MotionEvent.BUTTON_PRIMARY, false)
                ControllerService.setUhidTouchMouseButton(MotionEvent.BUTTON_SECONDARY, false)
            }
            zoneDisabledByNoHole = false
            zoneDisabledByMouseTouch = false
            zoneDisabledByUhidClickOrDrag = false
            applyZoneTouchableOnMain(
                touchable = true,
                logTag = if (wasMouseTouchDisabled) "Mouse" else "Pointer",
                logMessage = if (wasMouseTouchDisabled) {
                    "Mouse: flag NOT_TOUCHABLE dihapus (timeout 30d) | sejak DOWN=${formatSinceDownMs()}"
                } else {
                    "Zona sentuh aktif kembali"
                }
            )
        }
    }

    private var screenWidth: Int = 1080
    private var screenHeight: Int = 2400
    private var lastRotation: Int = -1

    private sealed class GestureCommand {
        // Mode NORMAL
        data class Tap(val x: Float, val y: Float) : GestureCommand()
        data class HoldStart(val x: Float, val y: Float) : GestureCommand()
        data class HoldMove(val x: Float, val y: Float) : GestureCommand()
        data class HoldEnd(
            val x: Float,
            val y: Float,
            val totalDx: Float,
            val totalDy: Float,
            val isCancel: Boolean
        ) : GestureCommand()

        // Mode MOUSE
        data class MouseBeginGesture(
            val hoverRealtimeOn: Boolean,
            val perfSession: GesturePerfSession
        ) : GestureCommand()
        data class MouseHoverMove(
            val x: Float,
            val y: Float,
            val reason: String,
            val isRealtime: Boolean = false
        ) : GestureCommand()
        data class MouseRealtimeHoverEnd(
            val x: Float,
            val y: Float,
            val releaseDelayMs: Long
        ) : GestureCommand()
        data class MouseEndGestureSummary(
            val isCancel: Boolean,
            val perfSession: GesturePerfSession?
        ) : GestureCommand()
        data class MouseClick(val x: Float, val y: Float, val button: Int) : GestureCommand()
        data class MouseDragStart(val x: Float, val y: Float, val button: Int) : GestureCommand()
        data class MouseDragMove(val x: Float, val y: Float, val button: Int) : GestureCommand()
        data class MouseDragEnd(
            val x: Float,
            val y: Float,
            val totalDx: Float,
            val totalDy: Float,
            val button: Int,
            val isCancel: Boolean
        ) : GestureCommand()
        data class MouseScroll(val x: Float, val y: Float, val vScroll: Float) : GestureCommand()
        data class UhidMouseClick(val button: Int) : GestureCommand()
        data class UhidMouseDragStart(val button: Int) : GestureCommand()
        data class UhidMouseDragEnd(
            val button: Int,
            val totalDx: Float,
            val totalDy: Float,
            val isCancel: Boolean
        ) : GestureCommand()
        data class ShakeStopSync(val ack: CompletableDeferred<Unit>) : GestureCommand()
    }

    private val injectionChannel = Channel<GestureCommand>(Channel.UNLIMITED)

    // Listener Shizuku untuk memicu evaluasi ulang backend aktif & keselamatan mode mouse
    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        BackendSelector.evaluate()
        if (PointerModeController.appMode.value == PointerAppMode.SYSTEM_MOUSE &&
            PointerServiceController.isServiceRunning.value
        ) {
            val hub = ControllerInputHub.get(applicationContext)
            hub.ensureSystemMouseStarted()
            hub.retryUhidIfNeeded()
        }
        mainHandler.post {
            updateCursorBackendReady()
        }
    }
    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        EventInjector.reset()
        BackendSelector.evaluate()
        mainHandler.post {
            handleShizukuUnavailableInMouseMode()
            updateCursorBackendReady()
        }
    }
    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { _, _ ->
            BackendSelector.evaluate()
            if (PointerModeController.appMode.value == PointerAppMode.SYSTEM_MOUSE &&
                PointerServiceController.isServiceRunning.value
            ) {
                val hub = ControllerInputHub.get(applicationContext)
                hub.ensureSystemMouseStarted()
                hub.retryUhidIfNeeded()
            }
            mainHandler.post {
                handleShizukuUnavailableInMouseMode()
                updateCursorBackendReady()
            }
        }

    // Listener rotasi dan perubahan ukuran display
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            handleDisplayOrConfigurationChanged()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        createNotificationChannel()

        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        displayManager?.registerDisplayListener(displayListener, mainHandler)

        setupShizukuListeners()
        calculateScreenDimensions()
        engine.initializePosition(screenWidth, screenHeight)

        // Catat posisi pointer saat mulai (KOMPONEN 7)
        Logger.log(
            "Pointer",
            "Pointer dimulai di posisi tengah: (${engine.pointerX.toInt()}, ${engine.pointerY.toInt()}) px (Ukuran layar: ${screenWidth}x${screenHeight})"
        )

        BackendSelector.init(applicationContext)
        PointerModeController.ensureLoaded(applicationContext)
        NormalModeSettings.ensureLoaded(applicationContext)
        AppMouseSettings.ensureLoaded(applicationContext)
        GeneralAppSettings.ensureLoaded(applicationContext)
        ControllerConfigStore.ensureLoaded(applicationContext)
        HoverRealtimeSettings.read(applicationContext)
        ClickModeSettings.read(applicationContext)
        engine.setMode(PointerModeController.mode.value)
        setupPointerEngineCallbacks()
        serviceScope.launch(Dispatchers.IO) {
            processInjectionQueue()
        }
        attachOverlayWindows()

        // Pantau status AccessibilityService, tinggi keyboard IME, backend, mode pointer, & hover real-time
        observeKeyboardHeight()
        observeActiveBackend()
        observeAccessibilityConnection()
        observePointerMode()
        observeCursorAppearanceSettings()
        observeHoverRealtime()
        observeSystemMouseSession()
        observeUhidMouseActive()
        observeShakeToStopSetting()

        BackendSelector.evaluate()
        updateCursorBackendReady()

        initialGcCount = readArtGcCount()
        initialProcessCpuMs = Process.getElapsedCpuTime()
        setupThermalMonitor()
        startMainHeartbeat()
        startWatchdog()
        startPeriodicMemoryAndGcMonitor()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_POINTER -> {
                Logger.log("Pointer", "Perintah berhenti diterima dari notifikasi.")
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_MODE -> {
                PointerModeController.cycleNextAppMode(this)
                updateNotification()
                return START_STICKY
            }
            ACTION_TOGGLE_HOVER_REALTIME -> {
                HoverRealtimeSettings.toggle(this)
                updateNotification()
                return START_STICKY
            }
        }

        val notification = createNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        PointerServiceController.setRunning(true)
        BasePointerTileService.requestBothTilesUpdate(this)
        Logger.log("Pointer", "PointerService berhasil berjalan sebagai Foreground Service.")
        if (PointerModeController.appMode.value == PointerAppMode.SYSTEM_MOUSE) {
            ControllerInputHub.get(applicationContext).ensureSystemMouseStarted()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        isServiceDestroyed = true
        activeInstance = null
        try {
            PointerServiceController.setRunning(false)
            ControllerService.releaseTouchLockOnPointerStop()
            ControllerInputHub.getIfCreated()?.setSystemMouseActive(false)
            BasePointerTileService.requestBothTilesUpdate(this)
            _windowTypeStatus.value = "Tidak aktif"
            engine.cancelAll()
            injectionChannel.close()
            removeShizukuListeners()
            displayManager?.unregisterDisplayListener(displayListener)
        } finally {
            stopWatchdog()
            teardownThermalMonitor()
            unregisterShakeDetector()
            stopMainHeartbeat()
            uhidFlagRestoreJob?.cancel()
            uhidFlagRestoreJob = null
            uhidDragWatcherJob?.cancel()
            uhidDragWatcherJob = null
            uhidClickInProgress = false
            uhidPendingClickCount.set(0)
            uhidDragPendingStart = false
            activeUhidDragButtonInQueue = 0
            uhidDragAwaitingRawFingerUp = false
            ControllerService.setUhidTouchMouseButton(MotionEvent.BUTTON_PRIMARY, false)
            ControllerService.setUhidTouchMouseButton(MotionEvent.BUTTON_SECONDARY, false)
            restoreZoneTouchableOnCleanup(logIfMouseWasDisabled = true)
            mainHandler.removeCallbacksAndMessages(null)
            serviceScope.cancel()
            removeCursorWindow()
            removeTouchZoneWindow()
            currentUsingAccessibilityOverlay = null
        }

        Logger.log("Pointer", "PointerService dihentikan, semua jendela overlay dilepas.")
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        handleDisplayOrConfigurationChanged()
    }

    // ==========================================
    // Notification & Channel Setup
    // ==========================================

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Layanan Pointer",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Menampilkan status layanan pointer aktif"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, PointerService::class.java).apply {
            action = ACTION_STOP_POINTER
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val appMode = PointerModeController.appMode.value
        val modeLabel = appMode.displayName()
        val isHoverRealtime = HoverRealtimeSettings.read(this)
        val hoverActionLabel = if (isHoverRealtime) "Hover: ON" else "Hover: OFF"
        val uhidReady = ControllerStateController.isUhidHardwareReady.value

        val toggleModeIntent = Intent(this, PointerService::class.java).apply {
            action = ACTION_TOGGLE_MODE
        }
        val toggleModePendingIntent = PendingIntent.getService(
            this,
            2,
            toggleModeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val toggleHoverIntent = Intent(this, PointerService::class.java).apply {
            action = ACTION_TOGGLE_HOVER_REALTIME
        }
        val toggleHoverPendingIntent = PendingIntent.getService(
            this,
            3,
            toggleHoverIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val contentText = when (appMode) {
            PointerAppMode.NORMAL -> "Mode aktif: Mode Biasa"
            PointerAppMode.APP_MOUSE -> "Mode aktif: Mouse Aplikasi (Shizuku) | $hoverActionLabel"
            PointerAppMode.SYSTEM_MOUSE -> when {
                ControllerStateController.isTouchLockGrabActive.value -> "Mode aktif: Mouse Sistem (Kunci Sentuh AKTIF)"
                uhidReady -> "Mode aktif: Mouse Sistem (UHID siap)"
                else -> "Mode aktif: Mouse Sistem (UHID belum siap)"
            }
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Pointer aktif ($modeLabel)")
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(openPendingIntent)
            .addAction(android.R.drawable.ic_menu_manage, "Ganti Mode", toggleModePendingIntent)

        if (appMode == PointerAppMode.APP_MOUSE) {
            builder.addAction(android.R.drawable.ic_menu_compass, hoverActionLabel, toggleHoverPendingIntent)
        }

        return builder
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Hentikan", stopPendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification() {
        if (isServiceDestroyed) return
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIFICATION_ID, createNotification())
        } catch (_: Throwable) {}
    }

    // ==========================================
    // Display & Orientation Handling
    // ==========================================

    private fun calculateScreenDimensions() {
        val wm = windowManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            screenWidth = bounds.width().coerceAtLeast(1)
            screenHeight = bounds.height().coerceAtLeast(1)
            lastRotation = displayManager?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            screenWidth = dm.widthPixels.coerceAtLeast(1)
            screenHeight = dm.heightPixels.coerceAtLeast(1)
            @Suppress("DEPRECATION")
            lastRotation = wm.defaultDisplay.rotation
        }
    }

    private fun handleDisplayOrConfigurationChanged() {
        val prevRotation = lastRotation
        calculateScreenDimensions()

        engine.onScreenSizeChanged(screenWidth, screenHeight)

        if (lastRotation != prevRotation) {
            val rotationStr = when (lastRotation) {
                Surface.ROTATION_0 -> "0° (Tegak)"
                Surface.ROTATION_90 -> "90° (Lanskap)"
                Surface.ROTATION_180 -> "180°"
                Surface.ROTATION_270 -> "270° (Lanskap Terbalik)"
                else -> "$lastRotation"
            }
            // Catat saat rotasi berubah (KOMPONEN 7)
            Logger.log(
                "Pointer",
                "Rotasi layar berubah: $rotationStr (${screenWidth}x${screenHeight} px) | Posisi pointer: (${engine.pointerX.toInt()}, ${engine.pointerY.toInt()})"
            )
        }

        updateWindowLayouts()
    }

    // ==========================================
    // Overlay Windows Management
    // ==========================================

    private fun resolveOverlayTarget(): Pair<WindowManager?, Boolean> {
        val accService = if (KeyboardAccessibilityService.isConnected.value) {
            KeyboardAccessibilityService.instance
        } else {
            null
        }
        if (accService != null) {
            val accWm = accService.getSystemService(WindowManager::class.java)
            if (accWm != null) {
                return Pair(accWm, true)
            }
        }
        return Pair(windowManager, false)
    }

    private fun attachOverlayWindows() {
        if (isServiceDestroyed) return
        val (targetWm, useAccessibilityOverlay) = resolveOverlayTarget()
        currentUsingAccessibilityOverlay = useAccessibilityOverlay

        val windowTypeLabel = if (useAccessibilityOverlay) {
            "ACCESSIBILITY_OVERLAY (tepercaya, alpha 1.0)"
        } else {
            "APPLICATION_OVERLAY (cadangan, alpha 0.5/0.5)"
        }
        Logger.log("Pointer", "Jendela: $windowTypeLabel")
        _windowTypeStatus.value = windowTypeLabel

        createCursorWindow(targetWm, useAccessibilityOverlay)
        if (!ControllerStateController.isTouchLockGrabActive.value) {
            createTouchZoneWindow(targetWm, useAccessibilityOverlay)
        } else {
            Logger.log("TouchLock", "TouchZone dilewati saat attach (Kunci Sentuh aktif).")
        }

        if (cursorView == null && touchZoneView == null) {
            _windowTypeStatus.value = "Gagal dipasang (butuh izin overlay)"
        } else {
            ControllerService.notifyPointerOverlayAttached(this)
        }
    }

    private fun recreateOverlayWindows() {
        if (isServiceDestroyed) return
        pendingWindowRecreate = false
        removeCursorWindow()
        removeTouchZoneWindow()
        attachOverlayWindows()
    }

    private fun createCursorWindow(targetWm: WindowManager?, useAccessibilityOverlay: Boolean) {
        val view = CursorView(this)
        view.updatePosition(engine.pointerX, engine.pointerY)
        view.setBackendReady(isSelectedModeBackendReady())
        view.setHolding(engine.isHolding)
        val appMode = PointerModeController.appMode.value
        val useHardwareCursor = isUhidMouseRoutingActive()
        val hiddenBySetting = appMode == PointerAppMode.NORMAL && !NormalModeSettings.showCursor.value
        if (appMode == PointerAppMode.APP_MOUSE) {
            view.applyAppearance(
                AppMouseSettings.cursorStyle.value,
                AppMouseSettings.cursorColor.value,
                AppMouseSettings.cursorSizePercent.value
            )
        } else {
            view.applyAppearance(
                AppCursorStyle.ARROW,
                AppCursorColor.WHITE,
                AppMouseSettings.DEFAULT_CURSOR_SIZE_PERCENT
            )
        }
        view.setHiddenForUhidMouse(useHardwareCursor)
        view.setHiddenByModeSetting(hiddenBySetting)
        val hideCursorWindow = useHardwareCursor || hiddenBySetting
        view.visibility = if (hideCursorWindow) View.GONE else View.VISIBLE
        cursorView = view

        val layoutFlag = if (useAccessibilityOverlay) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        // FLAG_NOT_TOUCHABLE dan FLAG_NOT_FOCUSABLE agar kursor tidak mengganggu interaksi apa pun
        val lp = WindowManager.LayoutParams(
            screenWidth,
            screenHeight,
            layoutFlag,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            alpha = if (hideCursorWindow) 0f else if (useAccessibilityOverlay) 1.0f else 0.5f
        }

        cursorLayoutParams = lp
        try {
            val wm = targetWm ?: throw IllegalStateException("WindowManager tidak tersedia")
            wm.addView(view, lp)
            cursorWindowManager = wm
            Logger.log("Pointer", "Jendela kursor berhasil dipasang.")
        } catch (t: Throwable) {
            cursorView = null
            cursorLayoutParams = null
            cursorWindowManager = null
            Logger.log("Pointer", "Gagal memasang jendela kursor: ${t.message}")
        }
    }

    private fun removeCursorWindow() {
        val wm = cursorWindowManager ?: windowManager
        cursorView?.let { view ->
            try {
                wm?.removeView(view)
            } catch (_: Throwable) {}
        }
        cursorView = null
        cursorLayoutParams = null
        cursorWindowManager = null
    }

    private fun createTouchZoneWindow(targetWm: WindowManager?, useAccessibilityOverlay: Boolean) {
        val view = TouchZoneView(this, engine).apply {
            onMouseTouchRestoreRequest = {
                handleMouseTouchZoneTouchable(touchable = true, reason = "jari terangkat")
            }
            isZoneNotTouchableProvider = {
                !isZoneTouchable ||
                    (((touchZoneLayoutParams?.flags ?: 0) and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0)
            }
            zoneLayoutFlagsProvider = {
                touchZoneLayoutParams?.flags ?: 0
            }
            onTouchDownTimestamp = { downMs ->
                isTouchActiveInZone = true
                lastTouchDownTimeMs = downMs
                gestureFlagSetTimeMs = 0L
                gestureLastRealtimeHoverTimeMs = 0L
                val session = GesturePerfSession()
                activeGesturePerfSession = session
                val hoverRtEnabled = HoverRealtimeSettings.read(this@PointerService)
                val clickMode = ClickModeSettings.read(this@PointerService)
                val appMode = PointerModeController.appMode.value
                val isAppMouse = appMode == PointerAppMode.APP_MOUSE
                val isSystemMouse = appMode == PointerAppMode.SYSTEM_MOUSE
                val uhidMouseActive = isUhidMouseRoutingActive()
                val effectiveHoverRt = if (isAppMouse) hoverRtEnabled else false
                gestureHoverRealtimeOn = isAppMouse && effectiveHoverRt
                engine.setHoverRealtimeForGesture(effectiveHoverRt)
                engine.setClickModeForGesture(if (isAppMouse) clickMode else ClickMode.SEIMBANG)
                if (isSystemMouse) {
                    val routeName = if (uhidMouseActive) "UHID_MOUSE_RELATIF" else "UHID_BELUM_SIAP"
                    Logger.log(
                        "Mouse",
                        "Jalur geseran jari: $routeName (controllerOn=${ControllerStateController.isControllerOn.value}, " +
                            "uhidReady=${ControllerStateController.isUhidHardwareReady.value}, mode=$appMode)"
                    )
                } else if (isAppMouse) {
                    Logger.log(
                        "Mouse",
                        "Jalur geseran jari: MOUSE_APLIKASI (mode=$appMode, hoverRealtime=$effectiveHoverRt)"
                    )
                }
                if (isAppMouse) {
                    injectionChannel.trySend(GestureCommand.MouseBeginGesture(effectiveHoverRt, session))
                }
            }
            onTouchUpTimestamp = { upMs ->
                activeGesturePerfSession?.actionUpTimeMs = upMs
            }
            onTouchEndedOrCanceled = {
                isTouchActiveInZone = false
                checkPendingActionsBetweenGestures()
            }
            onNormalGesturePerfEnd = {
                val session = activeGesturePerfSession
                if (session != null) {
                    Logger.log("Perf", session.formatPerfSummary())
                }
            }
            cancelDiagnosticsProvider = { nowUptime ->
                val sinceCursorLayout = if (lastCursorUpdateViewLayoutMs > 0L) {
                    "${(nowUptime - lastCursorUpdateViewLayoutMs).coerceAtLeast(0L)} ms"
                } else {
                    "belum"
                }
                val sinceZoneLayout = if (lastZoneUpdateViewLayoutMs > 0L) {
                    "${(nowUptime - lastZoneUpdateViewLayoutMs).coerceAtLeast(0L)} ms"
                } else {
                    "belum"
                }
                val sinceMouseInject = if (lastMouseInjectTimeMs > 0L) {
                    "${(nowUptime - lastMouseInjectTimeMs).coerceAtLeast(0L)} ms ($lastMouseInjectAction)"
                } else {
                    "belum ada"
                }
                "sejakUpdateKursor=$sinceCursorLayout | sejakUpdateZona=$sinceZoneLayout | sejakSuntikMouse=$sinceMouseInject"
            }
            cancelHoverRealtimeDiagProvider = { nowUptime ->
                if (PointerModeController.appMode.value == PointerAppMode.APP_MOUSE && gestureHoverRealtimeOn) {
                    val sinceFlagMs = if (gestureFlagSetTimeMs > 0L) {
                        "${(nowUptime - gestureFlagSetTimeMs).coerceAtLeast(0L)} ms"
                    } else {
                        "belum dipasang"
                    }
                    val sinceLastHoverMs = if (gestureLastRealtimeHoverTimeMs > 0L) {
                        "${(nowUptime - gestureLastRealtimeHoverTimeMs).coerceAtLeast(0L)} ms"
                    } else {
                        "belum ada"
                    }
                    "Mouse CANCEL (hoverRealtime NYALA): sejakFlagDipasang=$sinceFlagMs | sejakHoverTerakhir=$sinceLastHoverMs"
                } else {
                    null
                }
            }
            isExternalRawTouchActiveProvider = {
                isUhidMouseRoutingActive() && ControllerStateController.isRawTouchMouseActive.value
            }
        }
        touchZoneView = view

        val layoutFlag = if (useAccessibilityOverlay) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val kbPlan = computeKeyboardZonePlan()

        // FLAG_NOT_FOCUSABLE, transparan, menangkap semua sentuhan
        val lp = WindowManager.LayoutParams(
            kbPlan.zoneWidth,
            kbPlan.zoneHeight,
            layoutFlag,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            alpha = if (useAccessibilityOverlay) 1.0f else 0.5f
        }

        touchZoneLayoutParams = lp
        mainHandler.removeCallbacks(zoneTouchableTimeoutRunnable)
        isZoneTouchable = true
        lastZoneRestoredTimeMs = 0L
        zoneDisabledByNoHole = false
        zoneDisabledByMouseTouch = false
        isTouchActiveInZone = false
        appliedZoneKeyboardKind = kbPlan.kind
        appliedZoneKeyboardHeightPx = if (kbPlan.kind == KeyboardDisplayKind.DOCKED) kbPlan.rawKbHeightPx else 0
        appliedZoneKeyboardHoleBounds.set(kbPlan.loggedBounds)
        pendingZoneKeyboardResize = false

        try {
            val wm = targetWm ?: throw IllegalStateException("WindowManager tidak tersedia")
            wm.addView(view, lp)
            touchZoneWindowManager = wm
            Logger.log("Pointer", "Jendela zona sentuh berhasil dipasang (Tinggi: ${kbPlan.zoneHeight}px).")
            view.updatePointerHole(engine.pointerX, engine.pointerY)
            view.updateKeyboardHole(kbPlan.floatingHoleBounds)
            view.setupHoleMode()
            if (kbPlan.kind != KeyboardDisplayKind.NONE) {
                val b = kbPlan.loggedBounds
                val kindStr = if (kbPlan.kind == KeyboardDisplayKind.DOCKED) "menempel" else "melayang"
                Logger.log(
                    "TouchZone",
                    "Lubang keyboard AKTIF | batas=${b.left},${b.top},${b.right},${b.bottom} | jenis=$kindStr"
                )
            }
        } catch (t: Throwable) {
            touchZoneView = null
            touchZoneLayoutParams = null
            touchZoneWindowManager = null
            Logger.log("Pointer", "Gagal memasang jendela zona sentuh: ${t.message}")
        }
    }

    private fun removeTouchZoneWindow() {
        mainHandler.removeCallbacks(zoneTouchableTimeoutRunnable)
        uhidFlagRestoreJob?.cancel()
        uhidFlagRestoreJob = null
        uhidDragWatcherJob?.cancel()
        uhidDragWatcherJob = null
        uhidClickInProgress = false
        uhidPendingClickCount.set(0)
        uhidDragPendingStart = false
        activeUhidDragButtonInQueue = 0
        uhidDragAwaitingRawFingerUp = false
        isZoneTouchable = true
        zoneDisabledByNoHole = false
        zoneDisabledByMouseTouch = false
        zoneDisabledByUhidClickOrDrag = false
        isTouchActiveInZone = false
        pendingZoneKeyboardResize = false
        appliedZoneKeyboardKind = KeyboardDisplayKind.NONE
        appliedZoneKeyboardHeightPx = 0
        appliedZoneKeyboardHoleBounds.setEmpty()
        val wm = touchZoneWindowManager ?: windowManager
        touchZoneView?.let { view ->
            view.onMouseTouchRestoreRequest = null
            view.isZoneNotTouchableProvider = null
            view.zoneLayoutFlagsProvider = null
            view.onTouchDownTimestamp = null
            view.onTouchUpTimestamp = null
            view.onTouchEndedOrCanceled = null
            view.onNormalGesturePerfEnd = null
            view.cancelDiagnosticsProvider = null
            view.cancelHoverRealtimeDiagProvider = null
            view.isExternalRawTouchActiveProvider = null
            try {
                wm?.removeView(view)
            } catch (_: Throwable) {}
        }
        touchZoneView = null
        touchZoneLayoutParams = null
        touchZoneWindowManager = null
    }

    private fun updateWindowLayouts() {
        try {
            cursorView?.let { view ->
                cursorLayoutParams?.let { lp ->
                    lp.width = screenWidth
                    lp.height = screenHeight
                    (cursorWindowManager ?: windowManager)?.let { wm ->
                        timedUpdateViewLayout(wm, view, lp, "kursor", "updateWindowLayouts")
                    }
                }
            }

            syncTouchZoneKeyboardLayout(
                fromRotationOrDisplay = true,
                callerName = "updateWindowLayouts"
            )
        } catch (t: Throwable) {
            Logger.log("Pointer", "Error updateViewLayout: ${t.message}")
        }
    }

    // ==========================================
    // Engine Callbacks & Serialized Gesture Injection
    // ==========================================

    private fun setupPointerEngineCallbacks() {
        // Gerakan mulus 60 fps ke CursorView dan pembaruan lubang TouchZoneView
        engine.onPositionChanged = { x, y ->
            if (!isUhidMouseRoutingActive()) {
                cursorView?.updatePosition(x, y)
                touchZoneView?.updatePointerHole(x, y)
            }
        }

        // Gerakan relatif tanpa clamp ke mouse virtual UHID saat Mouse Sistem aktif dan Controller ON
        engine.onMouseRelativeMoved = { dx, dy ->
            if (isUhidMouseRoutingActive() &&
                !ControllerStateController.isRawTouchMouseActive.value &&
                !ControllerStateController.isTouchLockGrabActive.value
            ) {
                ControllerService.sendUhidMouseMove(dx, dy)
            }
        }

        // Gestur mode biasa: Tap, HOLD, Tahan lalu Geser (diserialkan via Channel UNLIMITED)
        engine.onTapTriggered = { targetX, targetY ->
            injectionChannel.trySend(GestureCommand.Tap(targetX, targetY))
        }

        engine.onHoldStarted = { targetX, targetY ->
            isHoldActive = true
            cursorView?.setHolding(true)
            injectionChannel.trySend(GestureCommand.HoldStart(targetX, targetY))
        }

        engine.onHoldMoved = { targetX, targetY ->
            injectionChannel.trySend(GestureCommand.HoldMove(targetX, targetY))
        }

        engine.onHoldEnded = { targetX, targetY, totalDx, totalDy, isCancel ->
            cursorView?.setHolding(false)
            injectionChannel.trySend(
                GestureCommand.HoldEnd(
                    x = targetX,
                    y = targetY,
                    totalDx = totalDx,
                    totalDy = totalDy,
                    isCancel = isCancel
                )
            )
        }

        // Gestur mode mouse: Hover, Klik Kiri/Kanan, Drag Kiri/Kanan, Scroll 2 Jari
        engine.onMouseHoverMoved = { targetX, targetY, reason ->
            if (PointerModeController.appMode.value == PointerAppMode.APP_MOUSE && !isUhidMouseRoutingActive()) {
                injectionChannel.trySend(
                    GestureCommand.MouseHoverMove(targetX, targetY, reason, isRealtime = false)
                )
            }
        }

        engine.onMouseRealtimeHoverTick = { targetX, targetY ->
            if (PointerModeController.appMode.value == PointerAppMode.APP_MOUSE && !isUhidMouseRoutingActive()) {
                injectionChannel.trySend(
                    GestureCommand.MouseHoverMove(targetX, targetY, "hoverRealtime", isRealtime = true)
                )
            }
        }

        engine.onMouseRealtimeHoverEnd = { targetX, targetY ->
            if (PointerModeController.appMode.value == PointerAppMode.APP_MOUSE && !isUhidMouseRoutingActive()) {
                injectionChannel.trySend(
                    GestureCommand.MouseRealtimeHoverEnd(
                        x = targetX,
                        y = targetY,
                        releaseDelayMs = PointerConfig.flagReleaseDelayMs
                    )
                )
            }
        }

        engine.onMouseGestureEndedForSummary = { isCancel ->
            if (PointerModeController.appMode.value == PointerAppMode.APP_MOUSE && !isUhidMouseRoutingActive()) {
                injectionChannel.trySend(
                    GestureCommand.MouseEndGestureSummary(isCancel, activeGesturePerfSession)
                )
            }
        }

        engine.onRealtimeHoverHandlerDelay = { delayMs ->
            activeGesturePerfSession?.recordHandlerDelay(delayMs)
        }

        engine.onMouseLeftClick = { targetX, targetY ->
            when {
                isUhidMouseRoutingActive() -> {
                    injectionChannel.trySend(GestureCommand.UhidMouseClick(MotionEvent.BUTTON_PRIMARY))
                }
                PointerModeController.appMode.value == PointerAppMode.APP_MOUSE -> {
                    injectionChannel.trySend(
                        GestureCommand.MouseClick(targetX, targetY, MotionEvent.BUTTON_PRIMARY)
                    )
                }
                else -> {
                    Logger.log("Mouse", "Klik kiri diabaikan: Mouse Sistem dipilih tetapi UHID belum siap.")
                }
            }
        }

        engine.onMouseRightClick = { targetX, targetY ->
            when {
                isUhidMouseRoutingActive() -> {
                    injectionChannel.trySend(GestureCommand.UhidMouseClick(MotionEvent.BUTTON_SECONDARY))
                }
                PointerModeController.appMode.value == PointerAppMode.APP_MOUSE -> {
                    injectionChannel.trySend(
                        GestureCommand.MouseClick(targetX, targetY, MotionEvent.BUTTON_SECONDARY)
                    )
                }
                else -> {
                    Logger.log("Mouse", "Klik kanan diabaikan: Mouse Sistem dipilih tetapi UHID belum siap.")
                }
            }
        }

        engine.onMouseDragStarted = { targetX, targetY, button ->
            when {
                isUhidMouseRoutingActive() -> {
                    isMouseButtonHeldInQueue = true
                    if (ControllerStateController.isRawTouchMouseActive.value ||
                        ControllerStateController.isTouchLockGrabActive.value
                    ) {
                        uhidDragAwaitingRawFingerUp = true
                    }
                    injectionChannel.trySend(GestureCommand.UhidMouseDragStart(button))
                }
                PointerModeController.appMode.value == PointerAppMode.APP_MOUSE -> {
                    isMouseButtonHeldInQueue = true
                    cursorView?.setHolding(true)
                    injectionChannel.trySend(GestureCommand.MouseDragStart(targetX, targetY, button))
                }
                else -> {
                    Logger.log("Mouse", "Drag diabaikan: Mouse Sistem dipilih tetapi UHID belum siap.")
                }
            }
        }

        engine.onMouseDragMoved = { targetX, targetY, button ->
            if (PointerModeController.appMode.value == PointerAppMode.APP_MOUSE && !isUhidMouseRoutingActive()) {
                injectionChannel.trySend(GestureCommand.MouseDragMove(targetX, targetY, button))
            }
        }

        engine.onMouseDragEnded = { targetX, targetY, totalDx, totalDy, button, isCancel ->
            cursorView?.setHolding(false)
            when {
                isUhidMouseRoutingActive() -> {
                    if (!(isCancel && uhidDragAwaitingRawFingerUp)) {
                        injectionChannel.trySend(
                            GestureCommand.UhidMouseDragEnd(
                                button = button,
                                totalDx = totalDx,
                                totalDy = totalDy,
                                isCancel = isCancel
                            )
                        )
                    }
                }
                PointerModeController.appMode.value == PointerAppMode.APP_MOUSE -> {
                    injectionChannel.trySend(
                        GestureCommand.MouseDragEnd(
                            x = targetX,
                            y = targetY,
                            totalDx = totalDx,
                            totalDy = totalDy,
                            button = button,
                            isCancel = isCancel
                        )
                    )
                }
            }
        }

        engine.onMouseScroll = { targetX, targetY, vScroll ->
            when {
                isUhidMouseRoutingActive() -> {
                    ControllerService.sendUhidMouseWheel(vScroll)
                }
                PointerModeController.appMode.value == PointerAppMode.APP_MOUSE -> {
                    injectionChannel.trySend(GestureCommand.MouseScroll(targetX, targetY, vScroll))
                }
            }
        }

        engine.onMouseNotTouchableRequired = { reason ->
            if (PointerModeController.appMode.value == PointerAppMode.APP_MOUSE && !isUhidMouseRoutingActive()) {
                handleMouseTouchZoneTouchable(touchable = false, reason = reason)
            }
        }

        engine.onTouchGestureFinished = {
            checkPendingActionsBetweenGestures()
        }
    }

    private suspend fun processInjectionQueue() {
        var activeHoldBackend: InputBackend? = null
        var holdDownDispatched = false
        var lastHoldX = 0f
        var lastHoldY = 0f
        var lastMoveInjectTimeMs = 0L
        var zoneDisabled = false

        // State mode MOUSE di coroutine antrean terserialkan
        var activeMouseButton = 0
        var activeUhidDragButton = 0
        var mouseDownTime = 0L
        var mouseDragStartX = 0f
        var mouseDragStartY = 0f
        var lastMouseDragX = 0f
        var lastMouseDragY = 0f
        var lastMouseMoveInjectTimeMs = 0L
        var hoverEventCount = 0
        var queueGestureHoverCount = 0
        var queueGestureHoverRealtimeOn = false
        var currentQueuePerfSession: GesturePerfSession? = null

        fun injectMouseButtonEvent(
            action: Int,
            x: Float,
            y: Float,
            buttonState: Int,
            actionButton: Int,
            downTime: Long,
            eventTime: Long,
            logInjector: Boolean = false
        ): InjectionResult {
            val event = EventInjector.createMouseButtonEvent(
                action = action,
                x = x,
                y = y,
                buttonState = buttonState,
                actionButton = actionButton,
                deviceId = 0,
                downTime = downTime,
                eventTime = eventTime
            )
            val injectStartNs = System.nanoTime()
            val result = try {
                EventInjector.injectEvent(event, logResult = logInjector)
            } finally {
                val injectDurationNs = System.nanoTime() - injectStartNs
                currentQueuePerfSession?.recordInject(injectDurationNs, Thread.currentThread().name)
            }
            event.recycle()
            val injectNow = SystemClock.uptimeMillis()
            val actionName = MotionEvent.actionToString(action)
            recordMouseInjection(actionName, injectNow)
            Logger.log(
                "Mouse",
                "Mouse: suntik $actionName (${x.toInt()}, ${y.toInt()}) -> Sukses=${result.success} | " +
                    "sejak DOWN=${formatSinceDownMs(injectNow)}"
            )
            return result
        }

        suspend fun finishHold(endCmd: GestureCommand.HoldEnd) {
            try {
                lastHoldX = endCmd.x
                lastHoldY = endCmd.y
                val holdBackend = activeHoldBackend
                val shouldSendUp = holdDownDispatched
                activeHoldBackend = null
                holdDownDispatched = false

                if (holdBackend != null && shouldSendUp) {
                    if (endCmd.isCancel) {
                        Logger.log("HOLD", "HOLD dibatalkan oleh zona sentuh [CANCEL]")
                    }
                    holdBackend.holdUp(lastHoldX, lastHoldY)
                } else {
                    Logger.log("HOLD", "HOLD selesai tanpa backend aktif")
                }

                if (zoneDisabled) {
                    delay(80L)
                }
            } finally {
                withContext(NonCancellable) {
                    BackendSelector.setHoldInProgress(false)
                    if (zoneDisabled) {
                        setZoneTouchable(true)
                        zoneDisabled = false
                    }
                    mainHandler.post {
                        isHoldActive = false
                        checkPendingActionsBetweenGestures()
                    }
                }
            }
        }

        suspend fun waitIfZoneRestoredOrHoleUpdated() {
            while (isZoneTouchable && !isServiceDestroyed) {
                val now = SystemClock.uptimeMillis()
                val readyAfterRestore = if (lastZoneRestoredTimeMs > 0L) {
                    lastZoneRestoredTimeMs + POST_RESTORE_INJECT_DELAY_MS
                } else {
                    0L
                }
                val holeTime = touchZoneView?.lastHoleUpdatedTimeMs ?: 0L
                val readyAfterHole = if (holeTime > 0L) {
                    holeTime + POST_RESTORE_INJECT_DELAY_MS
                } else {
                    0L
                }
                val targetTime = maxOf(readyAfterRestore, readyAfterHole)
                if (now < targetTime) {
                    delay(targetTime - now)
                } else {
                    break
                }
            }
        }

        suspend fun finishMouseDrag(endCmd: GestureCommand.MouseDragEnd?) {
            try {
                val btn = activeMouseButton
                if (btn != 0) {
                    val targetX = endCmd?.x ?: lastMouseDragX
                    val targetY = endCmd?.y ?: lastMouseDragY
                    val totalDx = endCmd?.totalDx ?: (targetX - mouseDragStartX)
                    val totalDy = endCmd?.totalDy ?: (targetY - mouseDragStartY)
                    val btnLabel = if (btn == MotionEvent.BUTTON_SECONDARY) "kanan" else "kiri"

                    if (endCmd?.isCancel == true) {
                        Logger.log("Mouse", "Mouse: drag $btnLabel dibatalkan [CANCEL]")
                    }

                    if (!isServiceDestroyed) {
                        waitIfZoneRestoredOrHoleUpdated()
                    }

                    withContext(NonCancellable) {
                        val upTime = SystemClock.uptimeMillis()
                        val resRelease = injectMouseButtonEvent(
                            action = MotionEvent.ACTION_BUTTON_RELEASE,
                            x = targetX,
                            y = targetY,
                            buttonState = 0,
                            actionButton = btn,
                            downTime = mouseDownTime,
                            eventTime = upTime
                        )
                        val resUp = injectMouseButtonEvent(
                            action = MotionEvent.ACTION_UP,
                            x = targetX,
                            y = targetY,
                            buttonState = 0,
                            actionButton = 0,
                            downTime = mouseDownTime,
                            eventTime = upTime + 1
                        )
                        Logger.log(
                            "Mouse",
                            "Mouse: drag $btnLabel selesai (${totalDx.toInt()},${totalDy.toInt()}) | " +
                                "${MotionEvent.actionToString(MotionEvent.ACTION_BUTTON_RELEASE)}=${resRelease.success}, " +
                                "${MotionEvent.actionToString(MotionEvent.ACTION_UP)}=${resUp.success}"
                        )
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    activeMouseButton = 0
                    mainHandler.post {
                        isMouseButtonHeldInQueue = false
                        checkPendingActionsBetweenGestures()
                    }
                }
            }
        }

        suspend fun finishUhidMouseDrag(
            button: Int,
            totalDx: Float,
            totalDy: Float,
            isCancel: Boolean
        ) {
            val btnLabel = if (button == MotionEvent.BUTTON_SECONDARY) "kanan" else "kiri"
            var releasedOk = false
            try {
                uhidDragWatcherJob?.cancel()
                uhidDragWatcherJob = null
                uhidDragAwaitingRawFingerUp = false
                uhidDragPendingStart = false
                if (button != 0) {
                    withContext(NonCancellable) {
                        releasedOk = ControllerService.setUhidTouchMouseButtonSync(button, false)
                        val shouldWaitLift = !isCancel &&
                            !isServiceDestroyed &&
                            zoneDisabledByUhidClickOrDrag &&
                            isUhidMouseRoutingActive() &&
                            ControllerStateController.isRawTouchMouseActive.value
                        if (shouldWaitLift) {
                            awaitRawFingersUpForUhidClickOrDrag()
                        }
                        Logger.log(
                            "Mouse",
                            "UHID Mouse: drag $btnLabel selesai (${totalDx.toInt()},${totalDy.toInt()})" +
                                "${if (isCancel) " [CANCEL]" else ""} -> Sukses=$releasedOk"
                        )
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    activeUhidDragButton = 0
                    activeUhidDragButtonInQueue = 0
                    uhidDragPendingStart = false
                    uhidDragAwaitingRawFingerUp = false
                    withContext(Dispatchers.Main) {
                        isMouseButtonHeldInQueue = false
                        checkPendingActionsBetweenGestures()
                        val shouldDelayRestore = zoneDisabledByUhidClickOrDrag &&
                            !isCancel &&
                            releasedOk &&
                            !isServiceDestroyed &&
                            isUhidMouseRoutingActive() &&
                            ControllerStateController.isRawTouchMouseActive.value
                        if (shouldDelayRestore) {
                            scheduleUhidFlagRestoreAfterDelay(
                                UHID_FLAG_POST_RELEASE_DELAY_MS,
                                "akhir drag $btnLabel"
                            )
                        } else if (zoneDisabledByUhidClickOrDrag) {
                            cancelUhidFlagRestoreAndRestoreNow("akhir drag $btnLabel")
                        }
                    }
                }
            }
        }

        try {
            var nextCmd: GestureCommand? = null
            while (true) {
                val cmd = nextCmd ?: injectionChannel.receiveCatching().getOrNull() ?: break
                nextCmd = null

                when (cmd) {
                    is GestureCommand.Tap -> {
                        if (activeHoldBackend != null) {
                            try {
                                if (holdDownDispatched) {
                                    activeHoldBackend?.holdUp(lastHoldX, lastHoldY)
                                }
                            } finally {
                                activeHoldBackend = null
                                holdDownDispatched = false
                                BackendSelector.setHoldInProgress(false)
                            }
                        }
                        if (zoneDisabled) {
                            withContext(NonCancellable) {
                                setZoneTouchable(true)
                                zoneDisabled = false
                            }
                        }

                        val backend = BackendSelector.activeBackend.value
                        if (backend == null) {
                            Logger.log("Pointer", "Tap diabaikan: tidak ada backend aktif")
                            continue
                        }

                        val useHole = touchZoneView?.isHoleModeActive == true
                        try {
                            if (!useHole) {
                                zoneDisabled = true
                                setZoneTouchable(false)
                                delay(60L)
                            }

                            backend.tap(cmd.x, cmd.y)

                            if (!useHole) {
                                delay(80L)
                            }
                        } finally {
                            withContext(NonCancellable) {
                                if (zoneDisabled) {
                                    setZoneTouchable(true)
                                    zoneDisabled = false
                                }
                            }
                        }
                    }

                    is GestureCommand.HoldStart -> {
                        if (activeHoldBackend != null) {
                            try {
                                if (holdDownDispatched) {
                                    activeHoldBackend?.holdUp(lastHoldX, lastHoldY)
                                }
                            } finally {
                                activeHoldBackend = null
                                holdDownDispatched = false
                                BackendSelector.setHoldInProgress(false)
                            }
                        }
                        if (zoneDisabled) {
                            withContext(NonCancellable) {
                                setZoneTouchable(true)
                                zoneDisabled = false
                            }
                        }

                        val backend = BackendSelector.activeBackend.value
                        if (backend == null) {
                            Logger.log("HOLD", "HOLD diabaikan: tidak ada backend aktif")
                            continue
                        }

                        BackendSelector.setHoldInProgress(true)
                        activeHoldBackend = backend
                        holdDownDispatched = false

                        val useHole = touchZoneView?.isHoleModeActive == true
                        if (!useHole) {
                            zoneDisabled = true
                            setZoneTouchable(false)
                            delay(60L)
                        }

                        lastHoldX = cmd.x
                        lastHoldY = cmd.y
                        holdDownDispatched = true
                        backend.holdDown(cmd.x, cmd.y)
                        lastMoveInjectTimeMs = SystemClock.uptimeMillis()
                    }

                    is GestureCommand.HoldMove -> {
                        val holdBackend = activeHoldBackend ?: continue
                        if (!holdDownDispatched) continue

                        var latestMove = cmd
                        var pendingEnd: GestureCommand.HoldEnd? = null

                        // Gabungkan MOVE yang menumpuk di channel
                        while (true) {
                            val queued = injectionChannel.tryReceive().getOrNull() ?: break
                            when (queued) {
                                is GestureCommand.HoldMove -> latestMove = queued
                                is GestureCommand.HoldEnd -> {
                                    pendingEnd = queued
                                    break
                                }
                                else -> {
                                    nextCmd = queued
                                    break
                                }
                            }
                        }

                        // Pertahankan batas 8 ms untuk ShizukuBackend agar perilaku identik
                        if (holdBackend is ShizukuBackend) {
                            val elapsed = SystemClock.uptimeMillis() - lastMoveInjectTimeMs
                            if (elapsed < 8L) {
                                delay(8L - elapsed)
                                while (pendingEnd == null && nextCmd == null) {
                                    val queued = injectionChannel.tryReceive().getOrNull() ?: break
                                    when (queued) {
                                        is GestureCommand.HoldMove -> latestMove = queued
                                        is GestureCommand.HoldEnd -> {
                                            pendingEnd = queued
                                            break
                                        }
                                        else -> {
                                            nextCmd = queued
                                            break
                                        }
                                    }
                                }
                            }
                        }

                        lastHoldX = latestMove.x
                        lastHoldY = latestMove.y
                        holdBackend.holdMove(lastHoldX, lastHoldY)
                        lastMoveInjectTimeMs = SystemClock.uptimeMillis()

                        if (pendingEnd != null) {
                            finishHold(pendingEnd)
                        }
                    }

                    is GestureCommand.HoldEnd -> {
                        finishHold(cmd)
                    }

                    // ==========================================
                    // Eksekusi Event Mode MOUSE (Shizuku)
                    // ==========================================

                    is GestureCommand.MouseBeginGesture -> {
                        queueGestureHoverCount = 0
                        queueGestureHoverRealtimeOn = cmd.hoverRealtimeOn
                        currentQueuePerfSession = cmd.perfSession
                    }

                    is GestureCommand.MouseHoverMove -> {
                        if (isUhidMouseRoutingActive()) {
                            continue
                        }
                        var latestHover: GestureCommand.MouseHoverMove = cmd
                        while (true) {
                            val queued = injectionChannel.tryReceive().getOrNull() ?: break
                            if (queued is GestureCommand.MouseHoverMove && queued.isRealtime == latestHover.isRealtime) {
                                latestHover = queued
                            } else {
                                nextCmd = queued
                                break
                            }
                        }

                        if (latestHover.isRealtime) {
                            val flagTime = gestureFlagSetTimeMs
                            if (flagTime > 0L) {
                                val readyAfterFlag = flagTime + PointerConfig.hoverAfterFlagDelayMs
                                val now = SystemClock.uptimeMillis()
                                if (now < readyAfterFlag && !isServiceDestroyed) {
                                    delay(readyAfterFlag - now)
                                }
                            }
                        } else {
                            while (!isServiceDestroyed) {
                                val now = SystemClock.uptimeMillis()
                                val holeTime = touchZoneView?.lastHoleUpdatedTimeMs ?: 0L
                                val readyAfterHole = if (holeTime > 0L) {
                                    holeTime + PointerConfig.holeSettleMs
                                } else {
                                    0L
                                }
                                val readyAfterRestore = if (isZoneTouchable && lastZoneRestoredTimeMs > 0L) {
                                    lastZoneRestoredTimeMs + POST_RESTORE_INJECT_DELAY_MS
                                } else {
                                    0L
                                }
                                val targetTime = maxOf(readyAfterHole, readyAfterRestore)
                                if (now < targetTime) {
                                    delay(targetTime - now)
                                    while (nextCmd == null) {
                                        val queued = injectionChannel.tryReceive().getOrNull() ?: break
                                        if (queued is GestureCommand.MouseHoverMove && queued.isRealtime == latestHover.isRealtime) {
                                            latestHover = queued
                                        } else {
                                            nextCmd = queued
                                            break
                                        }
                                    }
                                } else {
                                    break
                                }
                            }
                        }

                        val nextIsCancelSummary =
                            (nextCmd as? GestureCommand.MouseEndGestureSummary)?.isCancel == true
                        if (isServiceDestroyed ||
                            isUhidMouseRoutingActive() ||
                            activeMouseButton != 0 ||
                            engine.isHolding ||
                            nextCmd is GestureCommand.MouseDragStart ||
                            nextCmd is GestureCommand.MouseScroll ||
                            (latestHover.isRealtime && (nextCmd is GestureCommand.MouseRealtimeHoverEnd || nextIsCancelSummary))
                        ) {
                            continue
                        }

                        val event = EventInjector.createMouseHoverEvent(
                            action = MotionEvent.ACTION_HOVER_MOVE,
                            x = latestHover.x,
                            y = latestHover.y
                        )
                        val injectStartNs = System.nanoTime()
                        val res = try {
                            EventInjector.injectEvent(event, logResult = false)
                        } finally {
                            val injectDurationNs = System.nanoTime() - injectStartNs
                            currentQueuePerfSession?.recordInject(injectDurationNs, Thread.currentThread().name)
                        }
                        event.recycle()
                        val hoverNow = SystemClock.uptimeMillis()
                        val holeTimeAtInject = touchZoneView?.lastHoleUpdatedTimeMs ?: 0L
                        val sinceHoleMs = if (holeTimeAtInject > 0L) {
                            "${(hoverNow - holeTimeAtInject).coerceAtLeast(0L)} ms"
                        } else {
                            "belum"
                        }

                        hoverEventCount++
                        queueGestureHoverCount++
                        gestureLastRealtimeHoverTimeMs = hoverNow
                        recordMouseInjection(
                            "${MotionEvent.actionToString(MotionEvent.ACTION_HOVER_MOVE)} (${latestHover.reason})",
                            hoverNow
                        )
                        Logger.log(
                            "Mouse",
                            "Mouse: ${MotionEvent.actionToString(MotionEvent.ACTION_HOVER_MOVE)} #$hoverEventCount " +
                                "alasan=${latestHover.reason} (${latestHover.x.toInt()}, ${latestHover.y.toInt()}) -> Sukses=${res.success} | " +
                                "sejakLubang=$sinceHoleMs | sejak DOWN=${formatSinceDownMs(hoverNow)}"
                        )
                    }

                    is GestureCommand.MouseRealtimeHoverEnd -> {
                        val perfSession = currentQueuePerfSession
                        var releaseScheduledAtMs = 0L
                        try {
                            if (!isServiceDestroyed &&
                                !isUhidMouseRoutingActive() &&
                                activeMouseButton == 0 &&
                                !engine.isHolding
                            ) {
                                val flagTime = gestureFlagSetTimeMs
                                if (flagTime > 0L) {
                                    val readyAfterFlag = flagTime + PointerConfig.hoverAfterFlagDelayMs
                                    val now = SystemClock.uptimeMillis()
                                    if (now < readyAfterFlag) {
                                        delay(readyAfterFlag - now)
                                    }
                                }

                                val event = EventInjector.createMouseHoverEvent(
                                    action = MotionEvent.ACTION_HOVER_MOVE,
                                    x = cmd.x,
                                    y = cmd.y
                                )
                                val injectStartNs = System.nanoTime()
                                val res = try {
                                    EventInjector.injectEvent(event, logResult = false)
                                } finally {
                                    val injectDurationNs = System.nanoTime() - injectStartNs
                                    perfSession?.recordInject(injectDurationNs, Thread.currentThread().name)
                                }
                                event.recycle()
                                val hoverNow = SystemClock.uptimeMillis()
                                val holeTimeAtInject = touchZoneView?.lastHoleUpdatedTimeMs ?: 0L
                                val sinceHoleMs = if (holeTimeAtInject > 0L) {
                                    "${(hoverNow - holeTimeAtInject).coerceAtLeast(0L)} ms"
                                } else {
                                    "belum"
                                }

                                hoverEventCount++
                                queueGestureHoverCount++
                                gestureLastRealtimeHoverTimeMs = hoverNow
                                recordMouseInjection(
                                    "${MotionEvent.actionToString(MotionEvent.ACTION_HOVER_MOVE)} (hoverRealtimeUp)",
                                    hoverNow
                                )
                                Logger.log(
                                    "Mouse",
                                    "Mouse: ${MotionEvent.actionToString(MotionEvent.ACTION_HOVER_MOVE)} #$hoverEventCount " +
                                        "alasan=hoverRealtimeUp (${cmd.x.toInt()}, ${cmd.y.toInt()}) -> Sukses=${res.success} | " +
                                        "sejakLubang=$sinceHoleMs | sejak DOWN=${formatSinceDownMs(hoverNow)}"
                                )
                            }
                            if (!isServiceDestroyed && cmd.releaseDelayMs > 0L) {
                                releaseScheduledAtMs = SystemClock.uptimeMillis() + cmd.releaseDelayMs
                                delay(cmd.releaseDelayMs)
                            }
                        } finally {
                            withContext(NonCancellable + Dispatchers.Main) {
                                if (releaseScheduledAtMs > 0L) {
                                    perfSession?.recordHandlerDelay(
                                        (SystemClock.uptimeMillis() - releaseScheduledAtMs).coerceAtLeast(0L)
                                    )
                                }
                                pendingFlagReleasePerfSession = perfSession
                                handleMouseTouchZoneTouchable(
                                    touchable = true,
                                    reason = "akhir hover real-time"
                                )
                            }
                        }
                    }

                    is GestureCommand.MouseEndGestureSummary -> {
                        Logger.log(
                            "Mouse",
                            "Ringkasan geseran: hoverDisuntik=$queueGestureHoverCount | " +
                                "cancel=${if (cmd.isCancel) "ya" else "tidak"} | " +
                                "hoverRealtime=${if (queueGestureHoverRealtimeOn) "NYALA" else "MATI"}"
                        )
                        val summarySession = cmd.perfSession ?: currentQueuePerfSession
                        if (summarySession != null) {
                            Logger.log("Perf", summarySession.formatPerfSummary())
                        }
                    }

                    is GestureCommand.MouseClick -> {
                        if (isUhidMouseRoutingActive()) {
                            if (activeMouseButton != 0) {
                                finishMouseDrag(null)
                            }
                            continue
                        }
                        if (activeMouseButton != 0) {
                            finishMouseDrag(null)
                        }

                        waitIfZoneRestoredOrHoleUpdated()

                        val clickLabel = if (cmd.button == MotionEvent.BUTTON_SECONDARY) "klik kanan" else "klik kiri"
                        val clickDownTime = SystemClock.uptimeMillis()
                        var pressed = false
                        var resDown = InjectionResult(false, "Belum disuntik")
                        var resPress = InjectionResult(false, "Belum disuntik")
                        var resRelease = InjectionResult(false, "Belum disuntik")
                        var resUp = InjectionResult(false, "Belum disuntik")

                        try {
                            resDown = injectMouseButtonEvent(
                                action = MotionEvent.ACTION_DOWN,
                                x = cmd.x,
                                y = cmd.y,
                                buttonState = cmd.button,
                                actionButton = 0,
                                downTime = clickDownTime,
                                eventTime = clickDownTime
                            )
                            resPress = injectMouseButtonEvent(
                                action = MotionEvent.ACTION_BUTTON_PRESS,
                                x = cmd.x,
                                y = cmd.y,
                                buttonState = cmd.button,
                                actionButton = cmd.button,
                                downTime = clickDownTime,
                                eventTime = clickDownTime + 10
                            )
                            pressed = true
                            delay(50L)
                        } finally {
                            if (pressed) {
                                withContext(NonCancellable) {
                                    val upTime = SystemClock.uptimeMillis()
                                    resRelease = injectMouseButtonEvent(
                                        action = MotionEvent.ACTION_BUTTON_RELEASE,
                                        x = cmd.x,
                                        y = cmd.y,
                                        buttonState = 0,
                                        actionButton = cmd.button,
                                        downTime = clickDownTime,
                                        eventTime = upTime
                                    )
                                    resUp = injectMouseButtonEvent(
                                        action = MotionEvent.ACTION_UP,
                                        x = cmd.x,
                                        y = cmd.y,
                                        buttonState = 0,
                                        actionButton = 0,
                                        downTime = clickDownTime,
                                        eventTime = upTime + 1
                                    )
                                }
                            }
                        }

                        Logger.log(
                            "Mouse",
                            "Mouse: $clickLabel (${cmd.x.toInt()}, ${cmd.y.toInt()}) | " +
                                "${MotionEvent.actionToString(MotionEvent.ACTION_DOWN)}=${resDown.success}, " +
                                "${MotionEvent.actionToString(MotionEvent.ACTION_BUTTON_PRESS)}=${resPress.success}, " +
                                "${MotionEvent.actionToString(MotionEvent.ACTION_BUTTON_RELEASE)}=${resRelease.success}, " +
                                "${MotionEvent.actionToString(MotionEvent.ACTION_UP)}=${resUp.success}"
                        )
                    }

                    is GestureCommand.MouseDragStart -> {
                        if (isUhidMouseRoutingActive()) {
                            if (activeMouseButton != 0) {
                                finishMouseDrag(null)
                            }
                            continue
                        }
                        if (activeMouseButton != 0) {
                            finishMouseDrag(null)
                        }

                        waitIfZoneRestoredOrHoleUpdated()

                        val btnLabel = if (cmd.button == MotionEvent.BUTTON_SECONDARY) "kanan" else "kiri"
                        mouseDownTime = SystemClock.uptimeMillis()
                        mouseDragStartX = cmd.x
                        mouseDragStartY = cmd.y
                        lastMouseDragX = cmd.x
                        lastMouseDragY = cmd.y
                        activeMouseButton = cmd.button

                        val resDown = injectMouseButtonEvent(
                            action = MotionEvent.ACTION_DOWN,
                            x = cmd.x,
                            y = cmd.y,
                            buttonState = cmd.button,
                            actionButton = 0,
                            downTime = mouseDownTime,
                            eventTime = mouseDownTime
                        )
                        val resPress = injectMouseButtonEvent(
                            action = MotionEvent.ACTION_BUTTON_PRESS,
                            x = cmd.x,
                            y = cmd.y,
                            buttonState = cmd.button,
                            actionButton = cmd.button,
                            downTime = mouseDownTime,
                            eventTime = mouseDownTime + 10
                        )
                        lastMouseMoveInjectTimeMs = SystemClock.uptimeMillis()

                        Logger.log(
                            "Mouse",
                            "Mouse: drag $btnLabel mulai (${cmd.x.toInt()}, ${cmd.y.toInt()}) | " +
                                "${MotionEvent.actionToString(MotionEvent.ACTION_DOWN)}=${resDown.success}, " +
                                "${MotionEvent.actionToString(MotionEvent.ACTION_BUTTON_PRESS)}=${resPress.success}"
                        )
                    }

                    is GestureCommand.MouseDragMove -> {
                        if (isUhidMouseRoutingActive()) {
                            if (activeMouseButton != 0) {
                                finishMouseDrag(null)
                            }
                            continue
                        }
                        val btn = activeMouseButton
                        if (btn == 0) continue

                        var latestMove = cmd
                        var pendingEnd: GestureCommand.MouseDragEnd? = null

                        while (true) {
                            val queued = injectionChannel.tryReceive().getOrNull() ?: break
                            when (queued) {
                                is GestureCommand.MouseDragMove -> latestMove = queued
                                is GestureCommand.MouseDragEnd -> {
                                    pendingEnd = queued
                                    break
                                }
                                else -> {
                                    nextCmd = queued
                                    break
                                }
                            }
                        }

                        val elapsed = SystemClock.uptimeMillis() - lastMouseMoveInjectTimeMs
                        if (elapsed < 8L) {
                            delay(8L - elapsed)
                            while (pendingEnd == null && nextCmd == null) {
                                val queued = injectionChannel.tryReceive().getOrNull() ?: break
                                when (queued) {
                                    is GestureCommand.MouseDragMove -> latestMove = queued
                                    is GestureCommand.MouseDragEnd -> {
                                        pendingEnd = queued
                                        break
                                    }
                                    else -> {
                                        nextCmd = queued
                                        break
                                    }
                                }
                            }
                        }

                        waitIfZoneRestoredOrHoleUpdated()

                        lastMouseDragX = latestMove.x
                        lastMouseDragY = latestMove.y
                        val resMove = injectMouseButtonEvent(
                            action = MotionEvent.ACTION_MOVE,
                            x = lastMouseDragX,
                            y = lastMouseDragY,
                            buttonState = btn,
                            actionButton = 0,
                            downTime = mouseDownTime,
                            eventTime = SystemClock.uptimeMillis()
                        )
                        lastMouseMoveInjectTimeMs = SystemClock.uptimeMillis()

                        if (!resMove.success) {
                            Logger.log(
                                "Mouse",
                                "Mouse: ${MotionEvent.actionToString(MotionEvent.ACTION_MOVE)}=${resMove.success}"
                            )
                        }

                        if (pendingEnd != null) {
                            finishMouseDrag(pendingEnd)
                        }
                    }

                    is GestureCommand.MouseDragEnd -> {
                        if (activeUhidDragButton != 0) {
                            finishUhidMouseDrag(activeUhidDragButton, cmd.totalDx, cmd.totalDy, cmd.isCancel)
                        }
                        finishMouseDrag(cmd)
                    }

                    is GestureCommand.MouseScroll -> {
                        if (isUhidMouseRoutingActive()) {
                            continue
                        }
                        var totalVScroll = cmd.vScroll
                        var targetX = cmd.x
                        var targetY = cmd.y
                        while (true) {
                            val queued = injectionChannel.tryReceive().getOrNull() ?: break
                            if (queued is GestureCommand.MouseScroll) {
                                totalVScroll += queued.vScroll
                                targetX = queued.x
                                targetY = queued.y
                            } else {
                                nextCmd = queued
                                break
                            }
                        }

                        waitIfZoneRestoredOrHoleUpdated()

                        val scrollEvent = EventInjector.createMouseScrollEvent(
                            x = targetX,
                            y = targetY,
                            vScroll = totalVScroll
                        )
                        val res = EventInjector.injectEvent(scrollEvent, logResult = false)
                        scrollEvent.recycle()
                        val scrollNow = SystemClock.uptimeMillis()
                        recordMouseInjection(MotionEvent.actionToString(MotionEvent.ACTION_SCROLL), scrollNow)

                        Logger.log(
                            "Mouse",
                            "Mouse: scroll nilai=${"%.2f".format(totalVScroll)} (${targetX.toInt()}, ${targetY.toInt()}) | " +
                                "${MotionEvent.actionToString(MotionEvent.ACTION_SCROLL)}=${res.success} | " +
                                "sejak DOWN=${formatSinceDownMs(scrollNow)}"
                        )
                    }

                    is GestureCommand.UhidMouseClick -> {
                        if (activeMouseButton != 0) {
                            finishMouseDrag(null)
                        }
                        if (activeUhidDragButton != 0) {
                            finishUhidMouseDrag(activeUhidDragButton, 0f, 0f, false)
                        }
                        val clickLabel = if (cmd.button == MotionEvent.BUTTON_SECONDARY) "klik kanan" else "klik kiri"
                        uhidClickInProgress = true
                        val touchLockedDirect = ControllerStateController.isTouchLockGrabActive.value
                        var tempDisabledZone = false
                        var pressedUhid = false
                        try {
                            if (touchLockedDirect) {
                                if (!isServiceDestroyed && isUhidMouseRoutingActive()) {
                                    pressedUhid = ControllerService.setUhidTouchMouseButtonSync(cmd.button, true)
                                    if (pressedUhid) {
                                        delay(UHID_TAP_PRESS_HOLD_MS)
                                    }
                                }
                            } else {
                                tempDisabledZone = enableZoneNotTouchableAndWaitOnIo(
                                    clickLabel,
                                    UHID_TAP_PRE_CLICK_DELAY_MS
                                )
                                if (tempDisabledZone && !isServiceDestroyed && isUhidMouseRoutingActive()) {
                                    pressedUhid = ControllerService.setUhidTouchMouseButtonSync(cmd.button, true)
                                    if (pressedUhid) {
                                        delay(UHID_TAP_PRESS_HOLD_MS)
                                    }
                                }
                            }
                        } finally {
                            withContext(NonCancellable) {
                                var releasedOk = true
                                if (pressedUhid) {
                                    releasedOk = ControllerService.setUhidTouchMouseButtonSync(cmd.button, false)
                                }
                                val remainingClicks = uhidPendingClickCount.updateAndGet { (it - 1).coerceAtLeast(0) }
                                uhidClickInProgress = false

                                if (!touchLockedDirect) {
                                    val keepForFallback = !isServiceDestroyed &&
                                        isUhidMouseRoutingActive() &&
                                        pressedUhid &&
                                        releasedOk &&
                                        remainingClicks == 0 &&
                                        !ControllerStateController.isRawTouchMouseActive.value
                                    if (keepForFallback) {
                                        delay(UHID_FLAG_POST_RELEASE_DELAY_MS)
                                    }

                                    withContext(Dispatchers.Main) {
                                        val canScheduleDelayedRestore = !isServiceDestroyed &&
                                            isUhidMouseRoutingActive() &&
                                            ControllerStateController.isRawTouchMouseActive.value &&
                                            pressedUhid &&
                                            releasedOk
                                        if (canScheduleDelayedRestore) {
                                            if (remainingClicks == 0 &&
                                                !uhidDragPendingStart &&
                                                activeUhidDragButtonInQueue == 0 &&
                                                !uhidSwipeActive
                                            ) {
                                                scheduleUhidFlagRestoreAfterDelay(
                                                    UHID_FLAG_POST_RELEASE_DELAY_MS,
                                                    "akhir $clickLabel"
                                                )
                                            }
                                        } else if (remainingClicks == 0 &&
                                            (tempDisabledZone || zoneDisabledByUhidClickOrDrag)
                                        ) {
                                            cancelUhidFlagRestoreAndRestoreNow("akhir $clickLabel")
                                        }
                                    }
                                }
                            }
                        }
                        if (!touchLockedDirect) {
                            Logger.log("Mouse", "UHID Mouse: $clickLabel -> Sukses=$pressedUhid")
                        }
                    }

                    is GestureCommand.UhidMouseDragStart -> {
                        if (activeMouseButton != 0) {
                            finishMouseDrag(null)
                        }
                        if (activeUhidDragButton != 0) {
                            finishUhidMouseDrag(activeUhidDragButton, 0f, 0f, false)
                        }
                        val btnLabel = if (cmd.button == MotionEvent.BUTTON_SECONDARY) "kanan" else "kiri"
                        val touchLockedDirect = ControllerStateController.isTouchLockGrabActive.value &&
                            isUhidMouseRoutingActive()
                        val useGeteventDrag = ControllerStateController.isRawTouchMouseActive.value &&
                            isUhidMouseRoutingActive()

                        if (touchLockedDirect) {
                            uhidDragAwaitingRawFingerUp = true
                            var pressedOk = false
                            try {
                                if (!isServiceDestroyed &&
                                    isUhidMouseRoutingActive() &&
                                    ControllerStateController.hasRawTouchFingerDown.value
                                ) {
                                    pressedOk = ControllerService.setUhidTouchMouseButtonSync(cmd.button, true)
                                    if (pressedOk) {
                                        activeUhidDragButton = cmd.button
                                        activeUhidDragButtonInQueue = cmd.button
                                        startUhidDragRawLiftWatcher(cmd.button)
                                    }
                                }
                            } finally {
                                uhidDragPendingStart = false
                                if (!pressedOk) {
                                    withContext(NonCancellable) {
                                        uhidDragAwaitingRawFingerUp = false
                                        activeUhidDragButton = 0
                                        activeUhidDragButtonInQueue = 0
                                        withContext(Dispatchers.Main) {
                                            isMouseButtonHeldInQueue = false
                                            checkPendingActionsBetweenGestures()
                                        }
                                    }
                                }
                            }
                            continue
                        }

                        if (!useGeteventDrag) {
                            uhidDragPendingStart = false
                            uhidDragAwaitingRawFingerUp = false
                            if (!isServiceDestroyed && isUhidMouseRoutingActive()) {
                                activeUhidDragButton = cmd.button
                                activeUhidDragButtonInQueue = cmd.button
                                val ok = ControllerService.setUhidTouchMouseButtonSync(cmd.button, true)
                                if (!ok) {
                                    activeUhidDragButton = 0
                                    activeUhidDragButtonInQueue = 0
                                    mainHandler.post {
                                        isMouseButtonHeldInQueue = false
                                        checkPendingActionsBetweenGestures()
                                    }
                                }
                                Logger.log("Mouse", "UHID Mouse: drag $btnLabel mulai -> Sukses=$ok")
                            } else {
                                mainHandler.post {
                                    isMouseButtonHeldInQueue = false
                                    checkPendingActionsBetweenGestures()
                                }
                            }
                            continue
                        }

                        uhidDragAwaitingRawFingerUp = true
                        var tempDisabledZone = false
                        var pressedOk = false
                        try {
                            tempDisabledZone = enableZoneNotTouchableAndWaitOnIo(
                                "mulai drag $btnLabel",
                                UHID_DRAG_PRE_CLICK_DELAY_MS
                            )
                            if (tempDisabledZone &&
                                !isServiceDestroyed &&
                                isUhidMouseRoutingActive() &&
                                ControllerStateController.isRawTouchMouseActive.value &&
                                ControllerStateController.hasRawTouchFingerDown.value
                            ) {
                                pressedOk = ControllerService.setUhidTouchMouseButtonSync(cmd.button, true)
                                if (pressedOk) {
                                    activeUhidDragButton = cmd.button
                                    activeUhidDragButtonInQueue = cmd.button
                                    startUhidDragRawLiftWatcher(cmd.button)
                                }
                            }
                        } finally {
                            uhidDragPendingStart = false
                            if (!pressedOk) {
                                withContext(NonCancellable) {
                                    uhidDragAwaitingRawFingerUp = false
                                    activeUhidDragButton = 0
                                    activeUhidDragButtonInQueue = 0
                                    withContext(Dispatchers.Main) {
                                        isMouseButtonHeldInQueue = false
                                        checkPendingActionsBetweenGestures()
                                        if (tempDisabledZone || zoneDisabledByUhidClickOrDrag) {
                                            cancelUhidFlagRestoreAndRestoreNow("drag $btnLabel batal/gagal")
                                        }
                                    }
                                }
                            }
                        }
                        Logger.log("Mouse", "UHID Mouse: drag $btnLabel mulai -> Sukses=$pressedOk")
                    }

                    is GestureCommand.UhidMouseDragEnd -> {
                        val btn = if (activeUhidDragButton != 0) activeUhidDragButton else cmd.button
                        finishUhidMouseDrag(btn, cmd.totalDx, cmd.totalDy, cmd.isCancel)
                    }

                    is GestureCommand.ShakeStopSync -> {
                        if (activeMouseButton != 0) {
                            finishMouseDrag(null)
                        }
                        if (activeUhidDragButton != 0) {
                            finishUhidMouseDrag(activeUhidDragButton, 0f, 0f, true)
                        }
                        cmd.ack.complete(Unit)
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                cursorView?.post {
                    cursorView?.setHolding(false)
                }
                val holdBackend = activeHoldBackend
                if (holdBackend != null && holdDownDispatched) {
                    holdBackend.holdUp(lastHoldX, lastHoldY)
                }
                activeHoldBackend = null
                holdDownDispatched = false
                BackendSelector.setHoldInProgress(false)
                if (zoneDisabled) {
                    setZoneTouchable(true)
                    zoneDisabled = false
                }
                withContext(Dispatchers.Main) {
                    restoreZoneTouchableOnCleanup(logIfMouseWasDisabled = true)
                }

                // Selalu lepaskan tombol mouse yang tertekan saat coroutine/service berhenti
                if (activeMouseButton != 0) {
                    finishMouseDrag(null)
                }
                if (activeUhidDragButton != 0) {
                    finishUhidMouseDrag(activeUhidDragButton, 0f, 0f, true)
                }
                ControllerService.setUhidTouchMouseButton(MotionEvent.BUTTON_PRIMARY, false)
                ControllerService.setUhidTouchMouseButton(MotionEvent.BUTTON_SECONDARY, false)
                uhidClickInProgress = false
                uhidPendingClickCount.set(0)
                uhidDragPendingStart = false
                activeUhidDragButtonInQueue = 0
                uhidDragAwaitingRawFingerUp = false
                uhidSwipeActive = false
                withContext(Dispatchers.Main) {
                    cancelUhidFlagRestoreAndRestoreNow("antrean berhenti")
                }
            }
        }
    }

    private fun applyZoneTouchableOnMain(
        touchable: Boolean,
        logTag: String = "Pointer",
        logMessage: String? = null
    ) {
        val view = touchZoneView ?: return
        val lp = touchZoneLayoutParams ?: return
        val wm = touchZoneWindowManager ?: windowManager ?: return

        if (!touchable) {
            mainHandler.removeCallbacks(zoneTouchableTimeoutRunnable)
            mainHandler.postDelayed(zoneTouchableTimeoutRunnable, ZONE_NOT_TOUCHABLE_TIMEOUT_MS)
        } else {
            mainHandler.removeCallbacks(zoneTouchableTimeoutRunnable)
        }

        val currentlyTouchable = isZoneTouchable &&
            ((lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) == 0)
        if (currentlyTouchable == touchable) {
            if (touchable) {
                pendingFlagReleasePerfSession = null
            }
            return
        }

        if (touchable) {
            lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }

        try {
            timedUpdateViewLayout(wm, view, lp, "zona", "applyZoneTouchableOnMain(touchable=$touchable)")
            isZoneTouchable = touchable
            if (touchable) {
                val restoredAtMs = SystemClock.uptimeMillis()
                lastZoneRestoredTimeMs = restoredAtMs
                val session = pendingFlagReleasePerfSession ?: activeGesturePerfSession
                if (session != null && session.actionUpTimeMs > 0L && session.flagReleaseMs < 0L) {
                    session.flagReleaseMs = (restoredAtMs - session.actionUpTimeMs).coerceAtLeast(0L)
                }
                pendingFlagReleasePerfSession = null
            }
            if (logMessage != null) {
                Logger.log(logTag, logMessage)
            }
        } catch (t: Throwable) {
            if (touchable) {
                pendingFlagReleasePerfSession = null
            }
            Logger.log(logTag, "Gagal mengubah status sentuh zona: ${t.message}")
        }
    }

    private fun handleMouseTouchZoneTouchable(touchable: Boolean, reason: String = "") {
        if (!touchable) {
            if (PointerModeController.appMode.value != PointerAppMode.APP_MOUSE) return
            if (!zoneDisabledByMouseTouch) {
                zoneDisabledByMouseTouch = true
                applyZoneTouchableOnMain(
                    touchable = false,
                    logTag = "Mouse",
                    logMessage = if (reason.isNotEmpty()) {
                        "Mouse: flag NOT_TOUCHABLE aktif ($reason) | sejak DOWN=${formatSinceDownMs()}"
                    } else {
                        "Mouse: flag NOT_TOUCHABLE aktif | sejak DOWN=${formatSinceDownMs()}"
                    }
                )
                if (!isZoneTouchable) {
                    gestureFlagSetTimeMs = SystemClock.uptimeMillis()
                }
            }
        } else {
            if (zoneDisabledByMouseTouch) {
                zoneDisabledByMouseTouch = false
                if (!zoneDisabledByNoHole && !zoneDisabledByUhidClickOrDrag) {
                    applyZoneTouchableOnMain(
                        touchable = true,
                        logTag = "Mouse",
                        logMessage = if (reason.isNotEmpty()) {
                            "Mouse: flag NOT_TOUCHABLE dihapus ($reason) | sejak DOWN=${formatSinceDownMs()}"
                        } else {
                            "Mouse: flag NOT_TOUCHABLE dihapus | sejak DOWN=${formatSinceDownMs()}"
                        }
                    )
                }
            }
        }
    }

    private suspend fun awaitTouchZoneLayoutCommitOnMain(): Boolean {
        val view = touchZoneView ?: return false
        if (isServiceDestroyed) return false
        if (!view.isAttachedToWindow) {
            delay(24L)
            return !isServiceDestroyed && touchZoneView === view
        }
        val committed = withTimeoutOrNull(120L) {
            suspendCancellableCoroutine<Boolean> { cont ->
                val frameCallback = Choreographer.FrameCallback {
                    if (isServiceDestroyed || touchZoneView !== view) {
                        if (cont.isActive) cont.resume(false)
                    } else {
                        mainHandler.post {
                            if (cont.isActive) cont.resume(!isServiceDestroyed && touchZoneView === view)
                        }
                    }
                }
                Choreographer.getInstance().postFrameCallback(frameCallback)
                cont.invokeOnCancellation {
                    Choreographer.getInstance().removeFrameCallback(frameCallback)
                }
            }
        }
        return committed == true && !isServiceDestroyed && touchZoneView === view
    }

    private suspend fun enableZoneNotTouchableAndWaitOnIo(
        reason: String,
        targetDelayMs: Long = UHID_TAP_PRE_CLICK_DELAY_MS
    ): Boolean {
        val flagAppliedAtMs = withContext(Dispatchers.Main) {
            if (isServiceDestroyed) return@withContext null
            val lp = touchZoneLayoutParams ?: return@withContext null
            if (touchZoneView == null) return@withContext null

            uhidFlagRestoreJob?.cancel()
            uhidFlagRestoreJob = null
            zoneDisabledByUhidClickOrDrag = true
            val appliedAtMs = SystemClock.uptimeMillis()
            applyZoneTouchableOnMain(
                touchable = false,
                logTag = "Mouse",
                logMessage = "Mouse UHID: flag NOT_TOUCHABLE aktif ($reason)"
            )
            val flagSet = !isZoneTouchable &&
                ((lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0)
            if (!flagSet) {
                zoneDisabledByUhidClickOrDrag = false
                return@withContext null
            }
            if (!awaitTouchZoneLayoutCommitOnMain()) {
                return@withContext null
            }
            appliedAtMs
        }
        if (flagAppliedAtMs == null || isServiceDestroyed) {
            withContext(NonCancellable + Dispatchers.Main) {
                cancelUhidFlagRestoreAndRestoreNow("batal menerapkan flag ($reason)")
            }
            return false
        }
        val elapsedMs = (SystemClock.uptimeMillis() - flagAppliedAtMs).coerceAtLeast(0L)
        val remainingDelayMs = (targetDelayMs - elapsedMs).coerceAtLeast(0L)
        if (remainingDelayMs > 0L) {
            delay(remainingDelayMs)
        }
        return !isServiceDestroyed
    }

    private fun restoreUhidClickOrDragZoneTouchable(reason: String) {
        val wasDisabled = zoneDisabledByUhidClickOrDrag
        zoneDisabledByUhidClickOrDrag = false
        if (wasDisabled && !zoneDisabledByMouseTouch && !zoneDisabledByNoHole && !isZoneTouchable) {
            applyZoneTouchableOnMain(
                touchable = true,
                logTag = "Mouse",
                logMessage = "Mouse UHID: flag NOT_TOUCHABLE dihapus ($reason)"
            )
        }
    }

    private fun cancelUhidFlagRestoreAndRestoreNow(reason: String) {
        uhidFlagRestoreJob?.cancel()
        uhidFlagRestoreJob = null
        restoreUhidClickOrDragZoneTouchable(reason)
    }

    private fun scheduleUhidFlagRestoreAfterDelay(delayMs: Long, reason: String) {
        uhidFlagRestoreJob?.cancel()
        uhidFlagRestoreJob = null

        if (isServiceDestroyed || !isUhidMouseRoutingActive() || !ControllerStateController.isRawTouchMouseActive.value) {
            restoreUhidClickOrDragZoneTouchable("controller/UHID nonaktif ($reason)")
            return
        }
        if (uhidSwipeActive ||
            uhidClickInProgress ||
            uhidPendingClickCount.get() > 0 ||
            uhidDragPendingStart ||
            activeUhidDragButtonInQueue != 0
        ) {
            return
        }
        if (!zoneDisabledByUhidClickOrDrag) {
            return
        }

        val targetDelay = delayMs.coerceIn(0L, UHID_FLAG_POST_RELEASE_DELAY_MS)
        lateinit var launchedJob: Job
        launchedJob = serviceScope.launch(start = CoroutineStart.LAZY) {
            try {
                val interrupted = if (targetDelay > 0L) {
                    withTimeoutOrNull(targetDelay) {
                        merge(
                            ControllerStateController.isRawTouchMouseActive,
                            ControllerStateController.isUhidMouseActive,
                            PointerModeController.appMode
                        ).first {
                            isServiceDestroyed ||
                                uhidSwipeActive ||
                                uhidClickInProgress ||
                                uhidPendingClickCount.get() > 0 ||
                                uhidDragPendingStart ||
                                activeUhidDragButtonInQueue != 0 ||
                                !isUhidMouseRoutingActive() ||
                                !ControllerStateController.isRawTouchMouseActive.value
                        }
                        true
                    } ?: false
                } else {
                    false
                }

                if (isServiceDestroyed) {
                    restoreUhidClickOrDragZoneTouchable("layanan berhenti ($reason)")
                    return@launch
                }
                if (!isUhidMouseRoutingActive() || !ControllerStateController.isRawTouchMouseActive.value) {
                    restoreUhidClickOrDragZoneTouchable("controller/UHID nonaktif ($reason)")
                    return@launch
                }
                if (interrupted ||
                    uhidSwipeActive ||
                    uhidClickInProgress ||
                    uhidPendingClickCount.get() > 0 ||
                    uhidDragPendingStart ||
                    activeUhidDragButtonInQueue != 0
                ) {
                    return@launch
                }
                restoreUhidClickOrDragZoneTouchable(reason)
            } finally {
                if (uhidFlagRestoreJob === launchedJob) {
                    uhidFlagRestoreJob = null
                }
            }
        }
        uhidFlagRestoreJob = launchedJob
        launchedJob.start()
    }

    private fun shouldStopWaitingForRawFingerUp(): Boolean {
        val rawStreamOn = ControllerStateController.isRawTouchMouseActive.value ||
            ControllerStateController.isTouchLockGrabActive.value
        return isServiceDestroyed ||
            !ControllerStateController.hasRawTouchFingerDown.value ||
            !rawStreamOn ||
            !ControllerStateController.isUhidMouseActive.value ||
            PointerModeController.appMode.value != PointerAppMode.SYSTEM_MOUSE
    }

    private suspend fun awaitRawFingersUpForUhidClickOrDrag() {
        while (!shouldStopWaitingForRawFingerUp()) {
            withTimeoutOrNull(250L) {
                merge(
                    ControllerStateController.hasRawTouchFingerDown,
                    ControllerStateController.isRawTouchMouseActive,
                    ControllerStateController.isTouchLockGrabActive,
                    ControllerStateController.isUhidMouseActive,
                    PointerModeController.appMode
                ).first {
                    shouldStopWaitingForRawFingerUp()
                }
            }
        }
    }

    private fun startUhidDragRawLiftWatcher(button: Int) {
        uhidDragWatcherJob?.cancel()
        uhidDragWatcherJob = serviceScope.launch(Dispatchers.IO) {
            awaitRawFingersUpForUhidClickOrDrag()
            if (uhidDragAwaitingRawFingerUp) {
                val rawStreamOn = ControllerStateController.isRawTouchMouseActive.value ||
                    ControllerStateController.isTouchLockGrabActive.value
                val normalLift = !ControllerStateController.hasRawTouchFingerDown.value &&
                    !isServiceDestroyed &&
                    isUhidMouseRoutingActive() &&
                    rawStreamOn
                injectionChannel.trySend(
                    GestureCommand.UhidMouseDragEnd(
                        button = button,
                        totalDx = 0f,
                        totalDy = 0f,
                        isCancel = !normalLift
                    )
                )
            }
        }
    }

    private fun restoreZoneTouchableOnCleanup(logIfMouseWasDisabled: Boolean) {
        uhidFlagRestoreJob?.cancel()
        uhidFlagRestoreJob = null
        uhidSwipeActive = false
        val wasMouseDisabled = zoneDisabledByMouseTouch || zoneDisabledByUhidClickOrDrag
        zoneDisabledByNoHole = false
        zoneDisabledByMouseTouch = false
        zoneDisabledByUhidClickOrDrag = false
        if (!isZoneTouchable) {
            applyZoneTouchableOnMain(
                touchable = true,
                logTag = if (wasMouseDisabled && logIfMouseWasDisabled) "Mouse" else "Pointer",
                logMessage = when {
                    wasMouseDisabled && logIfMouseWasDisabled ->
                        "Mouse: flag NOT_TOUCHABLE dihapus | sejak DOWN=${formatSinceDownMs()}"
                    !wasMouseDisabled -> "Zona sentuh aktif kembali"
                    else -> null
                }
            )
        } else {
            mainHandler.removeCallbacks(zoneTouchableTimeoutRunnable)
        }
    }

    private suspend fun setZoneTouchable(touchable: Boolean) {
        withContext(Dispatchers.Main) {
            zoneDisabledByNoHole = !touchable
            if (!touchable) {
                applyZoneTouchableOnMain(
                    touchable = false,
                    logTag = "Pointer",
                    logMessage = "Zona sentuh dinonaktifkan sementara untuk suntikan"
                )
            } else if (!zoneDisabledByMouseTouch && !zoneDisabledByUhidClickOrDrag) {
                applyZoneTouchableOnMain(
                    touchable = true,
                    logTag = "Pointer",
                    logMessage = "Zona sentuh aktif kembali"
                )
            }
        }
    }

    // ==========================================
    // Keyboard Height Observation
    // ==========================================

    private fun computeKeyboardZonePlan(): KeyboardZonePlan {
        val snapshot = KeyboardDetector.getSnapshot()
        val kbBounds = snapshot.bounds
        val kbHeight = kbBounds.height()
        val isActive = snapshot.visible &&
            !kbBounds.isEmpty &&
            kbHeight >= PointerConfig.keyboardMinHeightPx

        if (!isActive) {
            return KeyboardZonePlan(
                kind = KeyboardDisplayKind.NONE,
                rawKbHeightPx = 0,
                zoneWidth = screenWidth,
                zoneHeight = screenHeight,
                loggedBounds = Rect(),
                floatingHoleBounds = null
            )
        }

        val isDocked = kbBounds.bottom >= (screenHeight - PointerConfig.keyboardDockedBottomTolerancePx) &&
            kbBounds.width() >= (screenWidth * 0.9f)

        return if (isDocked) {
            KeyboardZonePlan(
                kind = KeyboardDisplayKind.DOCKED,
                rawKbHeightPx = kbHeight,
                zoneWidth = screenWidth,
                zoneHeight = (screenHeight - kbHeight).coerceAtLeast(1),
                loggedBounds = Rect(kbBounds),
                floatingHoleBounds = null
            )
        } else {
            val pad = PointerConfig.keyboardHolePaddingPx
            val paddedHole = Rect(
                (kbBounds.left - pad).coerceIn(0, screenWidth),
                (kbBounds.top - pad).coerceIn(0, screenHeight),
                (kbBounds.right + pad).coerceIn(0, screenWidth),
                (kbBounds.bottom + pad).coerceIn(0, screenHeight)
            )
            KeyboardZonePlan(
                kind = KeyboardDisplayKind.FLOATING,
                rawKbHeightPx = kbHeight,
                zoneWidth = screenWidth,
                zoneHeight = screenHeight,
                loggedBounds = paddedHole,
                floatingHoleBounds = paddedHole
            )
        }
    }

    private fun rotationDegreesString(): String = when (lastRotation) {
        Surface.ROTATION_0 -> "0°"
        Surface.ROTATION_90 -> "90°"
        Surface.ROTATION_180 -> "180°"
        Surface.ROTATION_270 -> "270°"
        else -> "$lastRotation"
    }

    private fun syncTouchZoneKeyboardLayout(
        fromRotationOrDisplay: Boolean = false,
        callerName: String = "syncTouchZoneKeyboardLayout"
    ) {
        val view = touchZoneView ?: return
        val lp = touchZoneLayoutParams ?: return

        val plan = computeKeyboardZonePlan()
        val kindChanged = plan.kind != appliedZoneKeyboardKind
        val boundsChanged = plan.loggedBounds != appliedZoneKeyboardHoleBounds
        val dockedHeightChanged = (plan.kind == KeyboardDisplayKind.DOCKED) &&
            (plan.rawKbHeightPx != appliedZoneKeyboardHeightPx)
        val dimensionsChanged = (lp.width != plan.zoneWidth) || (lp.height != plan.zoneHeight)

        if (!kindChanged && !boundsChanged && !dockedHeightChanged && !dimensionsChanged) {
            pendingZoneKeyboardResize = false
            return
        }

        if (!fromRotationOrDisplay && isTouchActiveInZone) {
            if (!pendingZoneKeyboardResize) {
                pendingZoneKeyboardResize = true
                Logger.log("TouchZone", "Perubahan zona ditunda sampai jari diangkat")
            }
            return
        }

        pendingZoneKeyboardResize = false
        try {
            if (dimensionsChanged) {
                lp.width = plan.zoneWidth
                lp.height = plan.zoneHeight
                (touchZoneWindowManager ?: windowManager)?.let { wm ->
                    timedUpdateViewLayout(
                        wm,
                        view,
                        lp,
                        "zona",
                        if (fromRotationOrDisplay) {
                            "updateWindowLayouts(kb=${plan.rawKbHeightPx}px)"
                        } else {
                            "observeKeyboardHeight(kb=${plan.rawKbHeightPx}px)"
                        }
                    )
                }
            }

            view.updateKeyboardHole(plan.floatingHoleBounds)

            val prevKind = appliedZoneKeyboardKind
            val prevBounds = Rect(appliedZoneKeyboardHoleBounds)
            val prevKbHeight = appliedZoneKeyboardHeightPx
            appliedZoneKeyboardKind = plan.kind
            appliedZoneKeyboardHeightPx = if (plan.kind == KeyboardDisplayKind.DOCKED) plan.rawKbHeightPx else 0
            appliedZoneKeyboardHoleBounds.set(plan.loggedBounds)

            when {
                plan.kind == KeyboardDisplayKind.NONE -> {
                    if (prevKind != KeyboardDisplayKind.NONE) {
                        Logger.log("TouchZone", "Lubang keyboard DIHAPUS")
                    }
                }
                prevKind != plan.kind -> {
                    val b = plan.loggedBounds
                    val kindStr = if (plan.kind == KeyboardDisplayKind.DOCKED) "menempel" else "melayang"
                    Logger.log(
                        "TouchZone",
                        "Lubang keyboard AKTIF | batas=${b.left},${b.top},${b.right},${b.bottom} | jenis=$kindStr"
                    )
                }
                plan.loggedBounds != prevBounds -> {
                    val b = plan.loggedBounds
                    Logger.log(
                        "TouchZone",
                        "Lubang keyboard DIPERBARUI | batas=${b.left},${b.top},${b.right},${b.bottom}"
                    )
                }
            }

            if (dimensionsChanged) {
                val kbBounds = KeyboardDetector.getSnapshot().bounds
                val zoneLeft = lp.x
                val zoneTop = lp.y
                val zoneRight = zoneLeft + lp.width
                val zoneBottom = zoneTop + lp.height
                Logger.log(
                    "TouchZone",
                    "Zona diubah | zona=$zoneLeft,$zoneTop,$zoneRight,$zoneBottom | " +
                        "batasKeyboard=${kbBounds.left},${kbBounds.top},${kbBounds.right},${kbBounds.bottom} | " +
                        "alasan=$callerName"
                )

                if (plan.kind == KeyboardDisplayKind.DOCKED &&
                    (prevKind != KeyboardDisplayKind.DOCKED || prevKbHeight != plan.rawKbHeightPx || fromRotationOrDisplay)
                ) {
                    Logger.log(
                        "TouchZone",
                        "Zona dipersempit | keyboard=${plan.rawKbHeightPx}px | zona=${plan.zoneWidth}x${plan.zoneHeight}px | rotasi=${rotationDegreesString()}"
                    )
                } else if (plan.kind != KeyboardDisplayKind.DOCKED && prevKind == KeyboardDisplayKind.DOCKED) {
                    Logger.log("TouchZone", "Zona layar penuh dipulihkan")
                }
            }
        } catch (t: Throwable) {
            Logger.log("Pointer", "Gagal update zona sentuh keyboard: ${t.message}")
        }
    }

    private fun observeKeyboardHeight() {
        if (!KeyboardDetector.isServiceConnected.value) {
            Logger.log(
                "Pointer",
                "PERINGATAN: AccessibilityService belum aktif. Zona sentuh tetap layar penuh sampai izin aksesibilitas diaktifkan."
            )
        }

        serviceScope.launch {
            KeyboardDetector.keyboardState.collect {
                syncTouchZoneKeyboardLayout(
                    fromRotationOrDisplay = false,
                    callerName = "observeKeyboardHeight"
                )
            }
        }
    }

    // ==========================================
    // Shizuku Status Monitoring
    // ==========================================

    private fun setupShizukuListeners() {
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        } catch (t: Throwable) {
            Logger.log("Pointer", "Gagal mendaftarkan listener Shizuku: ${t.message}")
        }
    }

    private fun removeShizukuListeners() {
        try {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        } catch (_: Throwable) {}
    }

    private fun isSelectedModeBackendReady(): Boolean {
        return when (PointerModeController.appMode.value) {
            PointerAppMode.NORMAL -> BackendSelector.activeBackend.value != null
            PointerAppMode.APP_MOUSE -> PointerModeController.isShizukuReady()
            PointerAppMode.SYSTEM_MOUSE -> ControllerStateController.isUhidMouseActive.value
        }
    }

    private fun updateCursorBackendReady() {
        cursorView?.setBackendReady(isSelectedModeBackendReady())
    }

    private fun handleShizukuUnavailableInMouseMode() {
        val currentMode = PointerModeController.appMode.value
        if (currentMode == PointerAppMode.NORMAL || PointerModeController.isShizukuReady()) return
        try {
            Logger.log(
                "Mode",
                "Shizuku tidak tersedia pada ${currentMode.displayName()}; mode tetap dipertahankan (tidak berpindah otomatis)."
            )
        } finally {
            if (!engine.isGestureActive && zoneDisabledByMouseTouch) {
                handleMouseTouchZoneTouchable(true)
            }
        }
    }

    private fun checkPendingActionsBetweenGestures() {
        if (isServiceDestroyed) return

        if (pendingZoneKeyboardResize &&
            !isTouchActiveInZone &&
            !isHoldActive &&
            !isMouseButtonHeldInQueue &&
            !engine.isHolding &&
            !engine.isGestureActive
        ) {
            syncTouchZoneKeyboardLayout(
                fromRotationOrDisplay = false,
                callerName = "checkPendingActionsBetweenGestures"
            )
        }

        if (pendingWindowRecreate &&
            !isHoldActive &&
            !isMouseButtonHeldInQueue &&
            !engine.isHolding
        ) {
            recreateOverlayWindows()
        }
    }

    private fun observeActiveBackend() {
        serviceScope.launch {
            BackendSelector.activeBackend.collect { backend ->
                try {
                    updateCursorBackendReady()
                } finally {
                    if (backend == null) {
                        restoreZoneTouchableOnCleanup(logIfMouseWasDisabled = true)
                    }
                }
            }
        }
    }

    private fun observePointerMode() {
        serviceScope.launch {
            PointerModeController.appMode.collect { newAppMode ->
                val newEngineMode = newAppMode.toEngineMode()
                try {
                    if (engine.mode != newEngineMode) {
                        engine.setMode(newEngineMode)
                        cursorView?.setHolding(false)
                    } else {
                        engine.cancelAll()
                        cursorView?.setHolding(false)
                    }
                } finally {
                    if (newAppMode != PointerAppMode.APP_MOUSE && zoneDisabledByMouseTouch) {
                        handleMouseTouchZoneTouchable(true)
                    }
                }
                applyCursorAppearanceAndVisibility()
                updateNotification()
                updateCursorBackendReady()
                BasePointerTileService.requestBothTilesUpdate(this@PointerService)
                if (newAppMode == PointerAppMode.SYSTEM_MOUSE &&
                    PointerServiceController.isServiceRunning.value
                ) {
                    ControllerInputHub.get(applicationContext).ensureSystemMouseStarted()
                }
            }
        }
    }

    private fun observeCursorAppearanceSettings() {
        serviceScope.launch {
            combine(
                PointerModeController.appMode,
                NormalModeSettings.showCursor,
                AppMouseSettings.cursorStyle,
                AppMouseSettings.cursorColor,
                AppMouseSettings.cursorSizePercent
            ) { _, _, _, _, _ -> Unit }.collect {
                applyCursorAppearanceAndVisibility()
            }
        }
    }

    private fun observeShakeToStopSetting() {
        serviceScope.launch {
            combine(
                GeneralAppSettings.shakeToStopEnabled,
                ControllerStateController.isTouchLockGrabActive
            ) { shakePref, touchLockActive ->
                shakePref || touchLockActive
            }.collect { enabled ->
                if (enabled) {
                    registerShakeDetector()
                } else {
                    unregisterShakeDetector()
                }
            }
        }
    }

    private fun observeHoverRealtime() {
        serviceScope.launch {
            HoverRealtimeSettings.hoverRealtime.collect {
                updateNotification()
            }
        }
    }

    private fun isUhidMouseRoutingActive(): Boolean {
        return PointerModeController.appMode.value == PointerAppMode.SYSTEM_MOUSE &&
            ControllerStateController.isUhidMouseActive.value
    }

    private fun applyCursorAppearanceAndVisibility(
        useHardwareCursor: Boolean = isUhidMouseRoutingActive()
    ) {
        val view = cursorView
        val lp = cursorLayoutParams
        val wm = cursorWindowManager ?: windowManager
        val appMode = PointerModeController.appMode.value
        val hiddenBySetting = appMode == PointerAppMode.NORMAL && !NormalModeSettings.showCursor.value

        if (appMode == PointerAppMode.APP_MOUSE) {
            view?.applyAppearance(
                AppMouseSettings.cursorStyle.value,
                AppMouseSettings.cursorColor.value,
                AppMouseSettings.cursorSizePercent.value
            )
        } else {
            view?.applyAppearance(
                AppCursorStyle.ARROW,
                AppCursorColor.WHITE,
                AppMouseSettings.DEFAULT_CURSOR_SIZE_PERCENT
            )
        }

        view?.setHiddenForUhidMouse(useHardwareCursor)
        view?.setHiddenByModeSetting(hiddenBySetting)
        val shouldHideWindow = useHardwareCursor || hiddenBySetting
        view?.visibility = if (shouldHideWindow) View.GONE else View.VISIBLE

        if (view != null && lp != null && wm != null) {
            val targetAlpha = if (shouldHideWindow) {
                0f
            } else if (currentUsingAccessibilityOverlay == true) {
                1.0f
            } else {
                0.5f
            }
            if (lp.alpha != targetAlpha) {
                lp.alpha = targetAlpha
                try {
                    timedUpdateViewLayout(wm, view, lp, "kursor", "applyCursorAppearanceAndVisibility")
                } catch (_: Throwable) {}
            }
        }
    }

    private fun observeSystemMouseSession() {
        serviceScope.launch {
            combine(
                PointerServiceController.isServiceRunning,
                PointerModeController.appMode
            ) { running, appMode ->
                running && appMode == PointerAppMode.SYSTEM_MOUSE
            }.collect { active ->
                if (isServiceDestroyed) return@collect
                ControllerInputHub.get(applicationContext).setSystemMouseActive(active)
            }
        }
    }

    private fun observeUhidMouseActive() {
        serviceScope.launch {
            var lastUseHardwareCursor: Boolean? = null
            var lastUseRawGetevent: Boolean? = null
            var lastUseTouchLock: Boolean? = null
            combine(
                ControllerStateController.isUhidMouseActive,
                PointerModeController.appMode,
                ControllerStateController.isRawTouchMouseActive,
                ControllerStateController.isTouchLockGrabActive
            ) { values ->
                val uhidActive = values[0] as Boolean
                val appMode = values[1] as PointerAppMode
                val rawActive = values[2] as Boolean
                val touchLockActive = values[3] as Boolean
                val useHw = uhidActive && appMode == PointerAppMode.SYSTEM_MOUSE
                Triple(useHw, useHw && rawActive, touchLockActive)
            }.collect { (useHardwareCursor, useRawGetevent, touchLockActive) ->
                applyCursorAppearanceAndVisibility(useHardwareCursor)
                updateCursorBackendReady()
                updateNotification()

                if (touchLockActive) {
                    engine.cancelAll()
                    if (touchZoneView != null) {
                        removeTouchZoneWindow()
                        Logger.log("TouchLock", "TouchZone dilepas sementara (Kunci Sentuh aktif).")
                    }
                } else if (!isServiceDestroyed && touchZoneView == null && cursorView != null) {
                    val (targetWm, useAccessibilityOverlay) = resolveOverlayTarget()
                    createTouchZoneWindow(targetWm, useAccessibilityOverlay)
                    if (touchZoneView != null) {
                        ControllerService.notifyPointerOverlayAttached(this@PointerService)
                        Logger.log("TouchLock", "TouchZone dipasang kembali (Kunci Sentuh nonaktif).")
                    }
                }

                if (useHardwareCursor) {
                    if (zoneDisabledByMouseTouch) {
                        handleMouseTouchZoneTouchable(true, "mouse UHID aktif")
                    }
                    if (useRawGetevent || touchLockActive) {
                        engine.cancelAll()
                    }
                    if (!useRawGetevent && (zoneDisabledByUhidClickOrDrag ||
                        uhidFlagRestoreJob != null ||
                        uhidDragWatcherJob != null ||
                        uhidDragPendingStart ||
                        activeUhidDragButtonInQueue != 0 ||
                        uhidSwipeActive)
                    ) {
                        if (!touchLockActive) {
                            uhidDragWatcherJob?.cancel()
                            uhidDragWatcherJob = null
                            uhidDragPendingStart = false
                            uhidDragAwaitingRawFingerUp = false
                            uhidSwipeActive = false
                            activeUhidDragButtonInQueue = 0
                            ControllerService.setUhidTouchMouseButton(MotionEvent.BUTTON_PRIMARY, false)
                            ControllerService.setUhidTouchMouseButton(MotionEvent.BUTTON_SECONDARY, false)
                            cancelUhidFlagRestoreAndRestoreNow("getevent nonaktif")
                        } else {
                            cancelUhidFlagRestoreAndRestoreNow("kunci sentuh aktif")
                        }
                    }
                } else {
                    uhidDragWatcherJob?.cancel()
                    uhidDragWatcherJob = null
                    val hadPendingClickOrDrag = uhidDragAwaitingRawFingerUp ||
                        uhidDragPendingStart ||
                        uhidClickInProgress ||
                        uhidPendingClickCount.get() > 0 ||
                        activeUhidDragButtonInQueue != 0 ||
                        zoneDisabledByUhidClickOrDrag ||
                        uhidFlagRestoreJob != null
                    uhidClickInProgress = false
                    uhidPendingClickCount.set(0)
                    uhidDragPendingStart = false
                    activeUhidDragButtonInQueue = 0
                    uhidDragAwaitingRawFingerUp = false
                    uhidSwipeActive = false
                    if (hadPendingClickOrDrag) {
                        ControllerService.setUhidTouchMouseButton(MotionEvent.BUTTON_PRIMARY, false)
                        ControllerService.setUhidTouchMouseButton(MotionEvent.BUTTON_SECONDARY, false)
                        cancelUhidFlagRestoreAndRestoreNow("controller/UHID nonaktif")
                    }
                    touchZoneView?.updatePointerHole(engine.pointerX, engine.pointerY)
                }
                if (lastUseRawGetevent != useRawGetevent || lastUseTouchLock != touchLockActive) {
                    lastUseRawGetevent = useRawGetevent
                    lastUseTouchLock = touchLockActive
                    touchZoneView?.requestLayout()
                }
                if (lastUseHardwareCursor != useHardwareCursor &&
                    (lastUseHardwareCursor != null || useHardwareCursor)
                ) {
                    Logger.log(
                        "Pointer",
                        if (useHardwareCursor) {
                            "Gambar pointer aplikasi disembunyikan (mouse UHID aktif)"
                        } else {
                            "Gambar pointer aplikasi ditampilkan kembali"
                        }
                    )
                }
                lastUseHardwareCursor = useHardwareCursor
            }
        }
    }

    private fun observeAccessibilityConnection() {
        serviceScope.launch {
            KeyboardAccessibilityService.isConnected.collect { connected ->
                val targetUseAcc = connected &&
                    (KeyboardAccessibilityService.instance?.getSystemService(WindowManager::class.java) != null)
                if (currentUsingAccessibilityOverlay != targetUseAcc) {
                    if (isHoldActive || isMouseButtonHeldInQueue || engine.isHolding) {
                        pendingWindowRecreate = true
                        Logger.log(
                            "Pointer",
                            "Status aksesibilitas berubah saat HOLD/drag aktif; pemasangan ulang jendela ditunda."
                        )
                    } else {
                        recreateOverlayWindows()
                    }
                }
            }
        }
    }
}
