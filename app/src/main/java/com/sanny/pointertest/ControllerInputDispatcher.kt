package com.sanny.pointertest

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.graphics.Rect
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.content.pm.PackageManager
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors

class ControllerInputDispatcher(private val appContext: Context) {

    companion object {
        private const val BIND_TIMEOUT_MS = 30_000L
        private const val BIND_MAX_ATTEMPTS = 2
        private const val USER_SERVICE_SUFFIX = "controller_uhid"
    }

    private val inputExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ControllerInputThread").apply { isDaemon = true }
    }
    private val ioDispatcher = inputExecutor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val stateLock = Any()

    // Status tombol yang sedang ditekan berdasarkan button.id
    private val pressedKeyboardButtons = LinkedHashMap<String, ControllerButtonConfig>()
    private val pressedMouseButtons = LinkedHashMap<String, Int>()
    private val heldFallbackKeyDownTimes = LinkedHashMap<Int, Long>()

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
    private var useUhid = false

    @Volatile
    private var useUhidMouse = false

    @Volatile
    private var useHidShellMouse = false

    @Volatile
    private var uhidService: IControllerUhidService? = null

    @Volatile
    private var mouseMoveLogCount = 0

    private val hidShellFallback = HidShellMouseFallback()
    private var rawTouchShellReader: RawTouchShellReader? = null
    private var pendingRawShellDx = 0
    private var pendingRawShellDy = 0
    private var rawShellFlushScheduled = false

    private val rawTouchCallback = object : IRawTouchCallback.Stub() {
        override fun onMouseClick(button: Int) {
            dispatchRawTouchClick(button)
        }

        override fun onMouseDragLog(button: Int, started: Boolean, totalDx: Float, totalDy: Float) {
            val btnLabel = if (button == MotionEvent.BUTTON_SECONDARY) "kanan" else "kiri"
            if (started) {
                Logger.log("Mouse", "UHID Mouse (/dev/input): drag $btnLabel mulai")
            } else {
                Logger.log("Mouse", "UHID Mouse (/dev/input): drag $btnLabel selesai (${totalDx.toInt()},${totalDy.toInt()})")
            }
        }

        override fun onMouseWheel(vScroll: Float) {
            sendMouseWheel(vScroll)
        }

        override fun onRawTouchStopped(reason: String?) {
            ControllerStateController.setRawTouchMouseActive(false)
            Logger.log(
                "Controller",
                "Pembaca /dev/input di UserService berhenti (${reason ?: "unknown"}); kembali memakai jalur sentuhan TouchZone."
            )
        }

        override fun onRawTouchStartResult(success: Boolean, info: String?) {
            if (!isControllerActive || useHidShellMouse) return
            ControllerStateController.setRawTouchMouseActive(success)
            if (success) {
                Logger.log(
                    "Controller",
                    "Jalur geseran /dev/input aktif di ControllerUhidUserService | ${info ?: ""}"
                )
            } else {
                Logger.log(
                    "Controller",
                    "Gagal membuka /dev/input di ControllerUhidUserService (${info ?: "unknown"}); tetap memakai cara TouchZone sekarang."
                )
            }
        }
    }

    @Volatile
    private var currentBindSessionId = 0L

    private var userServiceArgs: Shizuku.UserServiceArgs? = null
    private var serviceConnection: ServiceConnection? = null
    private var bindDeferred: CompletableDeferred<IControllerUhidService?>? = null
    private var fallbackScreenWidth = 1080
    private var fallbackScreenHeight = 2400
    private var displayRotation = Surface.ROTATION_0

    init {
        startRawTouchConfigObserver()
    }

    fun updateScreenSize(width: Int, height: Int) {
        fallbackScreenWidth = width.coerceAtLeast(1)
        fallbackScreenHeight = height.coerceAtLeast(1)
        pushRawTouchConfigAsync()
    }

    fun updateDisplayGeometry(width: Int, height: Int, rotation: Int) {
        fallbackScreenWidth = width.coerceAtLeast(1)
        fallbackScreenHeight = height.coerceAtLeast(1)
        displayRotation = rotation
        pushRawTouchConfigAsync()
    }

    fun activateController() {
        ControllerConfigStore.ensureLoaded(appContext)
        ClickModeSettings.read(appContext)
        val sessionId: Long
        synchronized(stateLock) {
            if (isControllerActive) return
            isControllerActive = true
            useUhid = false
            useUhidMouse = false
            useHidShellMouse = false
            mouseMoveLogCount = 0
            sessionId = ++currentBindSessionId
            resetMouseMotionStateLocked()
        }
        ControllerStateController.setUhidMouseActive(false)
        ControllerStateController.setRawTouchMouseActive(false)

        if (!PointerModeController.isShizukuReady()) {
            ControllerStateController.setInputModeLabel("Aktif (Inject Cadangan)")
            Logger.log(
                "Controller",
                "UHID tidak dapat dipakai karena Shizuku belum berjalan atau belum diberi izin; memakai cadangan injectInputEvent."
            )
            return
        }

        ControllerStateController.setInputModeLabel("Menyiapkan UHID...")
        scope.launch(ioDispatcher) {
            val bound = bindUhidServiceWithTimeout(sessionId)
            if (!isControllerActive || sessionId != currentBindSessionId) {
                unbindUhidServiceInternal()
                return@launch
            }

            if (bound == null) {
                useUhid = false
                val hidStarted = hidShellFallback.start(ControllerUhidUserService.MOUSE_REPORT_DESCRIPTOR)
                if (!isControllerActive || sessionId != currentBindSessionId) {
                    hidShellFallback.stop()
                    return@launch
                }
                useHidShellMouse = hidStarted
                useUhidMouse = hidStarted
                ControllerStateController.setUhidMouseActive(hidStarted)
                if (hidStarted) {
                    ControllerStateController.setInputModeLabel("Aktif (Mouse HID Shell)")
                    Logger.log(
                        "Controller",
                        "UserService gagal/timeout; mouse virtual aktif lewat cadangan /system/bin/hid (mode kamera relatif). Keyboard memakai cadangan injectInputEvent."
                    )
                    startRawTouchForHidShellOnIo()
                    scope.launch(ioDispatcher) {
                        delay(350L)
                        if (isControllerActive && sessionId == currentBindSessionId && useHidShellMouse) {
                            logInputDevicesDiagnostics(null)
                        }
                    }
                } else {
                    ControllerStateController.setInputModeLabel("Aktif (Inject Cadangan)")
                    Logger.log(
                        "Controller",
                        "UHID gagal: UserService timeout dan cadangan /system/bin/hid gagal; memakai cadangan injectInputEvent."
                    )
                }
                return@launch
            }

            configureBoundUhidServiceOnIo(bound, sessionId, isLateAttach = false)
        }
    }

    private fun configureBoundUhidServiceOnIo(
        bound: IControllerUhidService,
        sessionId: Long,
        isLateAttach: Boolean
    ) {
        if (!isControllerActive || sessionId != currentBindSessionId) {
            unbindUhidServiceInternal()
            return
        }

        val kbdOpened = try {
            bound.openKeyboard()
        } catch (t: Throwable) {
            Logger.log(
                "Controller",
                "Tahap 3/4: openKeyboard gagal (${t.javaClass.simpleName}: ${t.message}); keyboard memakai cadangan injectInputEvent."
            )
            false
        }
        val kbdErr = if (!kbdOpened) readLastErrorSafe(bound, "openKeyboard mengembalikan false") else ""

        val mouseOpened = try {
            bound.openMouse()
        } catch (t: Throwable) {
            Logger.log(
                "Controller",
                "Tahap 3/4: openMouse gagal (${t.javaClass.simpleName}: ${t.message})."
            )
            false
        }
        val mouseErr = if (!mouseOpened) readLastErrorSafe(bound, "openMouse mengembalikan false") else ""
        val mouseDiag = try {
            bound.mouseDebugInfo
        } catch (t: Throwable) {
            "getMouseDebugInfo error: ${t.javaClass.simpleName}: ${t.message}"
        }
        val latePrefix = if (isLateAttach) " (terlambat)" else ""
        Logger.log(
            "Controller",
            "Tahap 3/4$latePrefix: buka /dev/uhid & buat perangkat -> keyboard=$kbdOpened (err=${kbdErr.ifBlank { "none" }}) | " +
                "mouse=$mouseOpened (err=${mouseErr.ifBlank { "none" }}) | $mouseDiag"
        )

        if (!isControllerActive || sessionId != currentBindSessionId) {
            unbindUhidServiceInternal()
            return
        }

        val wasUsingHidShell = useHidShellMouse
        var hidStarted = wasUsingHidShell
        if (isLateAttach && (mouseOpened || kbdOpened) && wasUsingHidShell) {
            if (mouseOpened) {
                stopRawTouchShellReaderOnIo()
                hidShellFallback.stop()
                hidStarted = false
                Logger.log(
                    "Controller",
                    "onServiceConnected terlambat berhasil membuka mouse UHID; cadangan /system/bin/hid dimatikan."
                )
            }
        } else if (!mouseOpened && !hidStarted) {
            hidStarted = hidShellFallback.start(ControllerUhidUserService.MOUSE_REPORT_DESCRIPTOR)
            if (!isControllerActive || sessionId != currentBindSessionId) {
                hidShellFallback.stop()
                unbindUhidServiceInternal()
                return
            }
        }

        if (kbdOpened && isLateAttach) {
            releaseFallbackHeldKeysOnIo()
        }

        val keepHidShell = !mouseOpened && hidStarted
        synchronized(stateLock) {
            useUhid = kbdOpened
            useHidShellMouse = keepHidShell
            useUhidMouse = mouseOpened || keepHidShell
        }
        ControllerStateController.setUhidMouseActive(useUhidMouse)

        when {
            kbdOpened && mouseOpened -> {
                ControllerStateController.setInputModeLabel("Aktif (UHID + Mouse)")
                Logger.log("Controller", "Perangkat keyboard & mouse virtual UHID aktif via Shizuku UserService (mode kamera relatif).")
                syncPressedKeyboardStateLocked()
                startRawTouchForUserServiceOnIo(bound)
            }
            kbdOpened && useHidShellMouse -> {
                ControllerStateController.setInputModeLabel("Aktif (UHID + HID Shell)")
                Logger.log("Controller", "Perangkat keyboard UHID aktif; mouse virtual aktif via cadangan /system/bin/hid.")
                syncPressedKeyboardStateLocked()
                if (!wasUsingHidShell) {
                    startRawTouchForHidShellOnIo()
                }
            }
            kbdOpened -> {
                ControllerStateController.setInputModeLabel("Aktif (UHID)")
                Logger.log("Controller", "Perangkat keyboard virtual UHID aktif via Shizuku UserService.")
                Logger.log("Controller", "Mouse UHID & cadangan /system/bin/hid gagal ($mouseErr); mouse kembali memakai metode standar.")
                syncPressedKeyboardStateLocked()
            }
            mouseOpened -> {
                ControllerStateController.setInputModeLabel("Aktif (Mouse UHID)")
                Logger.log("Controller", "Keyboard UHID gagal dibuka ($kbdErr); keyboard memakai cadangan injectInputEvent.")
                Logger.log("Controller", "Perangkat mouse virtual UHID aktif via Shizuku UserService (mode kamera relatif).")
                startRawTouchForUserServiceOnIo(bound)
            }
            useHidShellMouse -> {
                unbindUhidServiceInternalPreserveHidShell()
                ControllerStateController.setInputModeLabel("Aktif (Mouse HID Shell)")
                Logger.log("Controller", "Keyboard UHID gagal dibuka ($kbdErr); mouse virtual aktif via cadangan /system/bin/hid.")
                if (!wasUsingHidShell) {
                    startRawTouchForHidShellOnIo()
                }
            }
            else -> {
                unbindUhidServiceInternal()
                ControllerStateController.setInputModeLabel("Aktif (Inject Cadangan)")
                Logger.log(
                    "Controller",
                    "UHID gagal dibuka (kbdErr=$kbdErr, mouseErr=$mouseErr); memakai cadangan injectInputEvent."
                )
            }
        }

        if (kbdOpened || useUhidMouse) {
            val diagService = if (kbdOpened || mouseOpened) bound else null
            scope.launch(ioDispatcher) {
                delay(350L)
                if (isControllerActive && sessionId == currentBindSessionId) {
                    logInputDevicesDiagnostics(diagService)
                }
            }
        }
    }

    fun deactivateController() {
        synchronized(stateLock) {
            isControllerActive = false
            useUhidMouse = false
            useHidShellMouse = false
            currentBindSessionId++
            resetMouseMotionStateLocked()
        }
        ControllerStateController.setUhidMouseActive(false)
        ControllerStateController.setRawTouchMouseActive(false)
        releaseAllPressed()
        scope.launch(ioDispatcher) {
            unbindUhidServiceInternal()
        }
    }

    fun destroy() {
        deactivateController()
        scope.cancel()
        inputExecutor.shutdown()
    }

    fun onButtonPressed(button: ControllerButtonConfig) {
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
        }
    }

    fun onButtonReleased(buttonId: String) {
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

    fun sendRelativeMouseMove(dx: Float, dy: Float) {
        val sens = ControllerConfigStore.cameraSensitivity.value
        val scaledDx = dx * sens
        val scaledDy = dy * sens
        if (scaledDx == 0f && scaledDy == 0f) return

        val shouldSchedule: Boolean
        synchronized(stateLock) {
            if (!isControllerActive || !useUhidMouse) return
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
            if (!isControllerActive || !useUhidMouse) {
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
            if (!isControllerActive || !useUhidMouse) return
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
            } else if (!isControllerActive || !useUhidMouse) {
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
            if (!isControllerActive || !useUhidMouse) return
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

    fun releaseAllPressed() {
        val mouseButtonsToRelease: List<Int>
        synchronized(stateLock) {
            mouseButtonsToRelease = pressedMouseButtons.values.distinct()
            pressedMouseButtons.clear()
            pressedKeyboardButtons.clear()
            controllerMouseButtonsMask = 0
            touchZoneMouseButtonsMask = 0
            resetMouseMotionStateLocked()
        }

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
        val service = uhidService
        if (useUhid && service != null) {
            try {
                service.sendKeyReport(0, ByteArray(0))
            } catch (_: Throwable) {}
        }
        if (useUhidMouse) {
            if (useHidShellMouse) {
                hidShellFallback.sendReport(0, 0, 0, 0)
            } else if (service != null) {
                try {
                    service.sendMouseReport(0, 0, 0, 0)
                } catch (_: Throwable) {}
            }
        }

        releaseFallbackHeldKeysOnIo()
    }

    private fun releaseFallbackHeldKeysOnIo() {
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

        val service = uhidService ?: return false

        val sent = try {
            service.sendMouseReport(buttonsMask, dx, dy, wheel)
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

        val err = readLastErrorSafe(service, "")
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
        pendingRawShellDx = 0
        pendingRawShellDy = 0
        rawShellFlushScheduled = false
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

    private fun updateActiveInputModeLabelLocked() {
        if (!isControllerActive) return
        val label = when {
            useUhid && useHidShellMouse -> "Aktif (UHID + HID Shell)"
            useUhid && useUhidMouse -> "Aktif (UHID + Mouse)"
            useUhid -> "Aktif (UHID)"
            useHidShellMouse -> "Aktif (Mouse HID Shell)"
            useUhidMouse -> "Aktif (Mouse UHID)"
            else -> "Aktif (Inject Cadangan)"
        }
        ControllerStateController.setInputModeLabel(label)
    }

    private fun readLastErrorSafe(service: IControllerUhidService, fallback: String): String {
        val err = try {
            service.lastError
        } catch (_: Throwable) {
            ""
        }
        return err.ifBlank { fallback }
    }

    private fun syncPressedKeyboardStateLocked() {
        val snapshot: List<ControllerButtonConfig>
        synchronized(stateLock) {
            snapshot = pressedKeyboardButtons.values.toList()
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

        val service = uhidService
        if (useUhid && service != null) {
            val sent = try {
                service.sendKeyReport(hidModifierMask, hidUsages.toByteArray())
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
                service.lastError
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
                val ctrlMask: Int
                val combinedMask: Int
                synchronized(stateLock) {
                    if (!isControllerActive || !useUhidMouse) return
                    controllerMouseButtonsMask = controllerMouseButtonsMask or bit
                    ctrlMask = controllerMouseButtonsMask
                    combinedMask = controllerMouseButtonsMask or touchZoneMouseButtonsMask
                }
                scope.launch(ioDispatcher) {
                    if (!useHidShellMouse) {
                        try {
                            uhidService?.setControllerMouseButtonsMask(ctrlMask)
                        } catch (_: Throwable) {}
                    }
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
                val ctrlMask: Int
                val combinedMask: Int
                synchronized(stateLock) {
                    controllerMouseButtonsMask = controllerMouseButtonsMask and bit.inv()
                    ctrlMask = controllerMouseButtonsMask
                    combinedMask = controllerMouseButtonsMask or touchZoneMouseButtonsMask
                }
                scope.launch(ioDispatcher) {
                    if (!useHidShellMouse) {
                        try {
                            uhidService?.setControllerMouseButtonsMask(ctrlMask)
                        } catch (_: Throwable) {}
                    }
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

    private suspend fun bindUhidServiceWithTimeout(sessionId: Long): IControllerUhidService? {
        uhidService?.let { existing ->
            val alive = try {
                existing.asBinder().isBinderAlive && existing.asBinder().pingBinder()
            } catch (_: Throwable) {
                false
            }
            if (alive) {
                Logger.log("Controller", "Tahap 2/4: memakai UserService yang sudah tersambung (0ms, binderAlive=true)")
                return existing
            }
            uhidService = null
        }

        val overallStartMs = SystemClock.uptimeMillis()

        for (attempt in 1..BIND_MAX_ATTEMPTS) {
            if (!isControllerActive || sessionId != currentBindSessionId) {
                return null
            }

            // Bersihkan binding lama sebelum memanggil bindUserService baru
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
                    val totalElapsedMs = (SystemClock.uptimeMillis() - overallStartMs).coerceAtLeast(0L)
                    val binderAlive = try {
                        service?.isBinderAlive == true
                    } catch (_: Throwable) {
                        false
                    }
                    val stub = if (service != null) IControllerUhidService.Stub.asInterface(service) else null
                    val isCurrent = isControllerActive &&
                        sessionId == currentBindSessionId &&
                        serviceConnection === this
                    if (!isCurrent || deferred.isCancelled) {
                        Logger.log(
                            "Controller",
                            "Tahap 2/4: onServiceConnected diabaikan (sesi usang/nonaktif, elapsed=${elapsedMs}ms)"
                        )
                        try {
                            Shizuku.unbindUserService(args, this, false)
                        } catch (_: Throwable) {}
                        return
                    }
                    if (stub == null) {
                        Logger.log(
                            "Controller",
                            "Tahap 2/4: onServiceConnected stub=null (${elapsedMs}ms) | " +
                                "name=${name?.flattenToShortString() ?: "null"} | binderAlive=$binderAlive"
                        )
                        if (!deferred.isCompleted) {
                            deferred.complete(null)
                        }
                        return
                    }

                    val arrivedLate = deferred.isCompleted
                    uhidService = stub
                    if (!arrivedLate) {
                        Logger.log(
                            "Controller",
                            "Tahap 2/4: onServiceConnected tersambung dalam ${elapsedMs}ms " +
                                "(total=${totalElapsedMs}ms, percobaan=$attempt/$BIND_MAX_ATTEMPTS) | " +
                                "name=${name?.flattenToShortString() ?: "null"} | binderAlive=$binderAlive | " +
                                "thread=${Thread.currentThread().name}"
                        )
                        deferred.complete(stub)
                    } else {
                        Logger.log(
                            "Controller",
                            "Tahap 2/4: onServiceConnected datang TERLAMBAT dalam ${elapsedMs}ms " +
                                "(total=${totalElapsedMs}ms, percobaan=$attempt/$BIND_MAX_ATTEMPTS) -> " +
                                "tetap pakai UHID & matikan cadangan hid | " +
                                "name=${name?.flattenToShortString() ?: "null"} | binderAlive=$binderAlive"
                        )
                        scope.launch(ioDispatcher) {
                            if (isControllerActive && sessionId == currentBindSessionId && uhidService === stub) {
                                configureBoundUhidServiceOnIo(stub, sessionId, isLateAttach = true)
                            }
                        }
                    }
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    val elapsedMs = (SystemClock.uptimeMillis() - bindStartMs).coerceAtLeast(0L)
                    Logger.log(
                        "Controller",
                        "UserService onServiceDisconnected (${elapsedMs}ms, percobaan=$attempt/$BIND_MAX_ATTEMPTS) | " +
                            "name=${name?.flattenToShortString() ?: "null"}"
                    )
                    if (serviceConnection !== this || sessionId != currentBindSessionId) {
                        return
                    }
                    uhidService = null
                    if (!deferred.isCompleted) {
                        deferred.complete(null)
                    }
                    val hadAnyUhid = useUhid || (useUhidMouse && !useHidShellMouse)
                    synchronized(stateLock) {
                        useUhid = false
                        if (!useHidShellMouse) {
                            useUhidMouse = false
                        }
                        resetMouseMotionStateLocked()
                    }
                    ControllerStateController.setUhidMouseActive(useUhidMouse)
                    ControllerStateController.setRawTouchMouseActive(false)
                    if (isControllerActive && hadAnyUhid) {
                        updateActiveInputModeLabelLocked()
                        Logger.log("Controller", "Koneksi UHID UserService terputus; kembali ke mode cadangan.")
                    }
                }

                override fun onBindingDied(name: ComponentName?) {
                    val elapsedMs = (SystemClock.uptimeMillis() - bindStartMs).coerceAtLeast(0L)
                    Logger.log(
                        "Controller",
                        "UserService onBindingDied (${elapsedMs}ms, percobaan=$attempt/$BIND_MAX_ATTEMPTS) | " +
                            "name=${name?.flattenToShortString() ?: "null"}"
                    )
                    if (serviceConnection !== this || sessionId != currentBindSessionId) {
                        return
                    }
                    uhidService = null
                    if (!deferred.isCompleted) {
                        deferred.complete(null)
                    }
                }

                override fun onNullBinding(name: ComponentName?) {
                    val elapsedMs = (SystemClock.uptimeMillis() - bindStartMs).coerceAtLeast(0L)
                    Logger.log(
                        "Controller",
                        "UserService onNullBinding (${elapsedMs}ms, percobaan=$attempt/$BIND_MAX_ATTEMPTS) | " +
                            "name=${name?.flattenToShortString() ?: "null"}"
                    )
                    if (serviceConnection !== this || sessionId != currentBindSessionId) {
                        return
                    }
                    uhidService = null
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
                "Tahap 1/4: bindUserService dipanggil (percobaan $attempt/$BIND_MAX_ATTEMPTS) | " +
                    "component=${component.flattenToShortString()} | suffix=$USER_SERVICE_SUFFIX | " +
                    "version=$serviceVersion | debuggable=${BuildConfig.DEBUG} | " +
                    "shizukuPing=$shizukuPing | shizukuPerm=$shizukuPerm | shizukuVer=$shizukuVer | " +
                    "thread=${Thread.currentThread().name} | isMainThread=$isMainThread"
            )

            var bindThrew = false
            try {
                Shizuku.bindUserService(args, conn)
            } catch (t: Throwable) {
                bindThrew = true
                Logger.log(
                    "Controller",
                    "Tahap 1/4 GAGAL (percobaan $attempt/$BIND_MAX_ATTEMPTS): Shizuku.bindUserService melempar ${t.javaClass.name}: ${t.message}"
                )
                if (serviceConnection === connRef) {
                    userServiceArgs = null
                    serviceConnection = null
                    bindDeferred = null
                }
                if (!deferred.isCompleted) deferred.complete(null)
            }

            if (!bindThrew) {
                val waitedBound = withTimeoutOrNull(BIND_TIMEOUT_MS) {
                    deferred.await()
                }
                if (waitedBound != null) {
                    return waitedBound
                }
                // Jika onServiceConnected selesai tepat saat batas waktu habis
                if (!deferred.complete(null)) {
                    val raceBound = uhidService
                    if (raceBound != null && isControllerActive && sessionId == currentBindSessionId) {
                        return raceBound
                    }
                }

                val elapsedMs = (SystemClock.uptimeMillis() - bindStartMs).coerceAtLeast(0L)
                val pingAfter = try { Shizuku.pingBinder() } catch (_: Throwable) { false }
                val permAfter = try {
                    pingAfter && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
                } catch (_: Throwable) { false }
                Logger.log(
                    "Controller",
                    "Tahap 2/4 GAGAL (percobaan $attempt/$BIND_MAX_ATTEMPTS): timeout menunggu onServiceConnected " +
                        "(${elapsedMs}ms / batas=${BIND_TIMEOUT_MS}ms) | shizukuPing=$pingAfter | shizukuPerm=$permAfter"
                )
            }

            if (attempt < BIND_MAX_ATTEMPTS && isControllerActive && sessionId == currentBindSessionId) {
                if (serviceConnection === connRef) {
                    userServiceArgs = null
                    serviceConnection = null
                    bindDeferred = null
                }
                try {
                    Shizuku.unbindUserService(args, connRef, false)
                } catch (_: Throwable) {}
                Logger.log(
                    "Controller",
                    "Tahap 2/4: mencoba ulang bindUserService (${attempt + 1}/$BIND_MAX_ATTEMPTS)..."
                )
                delay(300L)
                continue
            }

            // Pada percobaan terakhir yang timeout, biarkan binding tetap terpasang agar onServiceConnected yang datang terlambat tetap bisa diterima
            if (bindThrew && serviceConnection === connRef) {
                userServiceArgs = null
                serviceConnection = null
                bindDeferred = null
            }
            dumpUserServiceTimeoutLogcat()
            return null
        }
        return null
    }

    private fun unbindUhidServiceInternalPreserveHidShell() {
        val service = uhidService
        uhidService = null
        if (service != null) {
            try {
                service.stopRawTouchMouse()
            } catch (_: Throwable) {}
            try {
                service.closeKeyboard()
            } catch (_: Throwable) {}
            try {
                service.closeMouse()
            } catch (_: Throwable) {}
        }

        val args = userServiceArgs
        val conn = serviceConnection
        userServiceArgs = null
        serviceConnection = null
        bindDeferred = null

        if (args != null && conn != null) {
            try {
                Shizuku.unbindUserService(args, conn, true)
            } catch (_: Throwable) {}
        }
    }

    private fun unbindUhidServiceInternal() {
        stopRawTouchShellReaderOnIo()
        hidShellFallback.stop()
        val service = uhidService
        uhidService = null
        synchronized(stateLock) {
            useUhid = false
            useUhidMouse = false
            useHidShellMouse = false
            resetMouseMotionStateLocked()
        }
        ControllerStateController.setUhidMouseActive(false)
        ControllerStateController.setRawTouchMouseActive(false)
        if (service != null) {
            try {
                service.stopRawTouchMouse()
            } catch (_: Throwable) {}
            try {
                service.closeKeyboard()
            } catch (_: Throwable) {}
            try {
                service.closeMouse()
            } catch (_: Throwable) {}
        }

        val args = userServiceArgs
        val conn = serviceConnection
        userServiceArgs = null
        serviceConnection = null
        bindDeferred = null

        if (args != null && conn != null) {
            try {
                Shizuku.unbindUserService(args, conn, true)
            } catch (_: Throwable) {}
        }
    }

    private fun startRawTouchConfigObserver() {
        scope.launch(ioDispatcher) {
            merge(
                KeyboardDetector.keyboardState,
                ControllerStateController.controllerButtonRects,
                ControllerStateController.isUhidMouseActive,
                PointerServiceController.isServiceRunning,
                PointerModeController.mode,
                ControllerConfigStore.cameraSensitivity,
                ClickModeSettings.clickMode
            ).collect {
                pushRawTouchConfigOnIo()
            }
        }
    }

    private fun pushRawTouchConfigAsync() {
        scope.launch(ioDispatcher) {
            pushRawTouchConfigOnIo()
        }
    }

    private data class RawTouchSnapshotConfig(
        val width: Int,
        val height: Int,
        val rotation: Int,
        val sensitivity: Float,
        val clickMode: ClickMode,
        val routingActive: Boolean,
        val excludedRects: List<Rect>,
        val excludedFlat: IntArray
    )

    private fun buildRawTouchSnapshotConfig(): RawTouchSnapshotConfig {
        val w = fallbackScreenWidth.coerceAtLeast(1)
        val h = fallbackScreenHeight.coerceAtLeast(1)
        val rot = displayRotation
        val sens = ControllerConfigStore.cameraSensitivity.value
        val clickMode = ClickModeSettings.clickMode.value
        val routingActive = isControllerActive &&
            useUhidMouse &&
            PointerServiceController.isServiceRunning.value &&
            PointerModeController.mode.value == PointerMode.MOUSE &&
            !ControllerStateController.isEditMode.value

        val rects = ArrayList<Rect>()
        rects.addAll(ControllerStateController.controllerButtonRects.value)

        val kb = KeyboardDetector.getSnapshot()
        if (kb.visible && !kb.bounds.isEmpty && kb.bounds.height() >= PointerConfig.keyboardMinHeightPx) {
            val isDocked = kb.bounds.bottom >= (h - PointerConfig.keyboardDockedBottomTolerancePx) &&
                kb.bounds.width() >= (w * 0.9f)
            if (isDocked) {
                rects.add(Rect(0, kb.bounds.top.coerceIn(0, h), w, h))
            } else {
                val pad = PointerConfig.keyboardHolePaddingPx
                rects.add(
                    Rect(
                        (kb.bounds.left - pad).coerceIn(0, w),
                        (kb.bounds.top - pad).coerceIn(0, h),
                        (kb.bounds.right + pad).coerceIn(0, w),
                        (kb.bounds.bottom + pad).coerceIn(0, h)
                    )
                )
            }
        }

        val flat = IntArray(rects.size * 4)
        var idx = 0
        for (r in rects) {
            flat[idx++] = r.left
            flat[idx++] = r.top
            flat[idx++] = r.right
            flat[idx++] = r.bottom
        }

        return RawTouchSnapshotConfig(
            width = w,
            height = h,
            rotation = rot,
            sensitivity = sens,
            clickMode = clickMode,
            routingActive = routingActive,
            excludedRects = rects,
            excludedFlat = flat
        )
    }

    private fun pushRawTouchConfigOnIo() {
        val cfg = buildRawTouchSnapshotConfig()
        rawTouchShellReader?.updateConfig(
            screenWidth = cfg.width,
            screenHeight = cfg.height,
            rotation = cfg.rotation,
            sensitivity = cfg.sensitivity,
            clickMode = cfg.clickMode,
            routingActive = cfg.routingActive,
            excludedRects = cfg.excludedRects
        )
        val service = uhidService
        if (service != null && !useHidShellMouse) {
            try {
                service.updateTouchConfig(
                    cfg.width,
                    cfg.height,
                    cfg.rotation,
                    cfg.sensitivity,
                    cfg.clickMode.ordinal,
                    cfg.routingActive,
                    cfg.excludedFlat
                )
            } catch (_: Throwable) {}
        }
    }

    private fun startRawTouchForUserServiceOnIo(service: IControllerUhidService) {
        stopRawTouchShellReaderOnIo()
        val cfg = buildRawTouchSnapshotConfig()
        try {
            service.setControllerMouseButtonsMask(controllerMouseButtonsMask)
            service.updateTouchConfig(
                cfg.width,
                cfg.height,
                cfg.rotation,
                cfg.sensitivity,
                cfg.clickMode.ordinal,
                cfg.routingActive,
                cfg.excludedFlat
            )
            val launched = service.startRawTouchMouse(rawTouchCallback)
            if (launched) {
                Logger.log(
                    "Controller",
                    "Memulai pembaca /dev/input di thread terpisah ControllerUhidUserService..."
                )
            } else {
                val debugInfo = try {
                    service.rawTouchDebugInfo
                } catch (t: Throwable) {
                    "err:${t.message}"
                }
                ControllerStateController.setRawTouchMouseActive(false)
                Logger.log(
                    "Controller",
                    "Gagal memulai pembaca /dev/input di ControllerUhidUserService ($debugInfo); tetap memakai cara TouchZone sekarang."
                )
            }
        } catch (t: Throwable) {
            ControllerStateController.setRawTouchMouseActive(false)
            Logger.log(
                "Controller",
                "Error memulai pembaca /dev/input di ControllerUhidUserService (${t.message}); tetap memakai cara TouchZone sekarang."
            )
        }
    }

    private fun startRawTouchForHidShellOnIo() {
        stopRawTouchShellReaderOnIo()
        val cfg = buildRawTouchSnapshotConfig()
        val reader = RawTouchShellReader(
            onRelativeMove = { dx, dy ->
                enqueueRawShellMouseMove(dx, dy)
            },
            onMouseDragStart = { button ->
                val bit = buttonToHidMask(button)
                if (bit != 0) {
                    val combinedMask: Int
                    synchronized(stateLock) {
                        if (!isControllerActive || !useUhidMouse) return@RawTouchShellReader
                        touchZoneMouseButtonsMask = touchZoneMouseButtonsMask or bit
                        combinedMask = controllerMouseButtonsMask or touchZoneMouseButtonsMask
                    }
                    scope.launch(ioDispatcher) {
                        sendMouseReportOnIo(combinedMask, 0, 0, 0)
                    }
                    val btnLabel = if (button == MotionEvent.BUTTON_SECONDARY) "kanan" else "kiri"
                    Logger.log("Mouse", "UHID Mouse (/dev/input): drag $btnLabel mulai")
                }
            },
            onMouseDragEnd = { button, totalDx, totalDy, isCancel ->
                val bit = buttonToHidMask(button)
                if (bit != 0) {
                    val combinedMask: Int
                    synchronized(stateLock) {
                        touchZoneMouseButtonsMask = touchZoneMouseButtonsMask and bit.inv()
                        combinedMask = controllerMouseButtonsMask or touchZoneMouseButtonsMask
                    }
                    scope.launch(ioDispatcher) {
                        sendMouseReportOnIo(combinedMask, 0, 0, 0)
                    }
                    val btnLabel = if (button == MotionEvent.BUTTON_SECONDARY) "kanan" else "kiri"
                    Logger.log(
                        "Mouse",
                        "UHID Mouse (/dev/input): drag $btnLabel selesai (${totalDx.toInt()},${totalDy.toInt()})" +
                            if (isCancel) " [CANCEL]" else ""
                    )
                }
            },
            onMouseClick = { button ->
                dispatchRawTouchClick(button)
            },
            onMouseWheel = { vScroll ->
                sendMouseWheel(vScroll)
            },
            onUnexpectedStop = { reason ->
                ControllerStateController.setRawTouchMouseActive(false)
                Logger.log(
                    "Controller",
                    "Pembaca /dev/input berhenti ($reason); kembali memakai cara TouchZone sekarang."
                )
            }
        )
        rawTouchShellReader = reader
        val started = reader.start(
            screenWidth = cfg.width,
            screenHeight = cfg.height,
            rotation = cfg.rotation,
            sensitivity = cfg.sensitivity,
            clickMode = cfg.clickMode,
            routingActive = cfg.routingActive,
            excludedRects = cfg.excludedRects
        )
        if (started) {
            ControllerStateController.setRawTouchMouseActive(true)
            Logger.log(
                "Controller",
                "Jalur geseran /dev/input aktif via Shizuku shell | ${reader.getStatusSummary()}"
            )
        } else {
            rawTouchShellReader = null
            ControllerStateController.setRawTouchMouseActive(false)
            Logger.log(
                "Controller",
                "Gagal membuka /dev/input (${reader.getLastError()}); tetap memakai cara TouchZone sekarang."
            )
        }
    }

    private fun stopRawTouchShellReaderOnIo() {
        val reader = rawTouchShellReader ?: return
        rawTouchShellReader = null
        reader.stop()
    }

    private fun enqueueRawShellMouseMove(dx: Int, dy: Int) {
        if (dx == 0 && dy == 0) return
        val shouldSchedule: Boolean
        synchronized(stateLock) {
            if (!isControllerActive || !useUhidMouse) return
            pendingRawShellDx += dx
            pendingRawShellDy += dy
            shouldSchedule = !rawShellFlushScheduled
            if (shouldSchedule) {
                rawShellFlushScheduled = true
            }
        }
        if (shouldSchedule) {
            scope.launch(ioDispatcher) {
                flushRawShellMouseMoveOnIo()
            }
        }
    }

    private fun flushRawShellMouseMoveOnIo() {
        val stepX: Int
        val stepY: Int
        val buttonsMask: Int
        synchronized(stateLock) {
            rawShellFlushScheduled = false
            if (!isControllerActive || !useUhidMouse) {
                pendingRawShellDx = 0
                pendingRawShellDy = 0
                return
            }
            stepX = pendingRawShellDx
            stepY = pendingRawShellDy
            pendingRawShellDx = 0
            pendingRawShellDy = 0
            buttonsMask = controllerMouseButtonsMask or touchZoneMouseButtonsMask
        }
        if (stepX != 0 || stepY != 0) {
            sendMouseReportOnIo(buttonsMask, stepX, stepY, 0)
        }
    }

    private fun dispatchRawTouchClick(button: Int) {
        if (!isControllerActive || !useUhidMouse) return
        if (PointerService.triggerUhidMouseClickFromRawTouch(button)) {
            return
        }
        scope.launch(ioDispatcher) {
            if (sendTouchMouseButtonBlocking(button, true)) {
                delay(32L)
                sendTouchMouseButtonBlocking(button, false)
            }
        }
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

    private fun logInputDevicesDiagnostics(bound: IControllerUhidService?) {
        val updatedDiag = if (bound != null) {
            try {
                bound.mouseDebugInfo
            } catch (t: Throwable) {
                "err:${t.message}"
            }
        } else {
            hidShellFallback.getStatusSummary()
        }
        val ids = try {
            InputDevice.getDeviceIds()
        } catch (t: Throwable) {
            Logger.log("Controller", "Gagal membaca InputDevice.getDeviceIds(): ${t.message}")
            return
        }

        var foundUhidMouse = false
        val deviceLogs = ArrayList<String>(ids.size)
        for ((idx, id) in ids.withIndex()) {
            val dev = InputDevice.getDevice(id) ?: continue
            val isMouseSource = (dev.sources and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE
            val isMouseDev = (dev.name == "PointerTest Controller Mouse") ||
                (dev.vendorId == 0x1234 && dev.productId == 0x5679)
            if (isMouseDev && isMouseSource) {
                foundUhidMouse = true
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
            "Tahap 4/4: InputDevice check (total=${ids.size}): mouseUhidTerdaftar=${if (foundUhidMouse) "ya" else "TIDAK"} | $updatedDiag"
        )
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
