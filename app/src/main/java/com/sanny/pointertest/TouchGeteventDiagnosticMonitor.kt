package com.sanny.pointertest

import android.content.Context
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.InvocationTargetException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Pembaca sentuhan langsung dari "getevent -lt" (device touchscreen / gcore) lewat Shizuku.newProcess
 * untuk menghasilkan delta geseran jari dan deteksi gestur (tap, tahan, ketuk dua kali,
 * ketuk/tahan/scroll dua jari) ke mouse virtual UHID saat uhidMouse=true.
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

    private companion object {
        private const val MAX_SLOTS = 32
        private val MIN_MAX_REGEX = Regex("""min\s+(-?\d+)\s*,\s*max\s+(-?\d+)""")
        private val HEX_0035_REGEX = Regex("""\b0035\b""")
        private val HEX_0036_REGEX = Regex("""\b0036\b""")
    }

    private data class InputDeviceCandidate(
        val path: String,
        val name: String,
        val hasMtX: Boolean,
        val hasMtY: Boolean,
        val minX: Int,
        val maxX: Int,
        val hasXRange: Boolean,
        val minY: Int,
        val maxY: Int,
        val hasYRange: Boolean,
        val hasDirectProp: Boolean
    ) {
        val isGcore: Boolean get() = name.contains("gcore", ignoreCase = true)
        val isMultitouch: Boolean get() = hasMtX && hasMtY
    }

    private class SlotState {
        var isActive: Boolean = false
        var trackingId: Int = -1
        var rawX: Int = 0
        var rawY: Int = 0
        var hasRawX: Boolean = false
        var hasRawY: Boolean = false
        var dirtyInFrame: Boolean = false
        var decisionMade: Boolean = false
        var ignoredAsButton: Boolean = false
        var currScreenX: Float = Float.NaN
        var currScreenY: Float = Float.NaN
        var prevScreenX: Float = Float.NaN
        var prevScreenY: Float = Float.NaN

        fun reset() {
            isActive = false
            trackingId = -1
            rawX = 0
            rawY = 0
            hasRawX = false
            hasRawY = false
            dirtyInFrame = false
            decisionMade = false
            ignoredAsButton = false
            currScreenX = Float.NaN
            currScreenY = Float.NaN
            prevScreenX = Float.NaN
            prevScreenY = Float.NaN
        }
    }

    private val lifecycleLock = Any()
    private val touchLock = Any()
    private val gestureHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var activeSessionId = 0L

    private var activeProcess: Process? = null
    private var workerThread: Thread? = null
    private var stderrThread: Thread? = null
    private var activeStopFlag: AtomicBoolean? = null

    private var displayManager: DisplayManager? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private var keyboardObserverScope: CoroutineScope? = null
    private var keyboardObserverJob: Job? = null

    // Geometri layar, area keyboard melayang, & range mentah (dilindungi touchLock)
    private var screenWidthPx = 1080
    private var screenHeightPx = 2400
    private var displayRotation = Surface.ROTATION_0
    private val keyboardExclusionRect = Rect()
    private var rawMinX = 0
    private var rawMaxX = 1079
    private var rawMinY = 0
    private var rawMaxY = 2399

    // State multi-touch per slot (dilindungi touchLock)
    private val slots = Array(MAX_SLOTS) { SlotState() }
    private var currentSlot = 0
    private var cameraSlot = -1
    private var prevSynKernelMs = Double.NaN
    private var prevNonButtonMask = 0

    // State deteksi gestur dari getevent (dilindungi touchLock)
    private var gestureIsFingerDown = false
    private var gesturePrimarySlot = -1
    private var gestureIsHolding = false
    private var gestureActiveDragButton = 0
    private var gestureIsSecondTap = false
    private var gestureHasCrossedSlop = false
    private var gestureMoveStartedEmitted = false
    private var gestureIgnoreUntilAllUp = false

    private var gestureDownScreenX = 0f
    private var gestureDownScreenY = 0f
    private var gestureDownTimeMs = 0L
    private var gestureTotalMovementPx = 0f

    private var gestureFinger1DownX = 0f
    private var gestureFinger1DownY = 0f
    private var gestureFinger1DownTimeMs = 0L
    private var gestureFinger1MaxDispPx = 0f

    private var finger2DownX = 0f
    private var finger2DownY = 0f
    private var finger2DownTimeMs = 0L
    private var finger2MaxDispPx = 0f

    private var isTwoFingerPending = false
    private var twoFingerOneLifted = false
    private var twoFingerEligibleForTap = false
    private var isTwoFingerDragging = false
    private var isTwoFingerScrolling = false
    private var scrollSlot1 = -1
    private var scrollSlot2 = -1
    private var twoFingerHoldRef1X = 0f
    private var twoFingerHoldRef1Y = 0f
    private var lastPendingMidX = 0f
    private var lastPendingMidY = 0f
    private var lastPendingAvgY = 0f
    private var lastPendingTimeMs = 0L
    private var prevTwoFingerMidX = 0f
    private var prevTwoFingerMidY = 0f
    private var prevTwoFingerTimeMs = 0L
    private var prevScrollAvgY = 0f
    private var prevScrollTimeMs = 0L

    private var gestureHoldToken = 0L
    private var pendingHoldRunnable: Runnable? = null
    private var twoFingerHoldToken = 0L
    private var pendingTwoFingerHoldRunnable: Runnable? = null
    private var pendingTapToken = 0L
    private var pendingSingleTapRunnable: Runnable? = null

    fun start() {
        stop()

        ControllerConfigStore.ensureLoaded(appContext)
        val stopFlag = AtomicBoolean(false)
        val sessionId: Long
        synchronized(lifecycleLock) {
            sessionId = ++activeSessionId
            activeStopFlag = stopFlag
        }

        resetTouchState()
        refreshDisplayGeometry()
        registerDisplayListener()
        startKeyboardBoundsObserver()

        val worker = Thread({
            runGeteventSession(sessionId, stopFlag)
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
        synchronized(touchLock) {
            resetGestureStateLocked(cancelPendingTap = true)
        }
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
        stopKeyboardBoundsObserver()
        unregisterDisplayListener()

        if (proc != null) {
            terminateProcessQuietly(proc)
        }

        joinQuietly(worker, 350L)
        joinQuietly(errT, 200L)
        resetTouchState()
    }

    private fun resetTouchState() {
        synchronized(touchLock) {
            currentSlot = 0
            cameraSlot = -1
            prevSynKernelMs = Double.NaN
            prevNonButtonMask = 0
            resetGestureStateLocked(cancelPendingTap = true)
            for (slot in slots) {
                slot.reset()
            }
        }
    }

    private fun resetGestureStateLocked(cancelPendingTap: Boolean) {
        cancelHoldLocked()
        cancelTwoFingerHoldLocked()
        if (cancelPendingTap) {
            cancelPendingSingleTapLocked()
        }
        gestureIsFingerDown = false
        gesturePrimarySlot = -1
        gestureIsHolding = false
        gestureActiveDragButton = 0
        gestureIsSecondTap = false
        gestureHasCrossedSlop = false
        gestureMoveStartedEmitted = false
        gestureIgnoreUntilAllUp = false
        gestureDownScreenX = 0f
        gestureDownScreenY = 0f
        gestureDownTimeMs = 0L
        gestureTotalMovementPx = 0f
        gestureFinger1DownX = 0f
        gestureFinger1DownY = 0f
        gestureFinger1DownTimeMs = 0L
        gestureFinger1MaxDispPx = 0f
        finger2DownX = 0f
        finger2DownY = 0f
        finger2DownTimeMs = 0L
        finger2MaxDispPx = 0f
        isTwoFingerPending = false
        twoFingerOneLifted = false
        twoFingerEligibleForTap = false
        isTwoFingerDragging = false
        isTwoFingerScrolling = false
        scrollSlot1 = -1
        scrollSlot2 = -1
        twoFingerHoldRef1X = 0f
        twoFingerHoldRef1Y = 0f
        lastPendingMidX = 0f
        lastPendingMidY = 0f
        lastPendingAvgY = 0f
        lastPendingTimeMs = 0L
        prevTwoFingerMidX = 0f
        prevTwoFingerMidY = 0f
        prevTwoFingerTimeMs = 0L
        prevScrollAvgY = 0f
        prevScrollTimeMs = 0L
    }

    private fun cancelHoldLocked() {
        gestureHoldToken++
        pendingHoldRunnable?.let { gestureHandler.removeCallbacks(it) }
        pendingHoldRunnable = null
    }

    private fun cancelTwoFingerHoldLocked() {
        twoFingerHoldToken++
        pendingTwoFingerHoldRunnable?.let { gestureHandler.removeCallbacks(it) }
        pendingTwoFingerHoldRunnable = null
    }

    private fun cancelPendingSingleTapLocked() {
        pendingTapToken++
        pendingSingleTapRunnable?.let { gestureHandler.removeCallbacks(it) }
        pendingSingleTapRunnable = null
    }

    private fun scheduleHoldLocked(sessionId: Long) {
        cancelHoldLocked()
        val token = gestureHoldToken
        val r = Runnable {
            var dragButton = 0
            synchronized(touchLock) {
                if (token == gestureHoldToken &&
                    sessionId == activeSessionId &&
                    shouldEmitRawMouseMove() &&
                    gestureIsFingerDown &&
                    !gestureIsHolding &&
                    !isTwoFingerPending &&
                    !isTwoFingerDragging &&
                    !isTwoFingerScrolling &&
                    !gestureIgnoreUntilAllUp &&
                    !gestureHasCrossedSlop &&
                    gestureFinger1MaxDispPx < PointerConfig.tapSlopPx &&
                    gestureTotalMovementPx < PointerConfig.tapSlopPx
                ) {
                    gestureIsHolding = true
                    dragButton = if (gestureIsSecondTap) {
                        MotionEvent.BUTTON_SECONDARY
                    } else {
                        MotionEvent.BUTTON_PRIMARY
                    }
                    gestureActiveDragButton = dragButton
                    gestureIsSecondTap = false
                }
                if (token == gestureHoldToken) {
                    pendingHoldRunnable = null
                }
            }
            if (dragButton != 0) {
                callbacks.onDragStarted(dragButton)
            }
        }
        pendingHoldRunnable = r
        gestureHandler.postDelayed(r, PointerConfig.holdThresholdMs)
    }

    private fun scheduleTwoFingerHoldLocked(sessionId: Long) {
        cancelTwoFingerHoldLocked()
        val token = twoFingerHoldToken
        val r = Runnable {
            var startedRightDrag = false
            synchronized(touchLock) {
                if (token == twoFingerHoldToken &&
                    sessionId == activeSessionId &&
                    shouldEmitRawMouseMove() &&
                    isTwoFingerPending &&
                    !twoFingerOneLifted &&
                    !isTwoFingerDragging &&
                    !isTwoFingerScrolling
                ) {
                    val s1 = if (scrollSlot1 in 0 until MAX_SLOTS && slots[scrollSlot1].isActive) slots[scrollSlot1] else null
                    val s2 = if (scrollSlot2 in 0 until MAX_SLOTS && slots[scrollSlot2].isActive) slots[scrollSlot2] else null
                    val d1 = if (s1 != null && !s1.currScreenX.isNaN()) {
                        hypot((s1.currScreenX - twoFingerHoldRef1X).toDouble(), (s1.currScreenY - twoFingerHoldRef1Y).toDouble()).toFloat()
                    } else {
                        0f
                    }
                    val d2 = if (s2 != null && !s2.currScreenX.isNaN()) {
                        hypot((s2.currScreenX - finger2DownX).toDouble(), (s2.currScreenY - finger2DownY).toDouble()).toFloat()
                    } else {
                        0f
                    }
                    if (d1 < PointerConfig.twoFingerSlopPx && d2 < PointerConfig.twoFingerSlopPx) {
                        isTwoFingerPending = false
                        twoFingerEligibleForTap = false
                        isTwoFingerDragging = true
                        gestureIsHolding = true
                        gestureActiveDragButton = MotionEvent.BUTTON_SECONDARY
                        prevTwoFingerMidX = lastPendingMidX
                        prevTwoFingerMidY = lastPendingMidY
                        prevTwoFingerTimeMs = lastPendingTimeMs
                        startedRightDrag = true
                    }
                }
                if (token == twoFingerHoldToken) {
                    pendingTwoFingerHoldRunnable = null
                }
            }
            if (startedRightDrag) {
                callbacks.onDragStarted(MotionEvent.BUTTON_SECONDARY)
            }
        }
        pendingTwoFingerHoldRunnable = r
        gestureHandler.postDelayed(r, PointerConfig.twoFingerHoldMs)
    }

    private fun scheduleSingleTapLocked(sessionId: Long) {
        cancelPendingSingleTapLocked()
        val token = pendingTapToken
        val r = Runnable {
            var shouldClick = false
            synchronized(touchLock) {
                if (token == pendingTapToken &&
                    sessionId == activeSessionId &&
                    shouldEmitRawMouseMove() &&
                    !gestureIsFingerDown &&
                    !gestureIsHolding &&
                    !isTwoFingerPending &&
                    !isTwoFingerDragging &&
                    !isTwoFingerScrolling
                ) {
                    shouldClick = true
                }
                if (token == pendingTapToken) {
                    pendingSingleTapRunnable = null
                }
            }
            if (shouldClick) {
                callbacks.onLeftClick()
            }
        }
        pendingSingleTapRunnable = r
        val waitMs = ControllerConfigStore.uhidDoubleTapWaitMs.value.toLong().coerceIn(
            ControllerConfigStore.MIN_UHID_DOUBLE_TAP_WAIT_MS.toLong(),
            ControllerConfigStore.MAX_UHID_DOUBLE_TAP_WAIT_MS.toLong()
        )
        gestureHandler.postDelayed(r, waitMs)
    }

    private fun invalidatePreviousScreenAnchorsLocked() {
        for (slot in slots) {
            slot.prevScreenX = Float.NaN
            slot.prevScreenY = Float.NaN
        }
    }

    private fun registerDisplayListener() {
        val dm = appContext.getSystemService(DisplayManager::class.java) ?: return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) {
                    refreshDisplayGeometry()
                }
            }
        }
        synchronized(lifecycleLock) {
            displayManager = dm
            displayListener = listener
        }
        try {
            dm.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
        } catch (_: Throwable) {
        }
    }

    private fun unregisterDisplayListener() {
        val dm: DisplayManager?
        val listener: DisplayManager.DisplayListener?
        synchronized(lifecycleLock) {
            dm = displayManager
            listener = displayListener
            displayManager = null
            displayListener = null
        }
        if (dm != null && listener != null) {
            try {
                dm.unregisterDisplayListener(listener)
            } catch (_: Throwable) {
            }
        }
    }

    private fun refreshDisplayGeometry() {
        val wm = appContext.getSystemService(WindowManager::class.java)
        val dm = appContext.getSystemService(DisplayManager::class.java)
        val w: Int
        val h: Int
        if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            w = bounds.width().coerceAtLeast(1)
            h = bounds.height().coerceAtLeast(1)
        } else if (wm != null) {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            w = metrics.widthPixels.coerceAtLeast(1)
            h = metrics.heightPixels.coerceAtLeast(1)
        } else {
            val dmRes = appContext.resources.displayMetrics
            w = dmRes.widthPixels.coerceAtLeast(1)
            h = dmRes.heightPixels.coerceAtLeast(1)
        }

        val rot = try {
            dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation
                ?: @Suppress("DEPRECATION") wm?.defaultDisplay?.rotation
                ?: Surface.ROTATION_0
        } catch (_: Throwable) {
            Surface.ROTATION_0
        }

        synchronized(touchLock) {
            val rotationChanged = displayRotation != rot || screenWidthPx != w || screenHeightPx != h
            screenWidthPx = w
            screenHeightPx = h
            displayRotation = rot
            if (rotationChanged) {
                invalidatePreviousScreenAnchorsLocked()
            }
            val kbSnapshot = KeyboardDetector.getSnapshot()
            updateKeyboardExclusionRectLocked(kbSnapshot.visible, kbSnapshot.bounds)
        }
    }

    private fun startKeyboardBoundsObserver() {
        stopKeyboardBoundsObserver()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val snapshot = KeyboardDetector.getSnapshot()
        synchronized(touchLock) {
            updateKeyboardExclusionRectLocked(snapshot.visible, snapshot.bounds)
        }
        val job = scope.launch {
            KeyboardDetector.keyboardState.collect { state ->
                synchronized(touchLock) {
                    updateKeyboardExclusionRectLocked(state.visible, state.bounds)
                }
            }
        }
        synchronized(lifecycleLock) {
            keyboardObserverScope = scope
            keyboardObserverJob = job
        }
    }

    private fun stopKeyboardBoundsObserver() {
        val scope: CoroutineScope?
        val job: Job?
        synchronized(lifecycleLock) {
            scope = keyboardObserverScope
            job = keyboardObserverJob
            keyboardObserverScope = null
            keyboardObserverJob = null
        }
        job?.cancel()
        scope?.cancel()
    }

    private fun updateKeyboardExclusionRectLocked(visible: Boolean, bounds: Rect) {
        val kbHeight = bounds.height()
        val isActive = visible &&
            !bounds.isEmpty &&
            kbHeight >= PointerConfig.keyboardMinHeightPx
        if (!isActive) {
            keyboardExclusionRect.setEmpty()
            return
        }
        val w = screenWidthPx.coerceAtLeast(1)
        val h = screenHeightPx.coerceAtLeast(1)
        val isDocked = bounds.bottom >= (h - PointerConfig.keyboardDockedBottomTolerancePx) &&
            bounds.width() >= (w * 0.9f)
        if (isDocked) {
            val pad = PointerConfig.keyboardHolePaddingPx
            keyboardExclusionRect.set(
                (bounds.left - pad).coerceIn(0, w),
                (bounds.top - pad).coerceIn(0, h),
                (bounds.right + pad).coerceIn(0, w),
                (bounds.bottom + pad).coerceIn(0, h)
            )
        } else {
            val density = appContext.resources.displayMetrics.density
            val sideTopPad = maxOf(PointerConfig.keyboardHolePaddingPx, (24f * density).roundToInt())
            val bottomPad = maxOf(PointerConfig.keyboardHolePaddingPx, (32f * density).roundToInt())
            keyboardExclusionRect.set(
                (bounds.left - sideTopPad).coerceIn(0, w),
                (bounds.top - sideTopPad).coerceIn(0, h),
                (bounds.right + sideTopPad).coerceIn(0, w),
                (bounds.bottom + bottomPad).coerceIn(0, h)
            )
        }
    }

    private fun runGeteventSession(sessionId: Long, stopFlag: AtomicBoolean) {
        if (stopFlag.get() || sessionId != activeSessionId) return

        val probeResult = runGeteventProbe()
        if (stopFlag.get() || sessionId != activeSessionId) return

        val probeOutput = probeResult.first
        if (probeOutput == null) {
            ControllerStateController.setRawTouchMouseActive(false)
            Logger.log("GeteventTouch", "Gagal probe getevent -lp (pakai fallback TouchZone): ${probeResult.second}")
            return
        }

        val candidates = parseGeteventProbe(probeOutput)
        val selected = selectTouchCandidate(candidates)
        if (selected == null) {
            ControllerStateController.setRawTouchMouseActive(false)
            Logger.log("GeteventTouch", "Device touchscreen/gcore tidak ditemukan; tetap pakai jalur TouchZone.")
            return
        }

        synchronized(touchLock) {
            val isLandscape = displayRotation == Surface.ROTATION_90 || displayRotation == Surface.ROTATION_270
            val naturalW = if (isLandscape) screenHeightPx else screenWidthPx
            val naturalH = if (isLandscape) screenWidthPx else screenHeightPx
            rawMinX = if (selected.hasXRange) selected.minX else 0
            rawMaxX = if (selected.hasXRange && selected.maxX > selected.minX) selected.maxX else (naturalW - 1).coerceAtLeast(1)
            rawMinY = if (selected.hasYRange) selected.minY else 0
            rawMaxY = if (selected.hasYRange && selected.maxY > selected.minY) selected.maxY else (naturalH - 1).coerceAtLeast(1)
        }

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
                "rangeX=$rawMinX..$rawMaxX rangeY=$rawMinY..$rawMaxY | rot=${rotationLabel(displayRotation)}"
        )
        errReader.start()

        var unexpectedStopReason: String? = null
        try {
            BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use { reader ->
                while (!stopFlag.get() && sessionId == activeSessionId) {
                    val line = reader.readLine() ?: break
                    handleGeteventLine(line, sessionId)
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
            synchronized(touchLock) {
                resetGestureStateLocked(cancelPendingTap = true)
            }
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

    private fun handleGeteventLine(rawLine: String, sessionId: Long) {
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

        var pendingMoveDx = 0f
        var pendingMoveDy = 0f
        var pendingMoveStarted = false
        var pendingMoveEnded = false
        var pendingLeftClick = false
        var pendingRightClick = false
        var pendingDragEndedButton = 0
        var pendingScrollV = 0f

        synchronized(touchLock) {
            if (sessionId != activeSessionId) return

            if (isEvAbs) {
                when {
                    tokenEquals(rawLine, codeStart, codeEnd, "ABS_MT_SLOT") ||
                        tokenEquals(rawLine, codeStart, codeEnd, "002f") -> {
                        val parsedSlot = parseHexIntSlice(rawLine, valStart, valEnd) ?: 0
                        if (parsedSlot in 0 until MAX_SLOTS) {
                            currentSlot = parsedSlot
                        }
                    }

                    tokenEquals(rawLine, codeStart, codeEnd, "ABS_MT_TRACKING_ID") ||
                        tokenEquals(rawLine, codeStart, codeEnd, "0039") -> {
                        val slot = slots[currentSlot]
                        val tid = parseHexIntSlice(rawLine, valStart, valEnd)
                        if (tid == null || tid == -1) {
                            slot.reset()
                            if (cameraSlot == currentSlot) {
                                cameraSlot = -1
                            }
                        } else {
                            if (slot.isActive && slot.trackingId != -1 && slot.trackingId != tid) {
                                slot.reset()
                            }
                            if (!slot.isActive || slot.trackingId != tid) {
                                slot.isActive = true
                                slot.trackingId = tid
                                slot.decisionMade = false
                                slot.ignoredAsButton = false
                                slot.currScreenX = Float.NaN
                                slot.currScreenY = Float.NaN
                                slot.prevScreenX = Float.NaN
                                slot.prevScreenY = Float.NaN
                            }
                        }
                    }

                    tokenEquals(rawLine, codeStart, codeEnd, "ABS_MT_POSITION_X") ||
                        tokenEquals(rawLine, codeStart, codeEnd, "0035") -> {
                        val parsedX = parseHexIntSlice(rawLine, valStart, valEnd) ?: return
                        val slot = slots[currentSlot]
                        if (!slot.isActive) {
                            slot.isActive = true
                        }
                        slot.rawX = parsedX
                        slot.hasRawX = true
                        slot.dirtyInFrame = true
                    }

                    tokenEquals(rawLine, codeStart, codeEnd, "ABS_MT_POSITION_Y") ||
                        tokenEquals(rawLine, codeStart, codeEnd, "0036") -> {
                        val parsedY = parseHexIntSlice(rawLine, valStart, valEnd) ?: return
                        val slot = slots[currentSlot]
                        if (!slot.isActive) {
                            slot.isActive = true
                        }
                        slot.rawY = parsedY
                        slot.hasRawY = true
                        slot.dirtyInFrame = true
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
                        for (slot in slots) {
                            slot.reset()
                        }
                        cameraSlot = -1
                        ControllerStateController.setRawTouchFingerDown(false)
                    }
                }
            } else {
                val isSynReport = tokenEquals(rawLine, codeStart, codeEnd, "SYN_REPORT") ||
                    tokenEquals(rawLine, codeStart, codeEnd, "0000")
                if (!isSynReport) return

                val nowUptime = SystemClock.uptimeMillis()
                val dtMs = if (!prevSynKernelMs.isNaN() && !kernelMs.isNaN()) {
                    (kernelMs - prevSynKernelMs).toFloat().coerceIn(1f, 100f)
                } else {
                    8f
                }
                if (!kernelMs.isNaN()) {
                    prevSynKernelMs = kernelMs
                }

                if (ControllerStateController.isEditMode.value) {
                    for (s in 0 until MAX_SLOTS) {
                        val slot = slots[s]
                        if (slot.isActive) {
                            slot.decisionMade = true
                            slot.ignoredAsButton = true
                            slot.dirtyInFrame = false
                        }
                    }
                    resetGestureStateLocked(cancelPendingTap = true)
                    prevNonButtonMask = 0
                    cameraSlot = -1
                    ControllerStateController.setRawTouchFingerDown(false)
                    return
                }

                val buttonRects = ControllerStateController.controllerButtonRects.value
                val kbRect = keyboardExclusionRect
                val canEmit = shouldEmitRawMouseMove()
                var currNonButtonMask = 0
                var unresolvedNonButtonDown = false

                for (s in 0 until MAX_SLOTS) {
                    val slot = slots[s]
                    if (!slot.isActive) continue
                    if (!slot.hasRawX || !slot.hasRawY) {
                        if (!slot.decisionMade || !slot.ignoredAsButton) {
                            unresolvedNonButtonDown = true
                        }
                        slot.dirtyInFrame = false
                        continue
                    }

                    val screenPt = convertRawToScreenLocked(slot.rawX, slot.rawY)
                    val sx = screenPt.first
                    val sy = screenPt.second
                    slot.currScreenX = sx
                    slot.currScreenY = sy

                    if (!slot.decisionMade) {
                        slot.decisionMade = true
                        val ix = sx.toInt()
                        val iy = sy.toInt()
                        var hitIgnoredArea = !kbRect.isEmpty && kbRect.contains(ix, iy)
                        if (!hitIgnoredArea) {
                            for (i in 0 until buttonRects.size) {
                                if (buttonRects[i].contains(ix, iy)) {
                                    hitIgnoredArea = true
                                    break
                                }
                            }
                        }
                        slot.ignoredAsButton = hitIgnoredArea
                        slot.prevScreenX = sx
                        slot.prevScreenY = sy
                    }

                    if (!slot.ignoredAsButton) {
                        currNonButtonMask = currNonButtonMask or (1 shl s)
                    }
                }

                ControllerStateController.setRawTouchFingerDown(currNonButtonMask != 0 || unresolvedNonButtonDown)

                val prevMask = prevNonButtonMask
                val newlyDownMask = currNonButtonMask and prevMask.inv()
                val liftedMask = prevMask and currNonButtonMask.inv()
                prevNonButtonMask = currNonButtonMask

                // 1) Tangani jari yang baru terangkat saat masih ada jari lain (multi-touch)
                if (liftedMask != 0 && currNonButtonMask != 0) {
                    if (isTwoFingerPending) {
                        val s1Lifted = scrollSlot1 >= 0 && ((liftedMask ushr scrollSlot1) and 1) != 0
                        val s2Lifted = scrollSlot2 >= 0 && ((liftedMask ushr scrollSlot2) and 1) != 0
                        if (s1Lifted || s2Lifted) {
                            cancelTwoFingerHoldLocked()
                            if (s1Lifted) scrollSlot1 = -1
                            if (s2Lifted) scrollSlot2 = -1
                            twoFingerOneLifted = true
                            if ((nowUptime - gestureFinger1DownTimeMs) > PointerConfig.twoFingerTapMaxMs) {
                                twoFingerEligibleForTap = false
                            }
                        }
                    } else if (isTwoFingerDragging) {
                        if (scrollSlot1 >= 0 && ((liftedMask ushr scrollSlot1) and 1) != 0) {
                            scrollSlot1 = -1
                            if (scrollSlot2 in 0 until MAX_SLOTS && slots[scrollSlot2].isActive) {
                                prevTwoFingerMidX = slots[scrollSlot2].currScreenX
                                prevTwoFingerMidY = slots[scrollSlot2].currScreenY
                                prevTwoFingerTimeMs = nowUptime
                            }
                        } else if (scrollSlot2 >= 0 && ((liftedMask ushr scrollSlot2) and 1) != 0) {
                            scrollSlot2 = -1
                            if (scrollSlot1 in 0 until MAX_SLOTS && slots[scrollSlot1].isActive) {
                                prevTwoFingerMidX = slots[scrollSlot1].currScreenX
                                prevTwoFingerMidY = slots[scrollSlot1].currScreenY
                                prevTwoFingerTimeMs = nowUptime
                            }
                        }
                    } else if (isTwoFingerScrolling) {
                        val s1Lifted = scrollSlot1 >= 0 && ((liftedMask ushr scrollSlot1) and 1) != 0
                        val s2Lifted = scrollSlot2 >= 0 && ((liftedMask ushr scrollSlot2) and 1) != 0
                        if (s1Lifted || s2Lifted) {
                            isTwoFingerScrolling = false
                            gestureIgnoreUntilAllUp = true
                            scrollSlot1 = -1
                            scrollSlot2 = -1
                        }
                    } else if (gestureIsHolding && gesturePrimarySlot >= 0 &&
                        ((liftedMask ushr gesturePrimarySlot) and 1) != 0
                    ) {
                        gestureIsHolding = false
                        gestureIsFingerDown = false
                        gestureIgnoreUntilAllUp = true
                        val btn = gestureActiveDragButton
                        gestureActiveDragButton = 0
                        gesturePrimarySlot = -1
                        if (btn != 0 && canEmit) {
                            pendingDragEndedButton = btn
                        }
                    }
                }

                // 2) Tangani jari baru turun (non-tombol)
                if (newlyDownMask != 0 && canEmit) {
                    for (s in 0 until MAX_SLOTS) {
                        if (((newlyDownMask ushr s) and 1) == 0) continue
                        val slot = slots[s]
                        if (!gestureIsFingerDown &&
                            !gestureIsHolding &&
                            !isTwoFingerPending &&
                            !isTwoFingerDragging &&
                            !isTwoFingerScrolling &&
                            !gestureIgnoreUntilAllUp
                        ) {
                            val clickMode = ControllerConfigStore.uhidClickMode.value
                            val hasPendingTap = (clickMode == UhidClickMode.DOUBLE_TAP) && (pendingSingleTapRunnable != null)
                            cancelPendingSingleTapLocked()
                            cancelHoldLocked()
                            cancelTwoFingerHoldLocked()

                            gestureIsSecondTap = hasPendingTap
                            gestureHasCrossedSlop = false
                            gestureMoveStartedEmitted = false
                            gestureIsFingerDown = true
                            gestureIsHolding = false
                            gestureActiveDragButton = 0
                            gesturePrimarySlot = s

                            gestureDownScreenX = slot.currScreenX
                            gestureDownScreenY = slot.currScreenY
                            gestureDownTimeMs = nowUptime
                            gestureTotalMovementPx = 0f

                            gestureFinger1DownX = slot.currScreenX
                            gestureFinger1DownY = slot.currScreenY
                            gestureFinger1DownTimeMs = nowUptime
                            gestureFinger1MaxDispPx = 0f
                            finger2MaxDispPx = 0f

                            if (cameraSlot == -1) {
                                cameraSlot = s
                            }
                            scheduleHoldLocked(sessionId)
                        } else if (gestureIsFingerDown &&
                            !gestureIsHolding &&
                            !isTwoFingerPending &&
                            !isTwoFingerDragging &&
                            !isTwoFingerScrolling &&
                            !gestureIgnoreUntilAllUp &&
                            s != gesturePrimarySlot &&
                            gesturePrimarySlot in 0 until MAX_SLOTS &&
                            slots[gesturePrimarySlot].isActive
                        ) {
                            cancelPendingSingleTapLocked()
                            cancelHoldLocked()
                            gestureIsFingerDown = false
                            gestureIsSecondTap = false

                            scrollSlot1 = gesturePrimarySlot
                            scrollSlot2 = s
                            val slot1 = slots[scrollSlot1]
                            val disp1 = hypot(
                                (slot1.currScreenX - gestureFinger1DownX).toDouble(),
                                (slot1.currScreenY - gestureFinger1DownY).toDouble()
                            ).toFloat()
                            if (disp1 > gestureFinger1MaxDispPx) {
                                gestureFinger1MaxDispPx = disp1
                            }

                            finger2DownX = slot.currScreenX
                            finger2DownY = slot.currScreenY
                            finger2DownTimeMs = nowUptime
                            finger2MaxDispPx = 0f

                            twoFingerHoldRef1X = slot1.currScreenX
                            twoFingerHoldRef1Y = slot1.currScreenY

                            val touchGapMs = (finger2DownTimeMs - gestureFinger1DownTimeMs).coerceAtLeast(0L)
                            twoFingerEligibleForTap =
                                (touchGapMs <= PointerConfig.twoFingerTapWindowMs) &&
                                    (gestureFinger1MaxDispPx < PointerConfig.twoFingerSlopPx)

                            isTwoFingerPending = true
                            twoFingerOneLifted = false
                            lastPendingMidX = (slot1.currScreenX + slot.currScreenX) / 2f
                            lastPendingMidY = (slot1.currScreenY + slot.currScreenY) / 2f
                            lastPendingAvgY = lastPendingMidY
                            lastPendingTimeMs = nowUptime

                            scheduleTwoFingerHoldLocked(sessionId)
                        }
                    }
                }

                // 3) Tangani pergerakan (scroll 2 jari, drag 2 jari, atau geseran/hover 1 jari)
                if (currNonButtonMask != 0) {
                    if (isTwoFingerPending) {
                        val s1 = if (scrollSlot1 in 0 until MAX_SLOTS && slots[scrollSlot1].isActive) slots[scrollSlot1] else null
                        val s2 = if (scrollSlot2 in 0 until MAX_SLOTS && slots[scrollSlot2].isActive) slots[scrollSlot2] else null
                        if (!twoFingerOneLifted && s1 != null && s2 != null) {
                            val tapDisp1 = hypot(
                                (s1.currScreenX - gestureFinger1DownX).toDouble(),
                                (s1.currScreenY - gestureFinger1DownY).toDouble()
                            ).toFloat()
                            if (tapDisp1 > gestureFinger1MaxDispPx) gestureFinger1MaxDispPx = tapDisp1
                            val tapDisp2 = hypot(
                                (s2.currScreenX - finger2DownX).toDouble(),
                                (s2.currScreenY - finger2DownY).toDouble()
                            ).toFloat()
                            if (tapDisp2 > finger2MaxDispPx) finger2MaxDispPx = tapDisp2

                            val holdDisp1 = hypot(
                                (s1.currScreenX - twoFingerHoldRef1X).toDouble(),
                                (s1.currScreenY - twoFingerHoldRef1Y).toDouble()
                            ).toFloat()
                            val holdDisp2 = hypot(
                                (s2.currScreenX - finger2DownX).toDouble(),
                                (s2.currScreenY - finger2DownY).toDouble()
                            ).toFloat()

                            if (holdDisp1 >= PointerConfig.twoFingerSlopPx ||
                                holdDisp2 >= PointerConfig.twoFingerSlopPx
                            ) {
                                cancelTwoFingerHoldLocked()
                                isTwoFingerPending = false
                                twoFingerEligibleForTap = false
                                isTwoFingerScrolling = true
                                prevScrollAvgY = lastPendingAvgY
                                prevScrollTimeMs = lastPendingTimeMs
                                if (canEmit && !gestureMoveStartedEmitted) {
                                    gestureMoveStartedEmitted = true
                                    pendingMoveStarted = true
                                }
                                val avgY = (s1.currScreenY + s2.currScreenY) / 2f
                                val dy = avgY - prevScrollAvgY
                                val dt = (nowUptime - prevScrollTimeMs).coerceAtLeast(1L)
                                prevScrollAvgY = avgY
                                prevScrollTimeMs = nowUptime
                                if (canEmit && abs(dy) > 0.01f) {
                                    val gain = PointerConfig.calculateScrollGain(abs(dy) / dt.toFloat())
                                    val rawV = (dy * gain) / PointerConfig.scrollPxPerNotch
                                    pendingScrollV += if (PointerConfig.naturalScroll) rawV else -rawV
                                }
                            } else {
                                lastPendingMidX = (s1.currScreenX + s2.currScreenX) / 2f
                                lastPendingMidY = (s1.currScreenY + s2.currScreenY) / 2f
                                lastPendingAvgY = lastPendingMidY
                                lastPendingTimeMs = nowUptime
                            }
                        } else {
                            if (s1 != null) {
                                val d = hypot(
                                    (s1.currScreenX - gestureFinger1DownX).toDouble(),
                                    (s1.currScreenY - gestureFinger1DownY).toDouble()
                                ).toFloat()
                                if (d > gestureFinger1MaxDispPx) gestureFinger1MaxDispPx = d
                                if (gestureFinger1MaxDispPx >= PointerConfig.twoFingerSlopPx) {
                                    twoFingerEligibleForTap = false
                                }
                            }
                            if (s2 != null) {
                                val d = hypot(
                                    (s2.currScreenX - finger2DownX).toDouble(),
                                    (s2.currScreenY - finger2DownY).toDouble()
                                ).toFloat()
                                if (d > finger2MaxDispPx) finger2MaxDispPx = d
                                if (finger2MaxDispPx >= PointerConfig.twoFingerSlopPx) {
                                    twoFingerEligibleForTap = false
                                }
                            }
                        }
                    } else if (isTwoFingerDragging) {
                        val s1 = if (scrollSlot1 in 0 until MAX_SLOTS && slots[scrollSlot1].isActive) slots[scrollSlot1] else null
                        val s2 = if (scrollSlot2 in 0 until MAX_SLOTS && slots[scrollSlot2].isActive) slots[scrollSlot2] else null
                        val midX: Float
                        val midY: Float
                        val hasPos: Boolean
                        when {
                            s1 != null && s2 != null -> {
                                midX = (s1.currScreenX + s2.currScreenX) / 2f
                                midY = (s1.currScreenY + s2.currScreenY) / 2f
                                hasPos = true
                            }
                            s1 != null -> {
                                midX = s1.currScreenX
                                midY = s1.currScreenY
                                hasPos = true
                            }
                            s2 != null -> {
                                midX = s2.currScreenX
                                midY = s2.currScreenY
                                hasPos = true
                            }
                            else -> {
                                midX = 0f
                                midY = 0f
                                hasPos = false
                            }
                        }
                        if (hasPos) {
                            val dx = midX - prevTwoFingerMidX
                            val dy = midY - prevTwoFingerMidY
                            val dt = (nowUptime - prevTwoFingerTimeMs).coerceAtLeast(1L)
                            prevTwoFingerMidX = midX
                            prevTwoFingerMidY = midY
                            prevTwoFingerTimeMs = nowUptime
                            if (canEmit && (dx != 0f || dy != 0f)) {
                                val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                                val gain = PointerConfig.calculateGain(dist / dt.toFloat())
                                pendingMoveDx += dx * gain
                                pendingMoveDy += dy * gain
                            }
                        }
                    } else if (isTwoFingerScrolling) {
                        val s1 = if (scrollSlot1 in 0 until MAX_SLOTS && slots[scrollSlot1].isActive) slots[scrollSlot1] else null
                        val s2 = if (scrollSlot2 in 0 until MAX_SLOTS && slots[scrollSlot2].isActive) slots[scrollSlot2] else null
                        if (s1 != null && s2 != null && (s1.dirtyInFrame || s2.dirtyInFrame)) {
                            val avgY = (s1.currScreenY + s2.currScreenY) / 2f
                            val dy = avgY - prevScrollAvgY
                            val dt = (nowUptime - prevScrollTimeMs).coerceAtLeast(1L)
                            prevScrollAvgY = avgY
                            prevScrollTimeMs = nowUptime
                            if (canEmit && abs(dy) > 0.01f) {
                                val gain = PointerConfig.calculateScrollGain(abs(dy) / dt.toFloat())
                                val rawV = (dy * gain) / PointerConfig.scrollPxPerNotch
                                pendingScrollV += if (PointerConfig.naturalScroll) rawV else -rawV
                            }
                        }
                    } else if (!gestureIgnoreUntilAllUp) {
                        val pSlot = if (gesturePrimarySlot in 0 until MAX_SLOTS && slots[gesturePrimarySlot].isActive) {
                            slots[gesturePrimarySlot]
                        } else {
                            null
                        }
                        if (pSlot != null && pSlot.dirtyInFrame && !pSlot.prevScreenX.isNaN() && !pSlot.prevScreenY.isNaN()) {
                            val dx = pSlot.currScreenX - pSlot.prevScreenX
                            val dy = pSlot.currScreenY - pSlot.prevScreenY
                            val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                            gestureTotalMovementPx += dist
                            val netDist = hypot(
                                (pSlot.currScreenX - gestureDownScreenX).toDouble(),
                                (pSlot.currScreenY - gestureDownScreenY).toDouble()
                            ).toFloat()
                            if (netDist > gestureFinger1MaxDispPx) {
                                gestureFinger1MaxDispPx = netDist
                            }

                            if (!gestureIsHolding &&
                                !gestureHasCrossedSlop &&
                                (netDist >= PointerConfig.tapSlopPx || gestureTotalMovementPx >= PointerConfig.tapSlopPx)
                            ) {
                                cancelHoldLocked()
                                gestureIsSecondTap = false
                                gestureHasCrossedSlop = true
                                if (canEmit && !gestureMoveStartedEmitted) {
                                    gestureMoveStartedEmitted = true
                                    pendingMoveStarted = true
                                }
                            }

                            if (canEmit && (dx != 0f || dy != 0f)) {
                                val speed = dist / dtMs
                                val gain = PointerConfig.calculateGain(speed)
                                pendingMoveDx += dx * gain
                                pendingMoveDy += dy * gain
                            }
                        }
                    }
                }

                // Perbarui anchor screen tiap slot aktif & bersihkan dirty flag
                for (s in 0 until MAX_SLOTS) {
                    val slot = slots[s]
                    if (slot.isActive && !slot.currScreenX.isNaN() && !slot.currScreenY.isNaN()) {
                        slot.prevScreenX = slot.currScreenX
                        slot.prevScreenY = slot.currScreenY
                    }
                    slot.dirtyInFrame = false
                }

                // 4) Tangani saat seluruh jari non-tombol sudah terangkat
                if (currNonButtonMask == 0 && !unresolvedNonButtonDown) {
                    cameraSlot = -1
                    if (isTwoFingerPending) {
                        val touchGapMs = (finger2DownTimeMs - gestureFinger1DownTimeMs).coerceAtLeast(0L)
                        val totalDurationMs = (nowUptime - gestureFinger1DownTimeMs).coerceAtLeast(0L)
                        val shouldRightClick = canEmit &&
                            twoFingerEligibleForTap &&
                            touchGapMs <= PointerConfig.twoFingerTapWindowMs &&
                            totalDurationMs <= PointerConfig.twoFingerTapMaxMs &&
                            gestureFinger1MaxDispPx < PointerConfig.twoFingerSlopPx &&
                            finger2MaxDispPx < PointerConfig.twoFingerSlopPx
                        resetGestureStateLocked(cancelPendingTap = true)
                        if (shouldRightClick) {
                            pendingRightClick = true
                        } else {
                            pendingMoveEnded = true
                        }
                    } else if (isTwoFingerDragging) {
                        val btn = gestureActiveDragButton
                        resetGestureStateLocked(cancelPendingTap = true)
                        if (btn != 0 && canEmit) {
                            pendingDragEndedButton = btn
                        } else {
                            pendingMoveEnded = true
                        }
                    } else if (isTwoFingerScrolling || gestureIgnoreUntilAllUp) {
                        resetGestureStateLocked(cancelPendingTap = true)
                        pendingMoveEnded = true
                    } else if (gestureIsHolding) {
                        val btn = gestureActiveDragButton
                        resetGestureStateLocked(cancelPendingTap = true)
                        if (btn != 0 && canEmit) {
                            pendingDragEndedButton = btn
                        } else {
                            pendingMoveEnded = true
                        }
                    } else if (gestureIsFingerDown) {
                        val wasSecondTap = gestureIsSecondTap
                        val durationMs = (nowUptime - gestureDownTimeMs).coerceAtLeast(0L)
                        val maxDisp = gestureFinger1MaxDispPx
                        val totalMove = gestureTotalMovementPx
                        val crossedSlop = gestureHasCrossedSlop
                        val clickMode = ControllerConfigStore.uhidClickMode.value
                        resetGestureStateLocked(cancelPendingTap = false)

                        if (canEmit &&
                            clickMode == UhidClickMode.DOUBLE_TAP &&
                            wasSecondTap &&
                            durationMs < PointerConfig.holdThresholdMs &&
                            maxDisp < PointerConfig.tapSlopPx &&
                            totalMove < PointerConfig.tapSlopPx &&
                            !crossedSlop
                        ) {
                            pendingRightClick = true
                        } else if (canEmit &&
                            (clickMode == UhidClickMode.INSTANT || !wasSecondTap) &&
                            durationMs < PointerConfig.tapMaxDurationMs &&
                            maxDisp < PointerConfig.tapSlopPx &&
                            totalMove < PointerConfig.tapSlopPx &&
                            !crossedSlop
                        ) {
                            if (clickMode == UhidClickMode.INSTANT) {
                                pendingLeftClick = true
                            } else {
                                scheduleSingleTapLocked(sessionId)
                                pendingMoveEnded = true
                            }
                        } else {
                            pendingMoveEnded = true
                        }
                    }
                }
            }
        }

        if (pendingMoveStarted) {
            callbacks.onMoveStarted()
        }
        if (pendingMoveDx != 0f || pendingMoveDy != 0f) {
            callbacks.onRelativeMouseMove(pendingMoveDx, pendingMoveDy)
        }
        if (pendingScrollV != 0f) {
            callbacks.onScroll(pendingScrollV)
        }
        if (pendingLeftClick) {
            callbacks.onLeftClick()
        }
        if (pendingRightClick) {
            callbacks.onRightClick()
        }
        if (pendingDragEndedButton != 0) {
            callbacks.onDragEnded(pendingDragEndedButton)
        }
        if (pendingMoveEnded) {
            callbacks.onMoveEnded()
        }
    }

    private fun shouldEmitRawMouseMove(): Boolean {
        return ControllerStateController.isControllerOn.value &&
            !ControllerStateController.isEditMode.value &&
            ControllerStateController.isUhidMouseActive.value &&
            ControllerStateController.isRawTouchMouseActive.value &&
            PointerModeController.mode.value == PointerMode.MOUSE &&
            PointerServiceController.isServiceRunning.value
    }

    private fun convertRawToScreenLocked(rawX: Int, rawY: Int): Pair<Float, Float> {
        val spanX = (rawMaxX - rawMinX).coerceAtLeast(1).toFloat()
        val spanY = (rawMaxY - rawMinY).coerceAtLeast(1).toFloat()
        val normX = ((rawX - rawMinX).toFloat() / spanX).coerceIn(0f, 1f)
        val normY = ((rawY - rawMinY).toFloat() / spanY).coerceIn(0f, 1f)

        val w = screenWidthPx.toFloat()
        val h = screenHeightPx.toFloat()

        return when (displayRotation) {
            Surface.ROTATION_90 -> Pair(normY * w, (1f - normX) * h)
            Surface.ROTATION_180 -> Pair((1f - normX) * w, (1f - normY) * h)
            Surface.ROTATION_270 -> Pair((1f - normY) * w, normX * h)
            else -> Pair(normX * w, normY * h)
        }
    }

    private fun rotationLabel(rot: Int): String {
        return when (rot) {
            Surface.ROTATION_90 -> "90(landscape)"
            Surface.ROTATION_180 -> "180(portrait-terbalik)"
            Surface.ROTATION_270 -> "270(landscape-terbalik)"
            else -> "0(portrait)"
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
        var minX = 0
        var maxX = 0
        var hasXRange = false
        var minY = 0
        var maxY = 0
        var hasYRange = false
        var hasDirect = false

        fun flush() {
            val path = currentPath ?: return
            list.add(
                InputDeviceCandidate(
                    path = path,
                    name = currentName,
                    hasMtX = hasMtX,
                    hasMtY = hasMtY,
                    minX = minX,
                    maxX = maxX,
                    hasXRange = hasXRange,
                    minY = minY,
                    maxY = maxY,
                    hasYRange = hasYRange,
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
                minX = 0
                maxX = 0
                hasXRange = false
                minY = 0
                maxY = 0
                hasYRange = false
                hasDirect = false
            } else if (currentPath != null) {
                if (line.startsWith("name:")) {
                    currentName = line.substringAfter("name:").trim().trim('"')
                } else {
                    if (line.contains("ABS_MT_POSITION_X") || HEX_0035_REGEX.containsMatchIn(line)) {
                        hasMtX = true
                        val m = MIN_MAX_REGEX.find(line)
                        if (m != null) {
                            val lo = m.groupValues[1].toIntOrNull()
                            val hi = m.groupValues[2].toIntOrNull()
                            if (lo != null && hi != null && hi > lo) {
                                minX = lo
                                maxX = hi
                                hasXRange = true
                            }
                        }
                    }
                    if (line.contains("ABS_MT_POSITION_Y") || HEX_0036_REGEX.containsMatchIn(line)) {
                        hasMtY = true
                        val m = MIN_MAX_REGEX.find(line)
                        if (m != null) {
                            val lo = m.groupValues[1].toIntOrNull()
                            val hi = m.groupValues[2].toIntOrNull()
                            if (lo != null && hi != null && hi > lo) {
                                minY = lo
                                maxY = hi
                                hasYRange = true
                            }
                        }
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
