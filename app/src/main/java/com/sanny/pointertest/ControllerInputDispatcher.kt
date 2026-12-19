package com.sanny.pointertest

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.content.pm.PackageManager
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors

object ControllerInputHub {
    @Volatile
    private var instance: ControllerInputDispatcher? = null

    @Synchronized
    fun get(context: Context): ControllerInputDispatcher {
        val existing = instance
        if (existing != null) return existing
        return ControllerInputDispatcher(context.applicationContext).also {
            instance = it
        }
    }

    fun getIfCreated(): ControllerInputDispatcher? = instance
}

class ControllerInputDispatcher(private val appContext: Context) {

    companion object {
        private const val BIND_TIMEOUT_AUTO_MS = 6_000L
        private const val BIND_TIMEOUT_MANUAL_MS = 10_000L
        private const val USER_SERVICE_SUFFIX = "controller_uhid"
    }

    private val inputExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ControllerInputThread").apply { isDaemon = true }
    }
    private val ioDispatcher = inputExecutor.asCoroutineDispatcher()
    private val lifecycleDispatcher = Dispatchers.IO
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val stateLock = Any()
    private val uhidLifecycleMutex = Mutex()

    private enum class ButtonPressIntent {
        NORMAL_BUTTON,
        LEVER_TURN_ON,
        LEVER_TURN_OFF
    }

    private data class ActiveButtonPress(
        val config: ControllerButtonConfig,
        val downTimeMs: Long,
        val intent: ButtonPressIntent
    )

    // Status tombol yang sedang ditekan berdasarkan button.id
    private val pressedKeyboardButtons = LinkedHashMap<String, ControllerButtonConfig>()
    private val pressedJoystickKeys = LinkedHashMap<String, Set<Int>>()
    private val pressedMouseButtons = LinkedHashMap<String, Int>()
    private val pressedActionButtons = LinkedHashMap<String, ControllerActionType>()
    private val activeButtonPresses = LinkedHashMap<String, ActiveButtonPress>()
    private val latchedLeverButtons = LinkedHashMap<String, ControllerButtonConfig>()
    private val lastShortTapUpTimeMs = LinkedHashMap<String, Long>()
    private val heldFallbackKeyDownTimes = LinkedHashMap<Int, Long>()
    private val mainHandler = Handler(Looper.getMainLooper())

    // State mouse UHID (tombol dari overlay Controller dan tombol dari TouchZoneView dipisah lalu di-OR-kan)
    private var controllerMouseButtonsMask = 0
    private var touchZoneMouseButtonsMask = 0
    private var pendingMoveDx = 0f
    private var pendingMoveDy = 0f
    private var moveFlushScheduled = false
    private var remainderX = 0f
    private var remainderY = 0f
    private var remainderWheel = 0f

    @Volatile
    private var isControllerActive = false

    @Volatile
    private var isSystemMouseActive = false

    @Volatile
    private var isSessionSuspendedForEdit = false

    @Volatile
    private var keyboardOpenAttemptedForSession = false

    @Volatile
    private var mouseOpenAttemptedForSession = false

    @Volatile
    private var useUhid = false

    @Volatile
    private var useUhidMouse = false

    @Volatile
    private var useHidShellMouse = false

    @Volatile
    private var uhidTransport: UhidTransport? = null

    @Volatile
    private var mouseMoveLogCount = 0

    private val hidShellFallback = HidShellMouseFallback()
    private val geteventDiagMonitor = TouchGeteventDiagnosticMonitor(
        appContext,
        object : TouchGeteventDiagnosticMonitor.RawGestureCallbacks {
            override fun onRelativeMouseMove(dx: Float, dy: Float) {
                sendRelativeMouseMove(dx, dy)
            }

            override fun onMoveStarted() {
                PointerService.onRawTouchMoveStartedFromController()
            }

            override fun onMoveEnded() {
                PointerService.onRawTouchMoveEndedFromController()
            }

            override fun onLeftClick() {
                PointerService.triggerUhidMouseClickFromRawTouch(MotionEvent.BUTTON_PRIMARY)
            }

            override fun onRightClick() {
                PointerService.triggerUhidMouseClickFromRawTouch(MotionEvent.BUTTON_SECONDARY)
            }

            override fun onDragStarted(button: Int) {
                PointerService.onRawTouchDragStartedFromController(button)
            }

            override fun onDragEnded(button: Int) {
                PointerService.onRawTouchDragEndedFromController(button)
            }

            override fun onScroll(vScroll: Float) {
                sendMouseWheel(vScroll)
            }
        }
    )

    private val clientBinderToken = Binder()
    private val touchBatchLock = Any()
    private var touchRoutingJob: Job? = null
    private var touchLockHeartbeatJob: Job? = null

    @Volatile
    private var touchLockSessionId: Long = 0L

    @Volatile
    private var touchLockProcessorSessionId: Long = 0L

    @Volatile
    private var touchLockActiveInternal: Boolean = false

    @Volatile
    private var fallbackGeteventActiveInternal: Boolean = false

    private val touchForwardingInjector = TouchForwardingInjector()

    private val systemTouchLockProcessor = RawTouchGestureProcessor(
        appContext = appContext,
        hitTestMode = RawTouchGestureProcessor.SlotHitTestMode.DRIVE_CONTROLLER_DIRECTLY,
        callbacks = object : RawTouchGestureProcessor.Callbacks {
            override fun canEmitRawMouseMove(): Boolean {
                return ControllerStateController.isUhidMouseActive.value &&
                    ControllerStateController.isTouchLockGrabActive.value &&
                    PointerModeController.mode.value == PointerMode.MOUSE &&
                    PointerServiceController.isServiceRunning.value
            }

            override fun onRelativeMouseMove(dx: Float, dy: Float) {
                sendRelativeMouseMove(dx, dy)
            }

            override fun onMoveStarted() {
                PointerService.onRawTouchMoveStartedFromController()
            }

            override fun onMoveEnded() {
                PointerService.onRawTouchMoveEndedFromController()
            }

            override fun onLeftClick() {
                PointerService.triggerUhidMouseClickFromRawTouch(MotionEvent.BUTTON_PRIMARY)
            }

            override fun onRightClick() {
                PointerService.triggerUhidMouseClickFromRawTouch(MotionEvent.BUTTON_SECONDARY)
            }

            override fun onDragStarted(button: Int) {
                PointerService.onRawTouchDragStartedFromController(button)
            }

            override fun onDragEnded(button: Int) {
                PointerService.onRawTouchDragEndedFromController(button)
            }

            override fun onScroll(vScroll: Float) {
                sendMouseWheel(vScroll)
            }

            override fun onControllerButtonDown(config: ControllerButtonConfig) {
                onButtonPressed(config)
            }

            override fun onControllerButtonUp(buttonId: String, isCancel: Boolean) {
                onButtonReleased(buttonId, isCancel)
            }

            override fun onForwardedTouchActions(actions: List<ForwardedTouchOp>) {
                if (!touchLockActiveInternal) return
                touchForwardingInjector.enqueueBatch(actions)
            }

            override fun onCancelAllForwardedTouches(reason: String) {
                touchForwardingInjector.cancelAllActiveTouches(reason)
            }
        }
    )

    private val systemTouchLockCallback = object : ITouchGrabEventCallback.Stub() {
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
            if (!touchLockActiveInternal) return
            val procSession = touchLockProcessorSessionId
            synchronized(touchBatchLock) {
                if (!touchLockActiveInternal) return
                systemTouchLockProcessor.processRawTouchBatch(
                    sessionId = procSession,
                    slotsArr = slots,
                    trackingIds = trackingIds,
                    posX = posX,
                    posY = posY,
                    actions = fingerActions
                )
            }
        }

        override fun onTestLog(message: String?) {}

        override fun onTestCompleted(
            success: Boolean,
            releaseReason: String?,
            errorMessage: String?,
            screenRestored: Boolean
        ) {
            handleRemoteTouchLockCompleted("UserService", releaseReason, errorMessage, screenRestored)
        }
    }

    private val helperTouchLockCallbacks = object : UhidCoreEngine.TouchLockCallbacks {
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
            if (!touchLockActiveInternal) return false
            val procSession = touchLockProcessorSessionId
            synchronized(touchBatchLock) {
                if (!touchLockActiveInternal) return false
                systemTouchLockProcessor.processRawTouchBatch(
                    sessionId = procSession,
                    slotsArr = slots,
                    trackingIds = trackingIds,
                    posX = posX,
                    posY = posY,
                    actions = fingerActions
                )
            }
            return true
        }

        override fun onTouchLockCompleted(
            success: Boolean,
            releaseReason: String,
            errorMessage: String,
            screenRestored: Boolean
        ) {
            handleRemoteTouchLockCompleted("Helper", releaseReason, errorMessage, screenRestored)
        }
    }

    private fun handleRemoteTouchLockCompleted(
        sourceName: String,
        releaseReason: String?,
        errorMessage: String?,
        screenRestored: Boolean
    ) {
        val wasActive = touchLockActiveInternal
        if (wasActive) {
            Logger.log(
                "TouchLock",
                "Kunci sentuh dilepas oleh $sourceName: alasan=${releaseReason ?: "-"} | pulih=$screenRestored" +
                    if (!errorMessage.isNullOrBlank()) " | err=$errorMessage" else ""
            )
            scope.launch(lifecycleDispatcher) {
                if (touchLockActiveInternal) {
                    stopSystemTouchLockOnIo(callRemoteStop = false)
                    updateActiveInputModeLabelLocked()
                }
            }
        }
    }

    private var userServiceArgs: Shizuku.UserServiceArgs? = null
    private var serviceConnection: ServiceConnection? = null
    private var bindDeferred: CompletableDeferred<IControllerUhidService?>? = null
    private var fallbackScreenWidth = 1080
    private var fallbackScreenHeight = 2400

    fun updateScreenSize(width: Int, height: Int) {
        fallbackScreenWidth = width.coerceAtLeast(1)
        fallbackScreenHeight = height.coerceAtLeast(1)
    }

    fun setSystemMouseActive(active: Boolean) {
        ControllerConfigStore.ensureLoaded(appContext)
        var changed = false
        synchronized(stateLock) {
            if (isSystemMouseActive != active) {
                isSystemMouseActive = active
                changed = true
                if (!active) {
                    touchZoneMouseButtonsMask = 0
                    resetMouseMotionStateLocked()
                    mouseOpenAttemptedForSession = false
                } else {
                    mouseMoveLogCount = 0
                    mouseOpenAttemptedForSession = false
                }
            }
        }
        if (!active) {
            stopTouchLockImmediateSignals("system_mouse_inactive")
            ControllerStateController.setUhidMouseActive(false)
            fallbackGeteventActiveInternal = false
            geteventDiagMonitor.requestStopSignal()
        } else if (!isSessionSuspendedForEdit) {
            ensureTouchRoutingObserverStarted()
        }
        if (changed || (active && !isSessionSuspendedForEdit && !useUhidMouse && !mouseOpenAttemptedForSession)) {
            if (active) {
                Logger.log(
                    "Controller",
                    "Mouse Sistem aktif: sinkron koneksi UHID (metode=${ControllerConfigStore.uhidConnectionPreference.value.name}, " +
                        "shizukuSiap=${PointerModeController.isShizukuReady()}, controllerAktif=$isControllerActive)"
                )
            }
            scheduleLifecycleSync()
        }
    }

    fun ensureSystemMouseStarted() {
        ControllerConfigStore.ensureLoaded(appContext)
        synchronized(stateLock) {
            isSystemMouseActive = true
            if (!useUhidMouse) {
                mouseOpenAttemptedForSession = false
                mouseMoveLogCount = 0
            }
        }
        if (!isSessionSuspendedForEdit) {
            Logger.log(
                "Controller",
                "Memastikan Mouse Sistem UHID aktif (metode=${ControllerConfigStore.uhidConnectionPreference.value.name}, " +
                    "shizukuSiap=${PointerModeController.isShizukuReady()}, controllerAktif=$isControllerActive)"
            )
            ensureTouchRoutingObserverStarted()
            scheduleLifecycleSync()
        }
    }

    fun setEditModeSuspended(suspended: Boolean) {
        synchronized(stateLock) {
            if (isSessionSuspendedForEdit == suspended) return
            isSessionSuspendedForEdit = suspended
            if (suspended) {
                keyboardOpenAttemptedForSession = false
                mouseOpenAttemptedForSession = false
            } else {
                if (isSystemMouseActive) {
                    mouseOpenAttemptedForSession = false
                }
                if (isControllerActive) {
                    keyboardOpenAttemptedForSession = false
                }
            }
        }
        if (suspended) {
            stopTouchLockImmediateSignals("edit_mode")
            ControllerStateController.setUhidMouseActive(false)
            fallbackGeteventActiveInternal = false
            geteventDiagMonitor.requestStopSignal()
            releaseAllPressed()
        } else if (isSystemMouseActive) {
            ensureTouchRoutingObserverStarted()
        }
        scheduleLifecycleSync()
    }

    fun retryUhidIfNeeded() {
        val shouldRetry = synchronized(stateLock) {
            if (isSessionSuspendedForEdit) return
            var need = false
            if (isControllerActive && !useUhid) {
                keyboardOpenAttemptedForSession = false
                need = true
            }
            if (isSystemMouseActive && !useUhidMouse) {
                mouseOpenAttemptedForSession = false
                need = true
            }
            need
        }
        if (shouldRetry) {
            ensureTouchRoutingObserverStarted()
            scheduleLifecycleSync()
        }
    }

    fun activateController() {
        ControllerConfigStore.ensureLoaded(appContext)
        synchronized(stateLock) {
            if (isControllerActive && !isSessionSuspendedForEdit) return
            isSessionSuspendedForEdit = false
            isControllerActive = true
            keyboardOpenAttemptedForSession = false
        }

        if (!PointerModeController.isShizukuReady()) {
            ControllerStateController.setInputModeLabel("Aktif (Inject Cadangan)")
            Logger.log(
                "Controller",
                "UHID tidak dapat dipakai karena Shizuku belum berjalan atau belum diberi izin; memakai cadangan injectInputEvent."
            )
            scheduleLifecycleSync()
            return
        }

        if (uhidTransport == null) {
            ControllerStateController.setInputModeLabel("Menyiapkan UHID...")
        } else {
            updateActiveInputModeLabelLocked()
        }
        ensureTouchRoutingObserverStarted()
        scheduleLifecycleSync()
    }

    fun deactivateController() {
        synchronized(stateLock) {
            isControllerActive = false
            keyboardOpenAttemptedForSession = false
            controllerMouseButtonsMask = 0
        }
        releaseControllerOnlyInputs()
        scheduleLifecycleSync()
    }

    fun onConnectionPreferenceChanged() {
        scope.launch(lifecycleDispatcher) {
            uhidLifecycleMutex.withLock {
                stopSystemTouchLockOnIo(callRemoteStop = true, reason = "connection_mode_changed")
                fallbackGeteventActiveInternal = false
                geteventDiagMonitor.stop()
                unbindUhidServiceLockedInternal()
                synchronized(stateLock) {
                    keyboardOpenAttemptedForSession = false
                    mouseOpenAttemptedForSession = false
                }
            }
            syncUhidLifecycleOnIo()
        }
    }

    private fun scheduleLifecycleSync() {
        scope.launch(lifecycleDispatcher) {
            syncUhidLifecycleOnIo()
        }
    }

    private suspend fun syncUhidLifecycleOnIo() {
        uhidLifecycleMutex.withLock {
            val wantController = isControllerActive && !isSessionSuspendedForEdit
            val wantMouse = isSystemMouseActive && !isSessionSuspendedForEdit

            if (!wantController && !wantMouse) {
                touchRoutingJob?.cancel()
                touchRoutingJob = null
                stopSystemTouchLockOnIo(callRemoteStop = true, reason = "no_active_session")
                fallbackGeteventActiveInternal = false
                geteventDiagMonitor.stop()
                unbindUhidServiceLockedInternal()
                return
            }

            if (!PointerModeController.isShizukuReady()) {
                val shizukuPing = try { Shizuku.pingBinder() } catch (_: Throwable) { false }
                val shizukuPerm = try {
                    shizukuPing && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
                } catch (_: Throwable) { false }
                val pref = ControllerConfigStore.uhidConnectionPreference.value
                Logger.log(
                    "Controller",
                    "Sinkron UHID ditunda/dilewati: Shizuku belum siap (ping=$shizukuPing, izin=$shizukuPerm, metode=${pref.name}, mouseSistem=$wantMouse, controller=$wantController)"
                )
                if (pref == UhidConnectionPreference.HELPER) {
                    val reason = if (!shizukuPing) {
                        "Helper tidak dapat dijalankan: Shizuku belum berjalan."
                    } else {
                        "Helper tidak dapat dijalankan: izin Shizuku belum diberikan."
                    }
                    Logger.log("Helper", reason)
                    ControllerStateController.setHelperErrorMessage(reason)
                }
                if (useUhid) {
                    useUhid = false
                }
                if (useUhidMouse || useHidShellMouse) {
                    stopSystemTouchLockOnIo(callRemoteStop = true, reason = "shizuku_unavailable")
                    fallbackGeteventActiveInternal = false
                    geteventDiagMonitor.stop()
                    hidShellFallback.stop()
                    synchronized(stateLock) {
                        useUhidMouse = false
                        useHidShellMouse = false
                        touchZoneMouseButtonsMask = 0
                        resetMouseMotionStateLocked()
                    }
                    ControllerStateController.setUhidMouseActive(false)
                }
                if (uhidTransport != null) {
                    unbindUhidServiceLockedInternal()
                }
                if (wantController) {
                    ControllerStateController.setInputModeLabel("Aktif (Inject Cadangan)")
                }
                return
            }

            if (!wantController && useUhid) {
                useUhid = false
                val transport = uhidTransport
                if (transport != null) {
                    try {
                        transport.sendKeyReport(0, ByteArray(0))
                    } catch (_: Throwable) {}
                    transport.closeKeyboard()
                }
            }

            if (!wantMouse && (useUhidMouse || useHidShellMouse)) {
                stopSystemTouchLockOnIo(callRemoteStop = true, reason = "system_mouse_inactive")
                fallbackGeteventActiveInternal = false
                geteventDiagMonitor.stop()
                hidShellFallback.stop()
                val transport = uhidTransport
                synchronized(stateLock) {
                    useUhidMouse = false
                    useHidShellMouse = false
                    touchZoneMouseButtonsMask = 0
                    resetMouseMotionStateLocked()
                }
                ControllerStateController.setUhidMouseActive(false)
                if (transport != null) {
                    try {
                        transport.sendMouseReport(controllerMouseButtonsMask, 0, 0, 0)
                    } catch (_: Throwable) {}
                    transport.closeMouse()
                }
            }

            val needConnect =
                (wantController && !useUhid && !keyboardOpenAttemptedForSession) ||
                    (wantMouse && !useUhidMouse && !mouseOpenAttemptedForSession)

            if (needConnect) {
                val existingAlive = uhidTransport?.isAlive() == true
                if (!existingAlive) {
                    val connected = connectUhidTransportWithPreference()
                    val stillWantController = isControllerActive && !isSessionSuspendedForEdit
                    val stillWantMouse = isSystemMouseActive && !isSessionSuspendedForEdit
                    if (!stillWantController && !stillWantMouse) {
                        unbindUhidServiceLockedInternal()
                        return
                    }
                    if (connected == null) {
                        if (stillWantController) {
                            keyboardOpenAttemptedForSession = true
                        }
                        if (stillWantMouse && !useUhidMouse) {
                            mouseOpenAttemptedForSession = true
                            val hidStarted = hidShellFallback.start(UhidCoreEngine.MOUSE_REPORT_DESCRIPTOR)
                            if (!isSystemMouseActive || isSessionSuspendedForEdit) {
                                hidShellFallback.stop()
                                return
                            }
                            synchronized(stateLock) {
                                useHidShellMouse = hidStarted
                                useUhidMouse = hidStarted
                            }
                            ControllerStateController.setUhidMouseActive(hidStarted)
                            if (hidStarted) {
                                Logger.log(
                                    "Controller",
                                    "UHID UserService/Helper gagal; mouse virtual aktif lewat cadangan /system/bin/hid (mode kamera relatif)."
                                )
                                scope.launch(lifecycleDispatcher) {
                                    delay(350L)
                                    if (isSystemMouseActive && !isSessionSuspendedForEdit) {
                                        logInputDevicesDiagnostics(null)
                                    }
                                }
                            } else {
                                geteventDiagMonitor.stop()
                                Logger.log(
                                    "Controller",
                                    "UHID gagal: UserService/Helper gagal dan cadangan /system/bin/hid gagal."
                                )
                                if (ControllerConfigStore.uhidConnectionPreference.value == UhidConnectionPreference.HELPER) {
                                    logInputDevicesDiagnostics(null)
                                }
                            }
                        }
                        updateActiveInputModeLabelLocked()
                        return
                    }
                }
            }

            val bound = uhidTransport
            val finalWantController = isControllerActive && !isSessionSuspendedForEdit
            val finalWantMouse = isSystemMouseActive && !isSessionSuspendedForEdit
            if (!finalWantController && !finalWantMouse) {
                unbindUhidServiceLockedInternal()
                return
            }

            var openedAnyNewDevice = false
            var kbdNewlyOpened = false
            var mouseNewlyOpened = false
            var helperHadDeviceError = false

            if (finalWantController && !useUhid && !keyboardOpenAttemptedForSession && bound != null) {
                keyboardOpenAttemptedForSession = true
                val kbdOpened = try {
                    bound.openKeyboard()
                } catch (t: Throwable) {
                    val trace = UhidCoreEngine.formatShortStackTrace(t)
                    Logger.log(
                        "Controller",
                        "Tahap 3/4: openKeyboard gagal ($trace); keyboard memakai cadangan injectInputEvent."
                    )
                    if (bound.method == UhidActiveMethod.HELPER) {
                        Logger.log("Helper", "Error openKeyboard: $trace")
                    }
                    false
                }
                val kbdErr = if (!kbdOpened) readLastErrorSafe(bound, "openKeyboard mengembalikan false") else ""
                if (isControllerActive && !isSessionSuspendedForEdit) {
                    useUhid = kbdOpened
                    if (kbdOpened) {
                        kbdNewlyOpened = true
                        openedAnyNewDevice = true
                        Logger.log(
                            "Controller",
                            "Perangkat keyboard virtual UHID aktif via ${methodLabel(bound.method)}."
                        )
                        syncPressedKeyboardStateLocked()
                    } else {
                        Logger.log(
                            "Controller",
                            "Keyboard UHID gagal dibuka ($kbdErr); keyboard memakai cadangan injectInputEvent."
                        )
                        if (bound.method == UhidActiveMethod.HELPER) {
                            helperHadDeviceError = true
                            Logger.log("Helper", "Gagal buka /dev/uhid atau buat keyboard: $kbdErr")
                            ControllerStateController.setHelperErrorMessage("Helper gagal membuat keyboard UHID: $kbdErr")
                        }
                    }
                } else if (kbdOpened) {
                    bound.closeKeyboard()
                }
            }

            if (finalWantMouse && !useUhidMouse && !mouseOpenAttemptedForSession) {
                mouseOpenAttemptedForSession = true
                val mouseOpened = if (bound != null) {
                    try {
                        bound.openMouse()
                    } catch (t: Throwable) {
                        val trace = UhidCoreEngine.formatShortStackTrace(t)
                        Logger.log(
                            "Controller",
                            "Tahap 3/4: openMouse gagal ($trace)."
                        )
                        if (bound.method == UhidActiveMethod.HELPER) {
                            Logger.log("Helper", "Error openMouse: $trace")
                        }
                        false
                    }
                } else {
                    false
                }
                val mouseErr = if (!mouseOpened && bound != null) {
                    readLastErrorSafe(bound, "openMouse mengembalikan false")
                } else {
                    ""
                }
                val mouseDiag = bound?.getMouseDebugInfo() ?: "bound=null"
                Logger.log(
                    "Controller",
                    "Tahap 3/4: buka /dev/uhid mouse (${bound?.let { methodLabel(it.method) } ?: "none"}) -> mouse=$mouseOpened (err=${mouseErr.ifBlank { "none" }}) | $mouseDiag"
                )
                if (!mouseOpened && bound?.method == UhidActiveMethod.HELPER) {
                    helperHadDeviceError = true
                    Logger.log("Helper", "Gagal buka /dev/uhid atau buat mouse: $mouseErr | $mouseDiag")
                    ControllerStateController.setHelperErrorMessage("Helper gagal membuat mouse UHID: $mouseErr")
                }

                if (!isSystemMouseActive || isSessionSuspendedForEdit) {
                    if (mouseOpened && bound != null) {
                        bound.closeMouse()
                    }
                } else {
                    var hidStarted = false
                    if (!mouseOpened) {
                        hidStarted = hidShellFallback.start(UhidCoreEngine.MOUSE_REPORT_DESCRIPTOR)
                    }
                    if (!isSystemMouseActive || isSessionSuspendedForEdit) {
                        if (hidStarted) hidShellFallback.stop()
                    } else {
                        synchronized(stateLock) {
                            useHidShellMouse = !mouseOpened && hidStarted
                            useUhidMouse = mouseOpened || useHidShellMouse
                        }
                        ControllerStateController.setUhidMouseActive(useUhidMouse)
                        if (mouseOpened && bound != null) {
                            mouseNewlyOpened = true
                            openedAnyNewDevice = true
                            Logger.log(
                                "Controller",
                                "Perangkat mouse virtual UHID aktif via ${methodLabel(bound.method)} (mode kamera relatif)."
                            )
                        } else if (useHidShellMouse) {
                            openedAnyNewDevice = true
                            Logger.log(
                                "Controller",
                                "Mouse UHID gagal dibuka ($mouseErr); mouse virtual aktif via cadangan /system/bin/hid."
                            )
                        } else {
                            fallbackGeteventActiveInternal = false
                            geteventDiagMonitor.stop()
                            Logger.log(
                                "Controller",
                                "Mouse UHID & cadangan /system/bin/hid gagal ($mouseErr)."
                            )
                        }
                    }
                }
            }

            if (!useUhid && !useUhidMouse && uhidTransport != null) {
                if (useHidShellMouse) {
                    unbindUhidServiceInternalPreserveHidShell()
                } else {
                    unbindUhidServiceLockedInternal()
                }
            } else if (!useUhid && useHidShellMouse && uhidTransport != null) {
                unbindUhidServiceInternalPreserveHidShell()
            }

            updateActiveInputModeLabelLocked()

            if ((openedAnyNewDevice && (kbdNewlyOpened || mouseNewlyOpened || useHidShellMouse)) || helperHadDeviceError) {
                val diagTransport = if (kbdNewlyOpened || mouseNewlyOpened || helperHadDeviceError) bound else null
                scope.launch(lifecycleDispatcher) {
                    delay(350L)
                    if (!isSessionSuspendedForEdit && (isControllerActive || isSystemMouseActive)) {
                        logInputDevicesDiagnostics(diagTransport)
                    }
                }
            }
        }
    }

    fun releaseTouchLockAndInputsOnSafetyStop() {
        stopTouchLockImmediateSignals("shake_stop")
        fallbackGeteventActiveInternal = false
        geteventDiagMonitor.requestStopSignal()
        val transport = uhidTransport
        if (transport != null) {
            Thread({
                transport.stopSystemTouchLock("shake_stop")
            }, "TouchLockShakeRelease").apply {
                isDaemon = true
                start()
            }
        }
        releaseAllPressed()
        updateActiveInputModeLabelLocked()
    }

    fun releaseTouchLockOnlyOnPointerStop() {
        val wasActive = touchLockActiveInternal
        stopTouchLockImmediateSignals("pointer_stopped")
        fallbackGeteventActiveInternal = false
        geteventDiagMonitor.requestStopSignal()
        val transport = uhidTransport
        if (wasActive && transport != null) {
            Thread({
                transport.stopSystemTouchLock("pointer_stopped")
            }, "TouchLockPointerStopRelease").apply {
                isDaemon = true
                start()
            }
        }
        updateActiveInputModeLabelLocked()
    }

    fun destroy() {
        deactivateController()
        setSystemMouseActive(false)
        geteventDiagMonitor.stop()
        touchForwardingInjector.shutdown("controller_service_destroy")
        scope.cancel()
        inputExecutor.shutdown()
    }

    private fun stopTouchLockImmediateSignals(reason: String) {
        touchLockSessionId++
        touchLockActiveInternal = false
        touchLockHeartbeatJob?.cancel()
        touchLockHeartbeatJob = null
        ControllerStateController.setTouchLockGrabActive(false)
        systemTouchLockProcessor.bumpSessionId()
        systemTouchLockProcessor.stopSession()
        touchForwardingInjector.cancelAllActiveTouches(reason)
    }

    private fun ensureTouchRoutingObserverStarted() {
        if (touchRoutingJob?.isActive == true) return
        startTouchRoutingObserver()
    }

    private fun startTouchRoutingObserver() {
        touchRoutingJob?.cancel()
        touchRoutingJob = scope.launch(lifecycleDispatcher) {
            combine(
                ControllerStateController.isUhidMouseActive,
                PointerModeController.appMode,
                PointerServiceController.isServiceRunning,
                ControllerConfigStore.systemTouchLockEnabled
            ) { values ->
                val uhidActive = values[0] as Boolean
                val appMode = values[1] as PointerAppMode
                val pointerRunning = values[2] as Boolean
                val lockSettingOn = values[3] as Boolean
                Triple(
                    appMode == PointerAppMode.SYSTEM_MOUSE && uhidActive,
                    pointerRunning,
                    lockSettingOn
                )
            }.collect { (systemUhidEligible, pointerRunning, lockSettingOn) ->
                if (isSessionSuspendedForEdit || !isSystemMouseActive || !useUhidMouse || !systemUhidEligible) {
                    if (touchLockActiveInternal) {
                        stopSystemTouchLockOnIo(callRemoteStop = true, reason = "routing_inactive")
                    }
                    if (fallbackGeteventActiveInternal) {
                        fallbackGeteventActiveInternal = false
                        geteventDiagMonitor.stop()
                    }
                    updateActiveInputModeLabelLocked()
                    return@collect
                }

                val transport = uhidTransport
                val wantTouchLock = lockSettingOn && pointerRunning && (transport != null) && !useHidShellMouse
                if (wantTouchLock) {
                    if (fallbackGeteventActiveInternal) {
                        fallbackGeteventActiveInternal = false
                        geteventDiagMonitor.stop()
                    }
                    if (!touchLockActiveInternal) {
                        val started = startSystemTouchLockOnIo(transport!!)
                        if (!started && isSystemMouseActive && !isSessionSuspendedForEdit && !fallbackGeteventActiveInternal) {
                            fallbackGeteventActiveInternal = true
                            geteventDiagMonitor.start()
                        }
                    }
                    updateActiveInputModeLabelLocked()
                } else {
                    if (touchLockActiveInternal) {
                        val stopReason = when {
                            !lockSettingOn -> "toggle_off"
                            !pointerRunning -> "pointer_stopped"
                            else -> "uhid_unavailable"
                        }
                        stopSystemTouchLockOnIo(callRemoteStop = true, reason = stopReason)
                    }
                    val wantFallbackGetevent = !lockSettingOn && pointerRunning
                    if (wantFallbackGetevent && !fallbackGeteventActiveInternal) {
                        fallbackGeteventActiveInternal = true
                        geteventDiagMonitor.start()
                    } else if (!wantFallbackGetevent && fallbackGeteventActiveInternal) {
                        fallbackGeteventActiveInternal = false
                        geteventDiagMonitor.stop()
                    }
                    updateActiveInputModeLabelLocked()
                }
            }
        }
    }

    private fun startSystemTouchLockOnIo(transport: UhidTransport): Boolean {
        val localSessionId = ++touchLockSessionId
        val started = try {
            transport.startSystemTouchLock(clientBinderToken, systemTouchLockCallback)
        } catch (t: Throwable) {
            Logger.log("TouchLock", "Gagal startSystemTouchLock (${methodLabel(transport.method)}): ${t.message}")
            false
        }
        if (!started || !isSystemMouseActive || isSessionSuspendedForEdit || localSessionId != touchLockSessionId) {
            if (started) {
                transport.stopSystemTouchLock("cancelled_during_start")
            }
            val err = readLastErrorSafe(transport, "Gagal mengaktifkan kunci sentuh EVIOCGRAB")
            Logger.log("TouchLock", "Kunci sentuh gagal diaktifkan ($err); memakai jalur getevent standar.")
            return false
        }

        val absRange = try {
            transport.getSystemTouchLockAbsRange()
        } catch (_: Throwable) {
            null
        }
        touchLockProcessorSessionId = systemTouchLockProcessor.startSession()
        systemTouchLockProcessor.setRawRangeArray(absRange)
        touchLockActiveInternal = true
        ControllerStateController.setTouchLockGrabActive(true)

        touchLockHeartbeatJob?.cancel()
        touchLockHeartbeatJob = scope.launch(ioDispatcher) {
            while (isActive && touchLockActiveInternal && localSessionId == touchLockSessionId) {
                try {
                    uhidTransport?.sendSystemTouchLockHeartbeat()
                } catch (_: Throwable) {
                    break
                }
                delay(800L)
            }
        }

        Logger.log(
            "TouchLock",
            "Kunci sentuh sistem AKTIF via ${methodLabel(transport.method)} (JNI EVIOCGRAB, tanpa TouchZone) | " +
                "fwdKb=${ControllerConfigStore.systemTouchLockForwardKeyboard.value} | " +
                "fwdTepi=${ControllerConfigStore.systemTouchLockForwardEdges.value}(${ControllerConfigStore.systemTouchLockEdgeWidthDp.value}dp) | " +
                systemTouchLockProcessor.getRawRangeSummary()
        )
        return true
    }

    private fun stopSystemTouchLockOnIo(
        callRemoteStop: Boolean,
        reason: String = "stopped"
    ) {
        val wasActive = touchLockActiveInternal
        stopTouchLockImmediateSignals(reason)
        if (callRemoteStop) {
            try {
                uhidTransport?.stopSystemTouchLock(reason)
            } catch (_: Throwable) {}
        }
        if (wasActive) {
            Logger.log("TouchLock", "Kunci sentuh sistem DILEPAS ($reason)")
        }
    }

    fun onButtonPressed(button: ControllerButtonConfig) {
        if (button.actionType == ControllerActionType.EDIT ||
            button.actionType == ControllerActionType.HIDE
        ) {
            synchronized(stateLock) {
                if (!isControllerActive || ControllerStateController.isEditMode.value) return
                pressedActionButtons[button.id] = button.actionType
            }
            return
        }

        val now = SystemClock.uptimeMillis()
        var shouldActivateCommand = false
        var latchedIdsSnapshot: Set<String>? = null

        synchronized(stateLock) {
            if (!isControllerActive || ControllerStateController.isEditMode.value) return

            val buttonEnabled = button.isButtonModeEnabled()
            val leverEnabled = button.isLeverModeEnabled()
            val alreadyLatched = latchedLeverButtons.containsKey(button.id)

            val intent = when {
                !leverEnabled -> {
                    lastShortTapUpTimeMs.remove(button.id)
                    ButtonPressIntent.NORMAL_BUTTON
                }
                alreadyLatched -> {
                    lastShortTapUpTimeMs.remove(button.id)
                    ButtonPressIntent.LEVER_TURN_OFF
                }
                !buttonEnabled -> {
                    lastShortTapUpTimeMs.remove(button.id)
                    ButtonPressIntent.LEVER_TURN_ON
                }
                else -> {
                    val prevTapUp = lastShortTapUpTimeMs.remove(button.id)
                    val gapMs = if (prevTapUp != null) (now - prevTapUp) else Long.MAX_VALUE
                    if (prevTapUp != null && gapMs in 0L..button.leverDoubleTapMs.toLong()) {
                        ButtonPressIntent.LEVER_TURN_ON
                    } else {
                        ButtonPressIntent.NORMAL_BUTTON
                    }
                }
            }

            activeButtonPresses[button.id] = ActiveButtonPress(
                config = button,
                downTimeMs = now,
                intent = intent
            )

            if (intent == ButtonPressIntent.LEVER_TURN_ON) {
                latchedLeverButtons[button.id] = button
                latchedIdsSnapshot = latchedLeverButtons.keys.toSet()
            }

            if (intent != ButtonPressIntent.LEVER_TURN_OFF) {
                shouldActivateCommand = true
            }
        }

        latchedIdsSnapshot?.let { ControllerStateController.setLatchedButtonIds(it) }

        if (shouldActivateCommand) {
            activateCommandForButton(button)
        }
    }

    fun onButtonReleased(buttonId: String, isCancel: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        var triggerActionType: ControllerActionType? = null
        var shouldDeactivateCommand = false
        var latchedIdsSnapshot: Set<String>? = null

        synchronized(stateLock) {
            val removedAction = pressedActionButtons.remove(buttonId)
            if (removedAction != null &&
                !isCancel &&
                isControllerActive &&
                !ControllerStateController.isEditMode.value
            ) {
                triggerActionType = removedAction
            }

            val activePress = activeButtonPresses.remove(buttonId)
            if (activePress != null) {
                when (activePress.intent) {
                    ButtonPressIntent.NORMAL_BUTTON -> {
                        shouldDeactivateCommand = true
                        val cfg = activePress.config
                        if (!isCancel &&
                            cfg.isButtonModeEnabled() &&
                            cfg.isLeverModeEnabled() &&
                            !latchedLeverButtons.containsKey(buttonId)
                        ) {
                            val pressDurationMs = (now - activePress.downTimeMs).coerceAtLeast(0L)
                            val maxFirstTapMs = maxOf(400L, cfg.leverDoubleTapMs.toLong())
                            if (pressDurationMs <= maxFirstTapMs) {
                                lastShortTapUpTimeMs[buttonId] = now
                            } else {
                                lastShortTapUpTimeMs.remove(buttonId)
                            }
                        } else {
                            lastShortTapUpTimeMs.remove(buttonId)
                        }
                    }
                    ButtonPressIntent.LEVER_TURN_ON -> {
                        if (isCancel) {
                            if (latchedLeverButtons.remove(buttonId) != null) {
                                latchedIdsSnapshot = latchedLeverButtons.keys.toSet()
                            }
                            shouldDeactivateCommand = true
                        } else {
                            latchedLeverButtons[buttonId] = activePress.config
                            latchedIdsSnapshot = latchedLeverButtons.keys.toSet()
                            shouldDeactivateCommand = false
                        }
                    }
                    ButtonPressIntent.LEVER_TURN_OFF -> {
                        if (latchedLeverButtons.remove(buttonId) != null) {
                            latchedIdsSnapshot = latchedLeverButtons.keys.toSet()
                        }
                        shouldDeactivateCommand = true
                    }
                }
            } else {
                if (latchedLeverButtons.remove(buttonId) != null) {
                    latchedIdsSnapshot = latchedLeverButtons.keys.toSet()
                    shouldDeactivateCommand = true
                } else if (pressedMouseButtons.containsKey(buttonId) ||
                    pressedKeyboardButtons.containsKey(buttonId)
                ) {
                    shouldDeactivateCommand = true
                }
            }
        }

        latchedIdsSnapshot?.let { ControllerStateController.setLatchedButtonIds(it) }

        if (shouldDeactivateCommand) {
            deactivateCommandForButton(buttonId)
        }

        when (triggerActionType) {
            ControllerActionType.EDIT -> {
                mainHandler.post {
                    ControllerService.enterEditMode(appContext)
                }
            }
            ControllerActionType.HIDE -> {
                mainHandler.post {
                    ControllerService.toggleControllerHidden(appContext)
                }
            }
            else -> Unit
        }
    }

    private fun activateCommandForButton(button: ControllerButtonConfig) {
        when (button.actionType) {
            ControllerActionType.MOUSE_LEFT -> {
                var shouldPressDown = false
                synchronized(stateLock) {
                    if (!isControllerActive) return
                    val alreadyHeld = pressedMouseButtons.values.contains(MotionEvent.BUTTON_PRIMARY)
                    pressedMouseButtons[button.id] = MotionEvent.BUTTON_PRIMARY
                    shouldPressDown = !alreadyHeld
                }
                if (shouldPressDown) {
                    dispatchMouseButtonDown(MotionEvent.BUTTON_PRIMARY)
                }
            }

            ControllerActionType.MOUSE_RIGHT -> {
                var shouldPressDown = false
                synchronized(stateLock) {
                    if (!isControllerActive) return
                    val alreadyHeld = pressedMouseButtons.values.contains(MotionEvent.BUTTON_SECONDARY)
                    pressedMouseButtons[button.id] = MotionEvent.BUTTON_SECONDARY
                    shouldPressDown = !alreadyHeld
                }
                if (shouldPressDown) {
                    dispatchMouseButtonDown(MotionEvent.BUTTON_SECONDARY)
                }
            }

            ControllerActionType.KEYBOARD -> {
                synchronized(stateLock) {
                    if (!isControllerActive) return
                    pressedKeyboardButtons[button.id] = button
                }
                scope.launch(ioDispatcher) {
                    syncPressedKeyboardStateLocked()
                }
            }

            ControllerActionType.EDIT,
            ControllerActionType.HIDE -> Unit
        }
    }

    private fun deactivateCommandForButton(buttonId: String) {
        var releaseMouseButton: Int? = null
        var hadKeyboard = false

        synchronized(stateLock) {
            val removedMouse = pressedMouseButtons.remove(buttonId)
            if (removedMouse != null && !pressedMouseButtons.values.contains(removedMouse)) {
                releaseMouseButton = removedMouse
            }
            if (pressedKeyboardButtons.remove(buttonId) != null) {
                hadKeyboard = true
            }
        }

        releaseMouseButton?.let { btn ->
            dispatchMouseButtonUp(btn)
        }
        if (hadKeyboard) {
            scope.launch(ioDispatcher) {
                syncPressedKeyboardStateLocked()
            }
        }
    }

    fun onJoystickDirectionChanged(joystickId: String, direction: JoystickDirection) {
        val nextKeys = direction.toKeyCodes()
        var changed = false
        synchronized(stateLock) {
            if (!isControllerActive) return
            val prevKeys = pressedJoystickKeys[joystickId] ?: emptySet()
            if (nextKeys.isEmpty()) {
                if (pressedJoystickKeys.remove(joystickId) != null) {
                    changed = true
                }
            } else if (prevKeys != nextKeys) {
                pressedJoystickKeys[joystickId] = nextKeys
                changed = true
            }
        }
        if (changed) {
            scope.launch(ioDispatcher) {
                syncPressedKeyboardStateLocked()
            }
        }
    }

    fun releaseJoystick(joystickId: String) {
        var changed = false
        synchronized(stateLock) {
            if (pressedJoystickKeys.remove(joystickId) != null) {
                changed = true
            }
        }
        if (changed) {
            scope.launch(ioDispatcher) {
                syncPressedKeyboardStateLocked()
            }
        }
    }

    fun releaseAllJoystickKeys() {
        var changed = false
        synchronized(stateLock) {
            if (pressedJoystickKeys.isNotEmpty()) {
                pressedJoystickKeys.clear()
                changed = true
            }
        }
        if (changed) {
            scope.launch(ioDispatcher) {
                syncPressedKeyboardStateLocked()
            }
        }
    }

    fun sendRelativeMouseMove(dx: Float, dy: Float) {
        val sens = ControllerConfigStore.cameraSensitivity.value
        val scaledDx = dx * sens
        val scaledDy = dy * sens
        if (scaledDx == 0f && scaledDy == 0f) return

        val shouldSchedule: Boolean
        synchronized(stateLock) {
            if (isSessionSuspendedForEdit || !isSystemMouseActive || !useUhidMouse) return
            pendingMoveDx += scaledDx
            pendingMoveDy += scaledDy
            shouldSchedule = !moveFlushScheduled
            if (shouldSchedule) {
                moveFlushScheduled = true
            }
        }
        if (shouldSchedule) {
            scope.launch(ioDispatcher) {
                flushRelativeMouseMoveOnIo()
            }
        }
    }

    private fun flushRelativeMouseMoveOnIo() {
        val stepX: Int
        val stepY: Int
        val buttonsMask: Int
        synchronized(stateLock) {
            moveFlushScheduled = false
            if (isSessionSuspendedForEdit || !isSystemMouseActive || !useUhidMouse) {
                pendingMoveDx = 0f
                pendingMoveDy = 0f
                remainderX = 0f
                remainderY = 0f
                return
            }
            val totalX = pendingMoveDx + remainderX
            val totalY = pendingMoveDy + remainderY
            pendingMoveDx = 0f
            pendingMoveDy = 0f
            stepX = totalX.toInt()
            stepY = totalY.toInt()
            remainderX = totalX - stepX
            remainderY = totalY - stepY
            buttonsMask = controllerMouseButtonsMask or touchZoneMouseButtonsMask
        }
        if (stepX != 0 || stepY != 0) {
            sendMouseReportOnIo(buttonsMask, stepX, stepY, 0)
        }
    }

    fun setTouchMouseButton(button: Int, down: Boolean) {
        val bit = buttonToHidMask(button)
        if (bit == 0) return
        val combinedMask: Int
        synchronized(stateLock) {
            if (down && (isSessionSuspendedForEdit || !isSystemMouseActive || !useUhidMouse)) return
            if (!down && !useUhidMouse) {
                touchZoneMouseButtonsMask = touchZoneMouseButtonsMask and bit.inv()
                return
            }
            touchZoneMouseButtonsMask = if (down) {
                touchZoneMouseButtonsMask or bit
            } else {
                touchZoneMouseButtonsMask and bit.inv()
            }
            combinedMask = controllerMouseButtonsMask or touchZoneMouseButtonsMask
        }
        scope.launch(ioDispatcher) {
            sendMouseReportOnIo(combinedMask, 0, 0, 0)
        }
    }

    suspend fun sendTouchMouseButtonBlocking(button: Int, down: Boolean): Boolean {
        val bit = buttonToHidMask(button)
        if (bit == 0) return false
        val combinedMask: Int
        synchronized(stateLock) {
            if (!down) {
                touchZoneMouseButtonsMask = touchZoneMouseButtonsMask and bit.inv()
            } else if (isSessionSuspendedForEdit || !isSystemMouseActive || !useUhidMouse) {
                return false
            } else {
                touchZoneMouseButtonsMask = touchZoneMouseButtonsMask or bit
            }
            if (!useUhidMouse) return false
            combinedMask = controllerMouseButtonsMask or touchZoneMouseButtonsMask
        }
        return withContext(ioDispatcher) {
            sendMouseReportOnIo(combinedMask, 0, 0, 0)
        }
    }

    fun sendMouseWheel(vScroll: Float) {
        if (vScroll == 0f) return
        val stepWheel: Int
        val combinedMask: Int
        synchronized(stateLock) {
            if (isSessionSuspendedForEdit || !isSystemMouseActive || !useUhidMouse) return
            val totalWheel = remainderWheel + vScroll
            stepWheel = totalWheel.toInt()
            remainderWheel = totalWheel - stepWheel
            combinedMask = controllerMouseButtonsMask or touchZoneMouseButtonsMask
        }
        if (stepWheel != 0) {
            scope.launch(ioDispatcher) {
                sendMouseReportOnIo(combinedMask, 0, 0, stepWheel)
            }
        }
    }

    fun releaseControllerOnlyInputs() {
        val mouseButtonsToRelease: List<Int>
        synchronized(stateLock) {
            mouseButtonsToRelease = pressedMouseButtons.values.distinct()
            pressedMouseButtons.clear()
            pressedKeyboardButtons.clear()
            pressedJoystickKeys.clear()
            pressedActionButtons.clear()
            activeButtonPresses.clear()
            latchedLeverButtons.clear()
            lastShortTapUpTimeMs.clear()
            controllerMouseButtonsMask = 0
        }
        ControllerStateController.setLatchedButtonIds(emptySet())

        if (!useUhidMouse) {
            for (btn in mouseButtonsToRelease) {
                dispatchMouseButtonUp(btn)
            }
        }

        scope.launch(ioDispatcher) {
            releaseKeyboardAndControllerMouseOnIo()
        }
    }

    private fun releaseKeyboardAndControllerMouseOnIo() {
        val transport = uhidTransport
        if (useUhid && transport != null) {
            try {
                transport.sendKeyReport(0, ByteArray(0))
            } catch (_: Throwable) {}
        }
        if (useUhidMouse) {
            val mask = synchronized(stateLock) { controllerMouseButtonsMask or touchZoneMouseButtonsMask }
            if (useHidShellMouse) {
                hidShellFallback.sendReport(mask, 0, 0, 0)
            } else if (transport != null) {
                try {
                    transport.sendMouseReport(mask, 0, 0, 0)
                } catch (_: Throwable) {}
            }
        }

        val keysToRelease: List<Int>
        synchronized(stateLock) {
            keysToRelease = heldFallbackKeyDownTimes.keys.toList()
        }
        if (keysToRelease.isNotEmpty()) {
            val nonModifiers = keysToRelease.filter { !isModifierKeyCode(it) }
            val modifiers = keysToRelease.filter { isModifierKeyCode(it) }
            for (k in nonModifiers + modifiers) {
                injectKeyAction(k, KeyEvent.ACTION_UP)
            }
            synchronized(stateLock) {
                heldFallbackKeyDownTimes.clear()
            }
        }
    }

    fun releaseAllPressed() {
        val mouseButtonsToRelease: List<Int>
        synchronized(stateLock) {
            mouseButtonsToRelease = pressedMouseButtons.values.distinct()
            pressedMouseButtons.clear()
            pressedKeyboardButtons.clear()
            pressedJoystickKeys.clear()
            pressedActionButtons.clear()
            activeButtonPresses.clear()
            latchedLeverButtons.clear()
            lastShortTapUpTimeMs.clear()
            controllerMouseButtonsMask = 0
            touchZoneMouseButtonsMask = 0
            resetMouseMotionStateLocked()
        }
        ControllerStateController.setLatchedButtonIds(emptySet())

        if (!useUhidMouse) {
            for (btn in mouseButtonsToRelease) {
                dispatchMouseButtonUp(btn)
            }
        }

        scope.launch(ioDispatcher) {
            releaseAllKeyboardAndMouseInputsOnIo()
        }
    }

    private fun releaseAllKeyboardAndMouseInputsOnIo() {
        val transport = uhidTransport
        if (useUhid && transport != null) {
            try {
                transport.sendKeyReport(0, ByteArray(0))
            } catch (_: Throwable) {}
        }
        if (useUhidMouse) {
            if (useHidShellMouse) {
                hidShellFallback.sendReport(0, 0, 0, 0)
            } else if (transport != null) {
                try {
                    transport.sendMouseReport(0, 0, 0, 0)
                } catch (_: Throwable) {}
            }
        }

        val keysToRelease: List<Int>
        synchronized(stateLock) {
            keysToRelease = heldFallbackKeyDownTimes.keys.toList()
        }
        if (keysToRelease.isNotEmpty()) {
            val nonModifiers = keysToRelease.filter { !isModifierKeyCode(it) }
            val modifiers = keysToRelease.filter { isModifierKeyCode(it) }
            for (k in nonModifiers + modifiers) {
                injectKeyAction(k, KeyEvent.ACTION_UP)
            }
            synchronized(stateLock) {
                heldFallbackKeyDownTimes.clear()
            }
        }
    }

    private fun sendMouseReportOnIo(buttonsMask: Int, dx: Int, dy: Int, wheel: Int): Boolean {
        if (!useUhidMouse) return false

        if (useHidShellMouse) {
            val sentShell = hidShellFallback.sendReport(buttonsMask, dx, dy, wheel)
            if (sentShell) {
                if ((dx != 0 || dy != 0) && mouseMoveLogCount < 3) {
                    mouseMoveLogCount++
                    Logger.log(
                        "Controller",
                        "Mouse HID Shell delta terkirim #$mouseMoveLogCount: mask=$buttonsMask dx=$dx dy=$dy wheel=$wheel"
                    )
                }
                return true
            }
            synchronized(stateLock) {
                useHidShellMouse = false
                useUhidMouse = false
                resetMouseMotionStateLocked()
            }
            ControllerStateController.setUhidMouseActive(false)
            updateActiveInputModeLabelLocked()
            return false
        }

        val transport = uhidTransport ?: return false

        val sent = try {
            transport.sendMouseReport(buttonsMask, dx, dy, wheel)
        } catch (t: Throwable) {
            Logger.log(
                "Controller",
                "Mouse UHID sendMouseReport gagal (${t.message}); beralih ke metode mouse standar."
            )
            false
        }
        if (sent) {
            if ((dx != 0 || dy != 0) && mouseMoveLogCount < 3) {
                mouseMoveLogCount++
                Logger.log(
                    "Controller",
                    "Mouse UHID delta terkirim #$mouseMoveLogCount: mask=$buttonsMask dx=$dx dy=$dy wheel=$wheel"
                )
            }
            return true
        }

        val err = readLastErrorSafe(transport, "")
        if (err.isNotBlank()) {
            Logger.log("Controller", "Mouse UHID error ($err); beralih ke metode mouse standar.")
        }
        synchronized(stateLock) {
            useUhidMouse = false
            resetMouseMotionStateLocked()
        }
        ControllerStateController.setUhidMouseActive(false)
        updateActiveInputModeLabelLocked()
        return false
    }

    private fun resetMouseMotionStateLocked() {
        controllerMouseButtonsMask = 0
        touchZoneMouseButtonsMask = 0
        pendingMoveDx = 0f
        pendingMoveDy = 0f
        moveFlushScheduled = false
        remainderX = 0f
        remainderY = 0f
        remainderWheel = 0f
    }

    private fun buttonToHidMask(button: Int): Int {
        return when (button) {
            MotionEvent.BUTTON_PRIMARY -> 0x01
            MotionEvent.BUTTON_SECONDARY -> 0x02
            MotionEvent.BUTTON_TERTIARY -> 0x04
            else -> 0
        }
    }

    fun refreshInputModeLabel() {
        updateActiveInputModeLabelLocked()
    }

    private fun updateActiveInputModeLabelLocked() {
        if (!isControllerActive) return
        val touchLocked = ControllerStateController.isTouchLockGrabActive.value
        val label = when {
            useUhid && useUhidMouse && touchLocked -> "Aktif (UHID + Kunci Sentuh)"
            useUhidMouse && touchLocked -> "Aktif (Mouse + Kunci Sentuh)"
            useUhid && useHidShellMouse -> "Aktif (UHID + HID Shell)"
            useUhid && useUhidMouse -> "Aktif (UHID + Mouse)"
            useUhid -> "Aktif (UHID)"
            useHidShellMouse -> "Aktif (Mouse HID Shell)"
            useUhidMouse -> "Aktif (Mouse UHID)"
            else -> "Aktif (Inject Cadangan)"
        }
        ControllerStateController.setInputModeLabel(label)
    }

    private fun readLastErrorSafe(transport: UhidTransport, fallback: String): String {
        val err = try {
            transport.getLastError()
        } catch (_: Throwable) {
            ""
        }
        return err.ifBlank { fallback }
    }

    private fun methodLabel(method: UhidActiveMethod): String {
        return when (method) {
            UhidActiveMethod.USER_SERVICE -> "UserService"
            UhidActiveMethod.HELPER -> "Helper"
            UhidActiveMethod.NONE -> "Tidak aktif"
        }
    }

    private fun syncPressedKeyboardStateLocked() {
        val snapshot: List<ControllerButtonConfig>
        val joystickSnapshot: List<Set<Int>>
        synchronized(stateLock) {
            snapshot = pressedKeyboardButtons.values.toList()
            joystickSnapshot = pressedJoystickKeys.values.toList()
        }

        var hidModifierMask = 0
        val hidUsages = LinkedHashSet<Byte>(6)
        val desiredModifiers = LinkedHashSet<Int>(3)
        val desiredNonModifiers = LinkedHashSet<Int>(6)

        for (btn in snapshot) {
            if (btn.useCtrl) {
                hidModifierMask = hidModifierMask or ControllerKeyCatalog.HID_MOD_LEFT_CTRL
                desiredModifiers.add(KeyEvent.KEYCODE_CTRL_LEFT)
            }
            if (btn.useShift) {
                hidModifierMask = hidModifierMask or ControllerKeyCatalog.HID_MOD_LEFT_SHIFT
                desiredModifiers.add(KeyEvent.KEYCODE_SHIFT_LEFT)
            }
            if (btn.useAlt) {
                hidModifierMask = hidModifierMask or ControllerKeyCatalog.HID_MOD_LEFT_ALT
                desiredModifiers.add(KeyEvent.KEYCODE_ALT_LEFT)
            }

            if (btn.keyCode != 0) {
                val def = ControllerKeyCatalog.findByKeyCode(btn.keyCode)
                if (def != null) {
                    if (def.hidModifierBit != 0) {
                        hidModifierMask = hidModifierMask or def.hidModifierBit
                        desiredModifiers.add(btn.keyCode)
                    } else if (def.hidUsageId != 0 && hidUsages.size < 6) {
                        hidUsages.add(def.hidUsageId.toByte())
                        desiredNonModifiers.add(btn.keyCode)
                    }
                } else {
                    desiredNonModifiers.add(btn.keyCode)
                }
            }
        }

        for (joyKeys in joystickSnapshot) {
            for (keyCode in joyKeys) {
                if (keyCode == 0) continue
                val def = ControllerKeyCatalog.findByKeyCode(keyCode)
                if (def != null && def.hidUsageId != 0) {
                    if (hidUsages.size < 6) {
                        hidUsages.add(def.hidUsageId.toByte())
                    }
                    desiredNonModifiers.add(keyCode)
                } else {
                    desiredNonModifiers.add(keyCode)
                }
            }
        }

        val transport = uhidTransport
        if (useUhid && transport != null) {
            val sent = try {
                transport.sendKeyReport(hidModifierMask, hidUsages.toByteArray())
            } catch (t: Throwable) {
                Logger.log(
                    "Controller",
                    "UHID sendKeyReport gagal (${t.message}); beralih ke cadangan injectInputEvent."
                )
                false
            }
            if (sent) {
                return
            }

            val err = try {
                transport.getLastError()
            } catch (_: Throwable) {
                ""
            }
            if (err.isNotBlank()) {
                Logger.log("Controller", "UHID error ($err); beralih ke cadangan injectInputEvent.")
            }
            useUhid = false
            if (isControllerActive) {
                ControllerStateController.setInputModeLabel("Aktif (Inject Cadangan)")
            }
        }

        val desiredAll = LinkedHashSet<Int>(desiredModifiers.size + desiredNonModifiers.size).apply {
            addAll(desiredModifiers)
            addAll(desiredNonModifiers)
        }

        val currentlyHeld: Set<Int>
        synchronized(stateLock) {
            currentlyHeld = heldFallbackKeyDownTimes.keys.toSet()
        }

        val toRelease = currentlyHeld.filter { it !in desiredAll }
        val toPress = desiredAll.filter { it !in currentlyHeld }

        // Lepaskan tombol utama dulu sebelum modifier
        val releasePrimaryFirst = toRelease.filter { !isModifierKeyCode(it) } +
            toRelease.filter { isModifierKeyCode(it) }
        for (keyCode in releasePrimaryFirst) {
            injectKeyAction(keyCode, KeyEvent.ACTION_UP)
        }

        // Tekan modifier dulu sebelum tombol utama
        val pressModifierFirst = toPress.filter { isModifierKeyCode(it) } +
            toPress.filter { !isModifierKeyCode(it) }
        for (keyCode in pressModifierFirst) {
            injectKeyAction(keyCode, KeyEvent.ACTION_DOWN)
        }
    }

    private fun injectKeyAction(keyCode: Int, action: Int) {
        val now = SystemClock.uptimeMillis()
        val downTime: Long
        val metaState: Int

        synchronized(stateLock) {
            if (action == KeyEvent.ACTION_DOWN) {
                downTime = now
                heldFallbackKeyDownTimes[keyCode] = downTime
            } else {
                downTime = heldFallbackKeyDownTimes.remove(keyCode) ?: now
            }
            metaState = buildMetaStateLocked()
        }

        val keyEvent = KeyEvent(
            downTime,
            now,
            action,
            keyCode,
            0,
            metaState,
            KeyCharacterMap.VIRTUAL_KEYBOARD,
            0,
            0,
            InputDevice.SOURCE_KEYBOARD
        )
        EventInjector.injectEvent(
            event = keyEvent,
            mode = EventInjector.INJECT_INPUT_EVENT_MODE_ASYNC,
            logResult = false
        )
    }

    private fun buildMetaStateLocked(): Int {
        var meta = 0
        if (heldFallbackKeyDownTimes.containsKey(KeyEvent.KEYCODE_SHIFT_LEFT)) {
            meta = meta or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        }
        if (heldFallbackKeyDownTimes.containsKey(KeyEvent.KEYCODE_CTRL_LEFT)) {
            meta = meta or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        }
        if (heldFallbackKeyDownTimes.containsKey(KeyEvent.KEYCODE_ALT_LEFT)) {
            meta = meta or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        }
        return meta
    }

    private fun isModifierKeyCode(keyCode: Int): Boolean {
        return keyCode == KeyEvent.KEYCODE_CTRL_LEFT ||
            keyCode == KeyEvent.KEYCODE_SHIFT_LEFT ||
            keyCode == KeyEvent.KEYCODE_ALT_LEFT
    }

    private fun dispatchMouseButtonDown(button: Int) {
        if (useUhidMouse) {
            val bit = buttonToHidMask(button)
            if (bit != 0) {
                val combinedMask: Int
                synchronized(stateLock) {
                    if (!isControllerActive || !useUhidMouse) return
                    controllerMouseButtonsMask = controllerMouseButtonsMask or bit
                    combinedMask = controllerMouseButtonsMask or touchZoneMouseButtonsMask
                }
                scope.launch(ioDispatcher) {
                    sendMouseReportOnIo(combinedMask, 0, 0, 0)
                }
                return
            }
        }
        if (PointerService.controllerMouseButtonDown(button)) {
            return
        }
        scope.launch(ioDispatcher) {
            val x = fallbackScreenWidth / 2f
            val y = fallbackScreenHeight / 2f
            val now = SystemClock.uptimeMillis()
            val evDown = EventInjector.createMouseButtonEvent(
                action = MotionEvent.ACTION_DOWN,
                x = x,
                y = y,
                buttonState = button,
                actionButton = 0,
                downTime = now,
                eventTime = now
            )
            EventInjector.injectEvent(evDown, logResult = false)
            evDown.recycle()

            val evPress = EventInjector.createMouseButtonEvent(
                action = MotionEvent.ACTION_BUTTON_PRESS,
                x = x,
                y = y,
                buttonState = button,
                actionButton = button,
                downTime = now,
                eventTime = now + 10
            )
            EventInjector.injectEvent(evPress, logResult = false)
            evPress.recycle()
        }
    }

    private fun dispatchMouseButtonUp(button: Int) {
        if (useUhidMouse) {
            val bit = buttonToHidMask(button)
            if (bit != 0) {
                val combinedMask: Int
                synchronized(stateLock) {
                    controllerMouseButtonsMask = controllerMouseButtonsMask and bit.inv()
                    combinedMask = controllerMouseButtonsMask or touchZoneMouseButtonsMask
                }
                scope.launch(ioDispatcher) {
                    sendMouseReportOnIo(combinedMask, 0, 0, 0)
                }
                return
            }
        }
        if (PointerService.controllerMouseButtonUp(button)) {
            return
        }
        scope.launch(ioDispatcher) {
            val x = fallbackScreenWidth / 2f
            val y = fallbackScreenHeight / 2f
            val now = SystemClock.uptimeMillis()
            val evRelease = EventInjector.createMouseButtonEvent(
                action = MotionEvent.ACTION_BUTTON_RELEASE,
                x = x,
                y = y,
                buttonState = 0,
                actionButton = button,
                downTime = now,
                eventTime = now
            )
            EventInjector.injectEvent(evRelease, logResult = false)
            evRelease.recycle()

            val evUp = EventInjector.createMouseButtonEvent(
                action = MotionEvent.ACTION_UP,
                x = x,
                y = y,
                buttonState = 0,
                actionButton = 0,
                downTime = now,
                eventTime = now + 1
            )
            EventInjector.injectEvent(evUp, logResult = false)
            evUp.recycle()
        }
    }

    private suspend fun connectUhidTransportWithPreference(): UhidTransport? {
        uhidTransport?.let { existing ->
            if (existing.isAlive()) {
                Logger.log("Controller", "Tahap 2/4: memakai ${methodLabel(existing.method)} yang sudah tersambung")
                ControllerStateController.setActiveUhidMethod(existing.method)
                return existing
            }
            unbindUhidServiceLockedInternal()
        }

        val pref = ControllerConfigStore.uhidConnectionPreference.value
        val remembered = ControllerConfigStore.rememberedUhidAutoMethod.value

        val connected: UhidTransport? = when (pref) {
            UhidConnectionPreference.USER_SERVICE -> {
                bindUserServiceTransportWithTimeout(BIND_TIMEOUT_MANUAL_MS)?.also {
                    ControllerStateController.setHelperErrorMessage(null)
                }
            }

            UhidConnectionPreference.HELPER -> {
                Logger.log(
                    "Controller",
                    "Metode koneksi = HELPER: langsung menjalankan Helper (controller=$isControllerActive, mouseSistem=$isSystemMouseActive)..."
                )
                Logger.log(
                    "Helper",
                    "Memulai Helper mode (dipilih langsung: controller=$isControllerActive, mouseSistem=$isSystemMouseActive)"
                )
                startHelperTransport()
            }

            UhidConnectionPreference.AUTO -> {
                when (remembered) {
                    UhidActiveMethod.HELPER -> {
                        Logger.log("Controller", "Metode koneksi Otomatis: langsung memakai Helper (tersimpan).")
                        Logger.log("Helper", "Memulai Helper mode (metode Otomatis tersimpan)...")
                        startHelperTransport() ?: run {
                            Logger.log("Controller", "Helper tersimpan gagal; mencoba UserService (batas 6 detik)...")
                            bindUserServiceTransportWithTimeout(BIND_TIMEOUT_AUTO_MS)?.also {
                                ControllerConfigStore.setRememberedUhidAutoMethod(appContext, UhidActiveMethod.USER_SERVICE)
                            }
                        }
                    }

                    UhidActiveMethod.USER_SERVICE -> {
                        Logger.log("Controller", "Metode koneksi Otomatis: mencoba UserService tersimpan (batas 6 detik)...")
                        bindUserServiceTransportWithTimeout(BIND_TIMEOUT_AUTO_MS)?.also {
                            ControllerStateController.setHelperErrorMessage(null)
                        } ?: run {
                            Logger.log("Controller", "UserService gagal/timeout; beralih ke Helper mode...")
                            Logger.log("Helper", "Memulai Helper mode (UserService tersimpan gagal/timeout)...")
                            startHelperTransport()?.also {
                                ControllerConfigStore.setRememberedUhidAutoMethod(appContext, UhidActiveMethod.HELPER)
                            }
                        }
                    }

                    UhidActiveMethod.NONE -> {
                        Logger.log("Controller", "Metode koneksi Otomatis: mencoba UserService (batas 6 detik)...")
                        bindUserServiceTransportWithTimeout(BIND_TIMEOUT_AUTO_MS)?.also {
                            ControllerConfigStore.setRememberedUhidAutoMethod(appContext, UhidActiveMethod.USER_SERVICE)
                            ControllerStateController.setHelperErrorMessage(null)
                        } ?: run {
                            Logger.log("Controller", "UserService gagal/timeout dalam 6 detik; beralih ke Helper mode...")
                            Logger.log("Helper", "Memulai Helper mode (UserService Otomatis gagal/timeout)...")
                            startHelperTransport()?.also {
                                ControllerConfigStore.setRememberedUhidAutoMethod(appContext, UhidActiveMethod.HELPER)
                            }
                        }
                    }
                }
            }
        }

        uhidTransport = connected
        if (connected != null) {
            ControllerStateController.setActiveUhidMethod(connected.method)
            ControllerStateController.setHelperErrorMessage(null)
            Logger.log("Controller", "Koneksi UHID: ${methodLabel(connected.method)}")
        } else {
            ControllerStateController.setActiveUhidMethod(UhidActiveMethod.NONE)
        }
        return connected
    }

    private fun startHelperTransport(): HelperUhidTransport? {
        var transportRef: HelperUhidTransport? = null
        val client = UhidHelperClient(
            appContext = appContext,
            onTouchLockCallbacks = helperTouchLockCallbacks,
            onProcessDied = { reason ->
                val expected = transportRef
                val current = uhidTransport
                if (expected == null || (current != null && current !== expected)) {
                    Logger.log("Helper", "Abaikan notifikasi mati dari Helper lama/belum aktif: $reason")
                    return@UhidHelperClient
                }
                handleTransportDisconnected("Helper", reason)
            }
        )
        if (!client.start()) {
            val err = client.lastError.ifBlank { "Helper gagal dijalankan tanpa detail" }
            Logger.log("Helper", "Helper gagal dimulai: $err")
            ControllerStateController.setHelperErrorMessage("Helper gagal dijalankan: $err")
            return null
        }
        if ((!isControllerActive && !isSystemMouseActive) || isSessionSuspendedForEdit) {
            Logger.log(
                "Helper",
                "Sesi berakhir sebelum Helper dipakai (controller=$isControllerActive, mouseSistem=$isSystemMouseActive, edit=$isSessionSuspendedForEdit); menutup Helper."
            )
            client.close(sendShutdown = true)
            return null
        }
        if (!client.isAlive()) {
            val err = client.lastError.ifBlank { "Helper berhenti segera setelah siap" }
            Logger.log("Helper", "Helper sudah mati sebelum dipakai: $err")
            ControllerStateController.setHelperErrorMessage("Helper gagal dijalankan: $err")
            return null
        }
        return HelperUhidTransport(client).also { transportRef = it }
    }

    private suspend fun bindUserServiceTransportWithTimeout(timeoutMs: Long): UserServiceUhidTransport? {
        // Bersihkan binding lama yang mungkin tertinggal sebelum memanggil bindUserService baru
        val staleArgs = userServiceArgs
        val staleConn = serviceConnection
        userServiceArgs = null
        serviceConnection = null
        bindDeferred = null
        if (staleArgs != null && staleConn != null) {
            try {
                Shizuku.unbindUserService(staleArgs, staleConn, false)
            } catch (_: Throwable) {}
        }

        val deferred = CompletableDeferred<IControllerUhidService?>()
        bindDeferred = deferred

        val serviceVersion = BuildConfig.VERSION_CODE * 100 + 6
        val component = ComponentName(
            BuildConfig.APPLICATION_ID,
            ControllerUhidUserService::class.java.name
        )
        val args = Shizuku.UserServiceArgs(component)
            .daemon(false)
            .processNameSuffix(USER_SERVICE_SUFFIX)
            .debuggable(BuildConfig.DEBUG)
            .version(serviceVersion)

        val bindStartMs = SystemClock.uptimeMillis()
        lateinit var connRef: ServiceConnection
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val elapsedMs = (SystemClock.uptimeMillis() - bindStartMs).coerceAtLeast(0L)
                val binderAlive = try {
                    service?.isBinderAlive == true
                } catch (_: Throwable) {
                    false
                }
                val stub = if (service != null) IControllerUhidService.Stub.asInterface(service) else null
                Logger.log(
                    "Controller",
                    "Tahap 2/4: onServiceConnected tersambung (${elapsedMs}ms) | " +
                        "name=${name?.flattenToShortString() ?: "null"} | serviceNonNull=${service != null} | " +
                        "binderAlive=$binderAlive | stubNonNull=${stub != null} | " +
                        "thread=${Thread.currentThread().name}"
                )
                if ((!isControllerActive && !isSystemMouseActive) ||
                    isSessionSuspendedForEdit ||
                    deferred.isCancelled ||
                    (deferred.isCompleted && serviceConnection !== this)
                ) {
                    try {
                        Shizuku.unbindUserService(args, this, false)
                    } catch (_: Throwable) {}
                    return
                }
                if (!deferred.isCompleted) {
                    deferred.complete(stub)
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                val elapsedMs = (SystemClock.uptimeMillis() - bindStartMs).coerceAtLeast(0L)
                if (!deferred.isCompleted) {
                    deferred.complete(null)
                }
                handleTransportDisconnected(
                    "UserService",
                    "onServiceDisconnected (${elapsedMs}ms) name=${name?.flattenToShortString() ?: "null"}"
                )
            }

            override fun onBindingDied(name: ComponentName?) {
                val elapsedMs = (SystemClock.uptimeMillis() - bindStartMs).coerceAtLeast(0L)
                Logger.log(
                    "Controller",
                    "UserService onBindingDied (${elapsedMs}ms) | name=${name?.flattenToShortString() ?: "null"}"
                )
                if (!deferred.isCompleted) {
                    deferred.complete(null)
                }
                handleTransportDisconnected(
                    "UserService",
                    "onBindingDied (${elapsedMs}ms) name=${name?.flattenToShortString() ?: "null"}"
                )
            }

            override fun onNullBinding(name: ComponentName?) {
                val elapsedMs = (SystemClock.uptimeMillis() - bindStartMs).coerceAtLeast(0L)
                Logger.log(
                    "Controller",
                    "UserService onNullBinding (${elapsedMs}ms) | name=${name?.flattenToShortString() ?: "null"}"
                )
                if (!deferred.isCompleted) {
                    deferred.complete(null)
                }
            }
        }
        connRef = conn

        userServiceArgs = args
        serviceConnection = conn

        val shizukuPing = try { Shizuku.pingBinder() } catch (_: Throwable) { false }
        val shizukuPerm = try {
            shizukuPing && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) { false }
        val shizukuVer = try { if (shizukuPing) Shizuku.getVersion() else -1 } catch (_: Throwable) { -1 }
        val isMainThread = Looper.myLooper() == Looper.getMainLooper()

        Logger.log(
            "Controller",
            "Tahap 1/4: bindUserService dipanggil | component=${component.flattenToShortString()} | " +
                "suffix=$USER_SERVICE_SUFFIX | version=$serviceVersion | debuggable=${BuildConfig.DEBUG} | " +
                "shizukuPing=$shizukuPing | shizukuPerm=$shizukuPerm | shizukuVer=$shizukuVer | " +
                "timeout=${timeoutMs}ms | thread=${Thread.currentThread().name} | isMainThread=$isMainThread"
        )

        try {
            Shizuku.bindUserService(args, conn)
        } catch (t: Throwable) {
            Logger.log(
                "Controller",
                "Tahap 1/4 GAGAL: Shizuku.bindUserService melempar ${t.javaClass.name}: ${t.message}"
            )
            userServiceArgs = null
            serviceConnection = null
            bindDeferred = null
            if (!deferred.isCompleted) deferred.complete(null)
            return null
        }

        val bound = withTimeoutOrNull(timeoutMs) {
            deferred.await()
        }
        if (bound == null) {
            val elapsedMs = (SystemClock.uptimeMillis() - bindStartMs).coerceAtLeast(0L)
            val pingAfter = try { Shizuku.pingBinder() } catch (_: Throwable) { false }
            val permAfter = try {
                pingAfter && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            } catch (_: Throwable) { false }
            Logger.log(
                "Controller",
                "Tahap 2/4 GAGAL: timeout menunggu onServiceConnected (${elapsedMs}ms / batas=${timeoutMs}ms) | " +
                    "shizukuPing=$pingAfter | shizukuPerm=$permAfter"
            )
            if (serviceConnection === connRef) {
                userServiceArgs = null
                serviceConnection = null
                bindDeferred = null
            }
            try {
                Shizuku.unbindUserService(args, connRef, false)
            } catch (_: Throwable) {}
            dumpUserServiceTimeoutLogcat()
            return null
        }

        if ((!isControllerActive && !isSystemMouseActive) || isSessionSuspendedForEdit) {
            try {
                Shizuku.unbindUserService(args, connRef, true)
            } catch (_: Throwable) {}
            userServiceArgs = null
            serviceConnection = null
            bindDeferred = null
            return null
        }

        return UserServiceUhidTransport(bound, args, connRef)
    }

    private fun handleTransportDisconnected(sourceName: String, reason: String) {
        val hadAnyUhid = useUhid || useUhidMouse
        val hadTransport = uhidTransport != null
        uhidTransport = null
        ControllerStateController.setActiveUhidMethod(UhidActiveMethod.NONE)
        stopTouchLockImmediateSignals("${sourceName.lowercase()}_disconnected")
        fallbackGeteventActiveInternal = false
        geteventDiagMonitor.requestStopSignal()
        synchronized(stateLock) {
            useUhid = false
            useUhidMouse = false
            resetMouseMotionStateLocked()
        }
        ControllerStateController.setUhidMouseActive(false)
        if (hadAnyUhid) {
            releaseControllerOnlyInputs()
        }
        if (sourceName == "Helper") {
            Logger.log("Helper", "Helper keluar/terputus: $reason")
            ControllerStateController.setHelperErrorMessage("Helper keluar/terputus: $reason")
        }
        if (hadTransport || hadAnyUhid) {
            Logger.log("Controller", "Koneksi UHID $sourceName terputus ($reason)")
        }
        if (isControllerActive && hadAnyUhid) {
            ControllerStateController.setInputModeLabel("Aktif (Inject Cadangan)")
            Logger.log("Controller", "Koneksi UHID $sourceName terputus; semua tuas dilepas & beralih ke cadangan injectInputEvent.")
        } else if (hadAnyUhid) {
            Logger.log("Controller", "Koneksi UHID $sourceName terputus; Mouse UHID dinonaktifkan.")
        }
    }

    private fun unbindUhidServiceInternalPreserveHidShell() {
        val transport = uhidTransport
        uhidTransport = null
        userServiceArgs = null
        serviceConnection = null
        bindDeferred = null
        ControllerStateController.setActiveUhidMethod(UhidActiveMethod.NONE)
        transport?.close(preserveHidShellIfAny = true)
    }

    private fun unbindUhidServiceLockedInternal() {
        stopTouchLockImmediateSignals("unbind_uhid")
        fallbackGeteventActiveInternal = false
        geteventDiagMonitor.stop()
        hidShellFallback.stop()
        val transport = uhidTransport
        uhidTransport = null
        userServiceArgs = null
        serviceConnection = null
        bindDeferred = null
        ControllerStateController.setActiveUhidMethod(UhidActiveMethod.NONE)
        synchronized(stateLock) {
            useUhid = false
            useUhidMouse = false
            useHidShellMouse = false
            resetMouseMotionStateLocked()
        }
        ControllerStateController.setUhidMouseActive(false)
        transport?.close()
    }

    private fun dumpUserServiceTimeoutLogcat() {
        Logger.log(
            "ShizukuLogcat",
            "Mengambil logcat lewat Shizuku (filter: controller_uhid, ControllerUhidUserService, Shizuku, AndroidRuntime)..."
        )
        val (exitCode, rawOutput) = EventInjector.executeShellCommand("logcat -d -t 400 -v time")
        if (exitCode != 0 && rawOutput.startsWith("Exception:")) {
            Logger.log("ShizukuLogcat", "Gagal mengambil logcat via Shizuku: $rawOutput")
            return
        }
        val needles = listOf("controller_uhid", "ControllerUhidUserService", "Shizuku", "AndroidRuntime")
        val matched = rawOutput.lineSequence()
            .filter { line -> needles.any { needle -> line.contains(needle, ignoreCase = true) } }
            .toList()
        if (matched.isEmpty()) {
            Logger.log(
                "ShizukuLogcat",
                "Tidak ada baris cocok di 400 baris logcat terakhir (exitCode=$exitCode)."
            )
            return
        }
        val tail = if (matched.size > 60) matched.takeLast(60) else matched
        Logger.log("ShizukuLogcat", "Menampilkan ${tail.size}/${matched.size} baris logcat (exitCode=$exitCode):")
        for (line in tail) {
            Logger.log("ShizukuLogcat", line)
        }
    }

    private fun logInputDevicesDiagnostics(bound: UhidTransport?) {
        val updatedDiag = bound?.getMouseDebugInfo() ?: hidShellFallback.getStatusSummary()
        val isHelperContext = bound?.method == UhidActiveMethod.HELPER ||
            ControllerConfigStore.uhidConnectionPreference.value == UhidConnectionPreference.HELPER
        val ids = try {
            InputDevice.getDeviceIds()
        } catch (t: Throwable) {
            val trace = UhidCoreEngine.formatShortStackTrace(t)
            Logger.log("Controller", "Gagal membaca InputDevice.getDeviceIds(): $trace")
            if (isHelperContext) {
                Logger.log("Helper", "Gagal membaca InputDevice.getDeviceIds(): $trace")
            }
            return
        }

        var foundUhidMouse = false
        var foundUhidKeyboard = false
        val deviceLogs = ArrayList<String>(ids.size)
        for ((idx, id) in ids.withIndex()) {
            val dev = InputDevice.getDevice(id) ?: continue
            val isMouseSource = (dev.sources and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE
            val isMouseDev = (dev.name == "PointerTest Controller Mouse") ||
                (dev.vendorId == 0x1234 && dev.productId == 0x5679)
            if (isMouseDev && isMouseSource) {
                foundUhidMouse = true
            }
            val isKbdSource = (dev.sources and InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD
            val isKbdDev = (dev.name == "PointerTest Controller Keyboard") ||
                (dev.vendorId == 0x1234 && dev.productId == 0x5678)
            if (isKbdDev && isKbdSource) {
                foundUhidKeyboard = true
            }
            val externalFlag = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                dev.isExternal.toString()
            } else {
                "n/a"
            }
            deviceLogs.add(
                "InputDevice #${idx + 1}: id=${dev.id} | name=\"${dev.name}\" | " +
                    "vid=0x${Integer.toHexString(dev.vendorId)} | pid=0x${Integer.toHexString(dev.productId)} | " +
                    "external=$externalFlag | sources=0x${Integer.toHexString(dev.sources)} (${formatInputSources(dev.sources)})"
            )
        }

        Logger.log(
            "Controller",
            "Tahap 4/4: InputDevice check (total=${ids.size}): mouseUhidTerdaftar=${if (foundUhidMouse) "ya" else "TIDAK"} | " +
                "keyboardUhidTerdaftar=${if (foundUhidKeyboard) "ya" else "TIDAK"} | $updatedDiag"
        )
        if (isHelperContext) {
            Logger.log(
                "Helper",
                "Jumlah InputDevice terdaftar: total=${ids.size} | mouseUhidTerdaftar=${if (foundUhidMouse) "ya" else "TIDAK"} | " +
                    "keyboardUhidTerdaftar=${if (foundUhidKeyboard) "ya" else "TIDAK"} | $updatedDiag"
            )
        }
        for (line in deviceLogs) {
            Logger.log("Controller", line)
        }
    }

    private fun formatInputSources(sources: Int): String {
        val parts = ArrayList<String>(4)
        fun has(mask: Int): Boolean = (sources and mask) == mask
        if (has(InputDevice.SOURCE_MOUSE)) parts.add("MOUSE")
        if (has(InputDevice.SOURCE_MOUSE_RELATIVE)) parts.add("MOUSE_RELATIVE")
        if (has(InputDevice.SOURCE_KEYBOARD)) parts.add("KEYBOARD")
        if (has(InputDevice.SOURCE_TOUCHSCREEN)) parts.add("TOUCHSCREEN")
        if (has(InputDevice.SOURCE_TOUCHPAD)) parts.add("TOUCHPAD")
        if (has(InputDevice.SOURCE_TRACKBALL)) parts.add("TRACKBALL")
        if (has(InputDevice.SOURCE_DPAD)) parts.add("DPAD")
        if (has(InputDevice.SOURCE_GAMEPAD)) parts.add("GAMEPAD")
        if (has(InputDevice.SOURCE_JOYSTICK)) parts.add("JOYSTICK")
        if (has(InputDevice.SOURCE_STYLUS)) parts.add("STYLUS")
        return if (parts.isEmpty()) "OTHER" else parts.joinToString("+")
    }
}
