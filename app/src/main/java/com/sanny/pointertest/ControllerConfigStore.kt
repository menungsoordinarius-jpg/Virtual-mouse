package com.sanny.pointertest

import android.content.Context
import android.graphics.Rect
import android.view.KeyEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt

enum class UhidClickMode {
    DOUBLE_TAP,
    INSTANT
}

object ControllerStateController {
    private val _isControllerOn = MutableStateFlow(false)
    val isControllerOn: StateFlow<Boolean> = _isControllerOn.asStateFlow()

    private val _isEditMode = MutableStateFlow(false)
    val isEditMode: StateFlow<Boolean> = _isEditMode.asStateFlow()

    private val _isControllerHidden = MutableStateFlow(false)
    val isControllerHidden: StateFlow<Boolean> = _isControllerHidden.asStateFlow()

    private val _isUhidHardwareReady = MutableStateFlow(false)
    val isUhidHardwareReady: StateFlow<Boolean> = _isUhidHardwareReady.asStateFlow()

    private val _isUhidMouseActive = MutableStateFlow(false)
    val isUhidMouseActive: StateFlow<Boolean> = _isUhidMouseActive.asStateFlow()

    private val _isRawTouchMouseActive = MutableStateFlow(false)
    val isRawTouchMouseActive: StateFlow<Boolean> = _isRawTouchMouseActive.asStateFlow()

    private val _isTouchLockGrabActive = MutableStateFlow(false)
    val isTouchLockGrabActive: StateFlow<Boolean> = _isTouchLockGrabActive.asStateFlow()

    private val _hasRawTouchFingerDown = MutableStateFlow(false)
    val hasRawTouchFingerDown: StateFlow<Boolean> = _hasRawTouchFingerDown.asStateFlow()

    private val _controllerButtonRects = MutableStateFlow<List<Rect>>(emptyList())
    val controllerButtonRects: StateFlow<List<Rect>> = _controllerButtonRects.asStateFlow()

    @Volatile
    var rawControllerTargets: List<RawControllerTarget> = emptyList()
        private set

    @Volatile
    var controllerEditForwardRects: List<Rect> = emptyList()
        private set

    private val _latchedButtonIds = MutableStateFlow<Set<String>>(emptySet())
    val latchedButtonIds: StateFlow<Set<String>> = _latchedButtonIds.asStateFlow()

    private val _inputModeLabel = MutableStateFlow("Mati")
    val inputModeLabel: StateFlow<String> = _inputModeLabel.asStateFlow()

    fun setControllerOn(on: Boolean) {
        _isControllerOn.value = on
        if (!on) {
            _isControllerHidden.value = false
            _latchedButtonIds.value = emptySet()
            _controllerButtonRects.value = emptyList()
            rawControllerTargets = emptyList()
            if (!_isEditMode.value) {
                _inputModeLabel.value = "Mati"
            }
        } else {
            _isControllerHidden.value = false
        }
    }

    fun setEditMode(editing: Boolean) {
        _isEditMode.value = editing
        if (editing) {
            _latchedButtonIds.value = emptySet()
        } else {
            controllerEditForwardRects = emptyList()
            if (!_isControllerOn.value) {
                _inputModeLabel.value = "Mati"
            }
        }
    }

    fun setLatchedButtonIds(ids: Set<String>) {
        _latchedButtonIds.value = ids
    }

    fun setControllerHidden(hidden: Boolean) {
        _isControllerHidden.value = hidden
        if (hidden) {
            _latchedButtonIds.value = emptySet()
        }
    }

    fun toggleControllerHidden(): Boolean {
        val next = !_isControllerHidden.value
        _isControllerHidden.value = next
        return next
    }

    fun setUhidMouseActive(active: Boolean) {
        _isUhidHardwareReady.value = active
        _isUhidMouseActive.value = active &&
            (PointerModeController.appMode.value == PointerAppMode.SYSTEM_MOUSE)
        if (!active) {
            _isRawTouchMouseActive.value = false
            _isTouchLockGrabActive.value = false
            _hasRawTouchFingerDown.value = false
        }
    }

    fun syncUhidMouseRoutingForAppMode(appMode: PointerAppMode) {
        val active = _isUhidHardwareReady.value &&
            (appMode == PointerAppMode.SYSTEM_MOUSE)
        _isUhidMouseActive.value = active
        if (!active) {
            _isTouchLockGrabActive.value = false
            _hasRawTouchFingerDown.value = false
        }
    }

    fun setRawTouchMouseActive(active: Boolean) {
        _isRawTouchMouseActive.value = active
        if (!active && !_isTouchLockGrabActive.value) {
            _hasRawTouchFingerDown.value = false
        }
    }

    fun setTouchLockGrabActive(active: Boolean) {
        _isTouchLockGrabActive.value = active
        if (!active && !_isRawTouchMouseActive.value) {
            _hasRawTouchFingerDown.value = false
        }
    }

    fun setRawTouchFingerDown(down: Boolean) {
        _hasRawTouchFingerDown.value = down
    }

    fun setControllerButtonRects(rects: List<Rect>) {
        _controllerButtonRects.value = rects.map { Rect(it) }
    }

    fun setRawControllerTargets(targets: List<RawControllerTarget>) {
        rawControllerTargets = targets
    }

    fun setControllerEditForwardRects(rects: List<Rect>) {
        controllerEditForwardRects = rects.map { Rect(it) }
    }

    fun setInputModeLabel(label: String) {
        _inputModeLabel.value = label
    }
}

sealed class RawControllerTarget {
    abstract val id: String
    abstract val left: Int
    abstract val top: Int
    abstract val right: Int
    abstract val bottom: Int

    fun contains(px: Int, py: Int): Boolean {
        return px in left until right && py in top until bottom
    }

    class ButtonTarget(
        override val id: String,
        override val left: Int,
        override val top: Int,
        override val right: Int,
        override val bottom: Int,
        val config: ControllerButtonConfig,
        val view: ControllerButtonView
    ) : RawControllerTarget()

    class JoystickTarget(
        override val id: String,
        override val left: Int,
        override val top: Int,
        override val right: Int,
        override val bottom: Int,
        val config: ControllerJoystickConfig,
        val view: ControllerJoystickView
    ) : RawControllerTarget()
}

object ControllerConfigStore {
    private const val PREFS_NAME = "controller_layout_prefs"
    private const val KEY_LAYOUT_JSON = "buttons_layout_json"
    private const val KEY_JOYSTICKS_JSON = "joysticks_layout_json"
    private const val KEY_CAMERA_SENSITIVITY = "camera_sensitivity"
    private const val KEY_UHID_CLICK_MODE = "uhid_click_mode"
    private const val KEY_UHID_DOUBLE_TAP_WAIT_MS = "uhid_double_tap_wait_ms"
    private const val KEY_BUTTON_SCALE_PERCENT = "button_scale_percent"
    private const val KEY_SYSTEM_TOUCH_LOCK_ENABLED = "system_touch_lock_enabled"
    private const val KEY_SYSTEM_TOUCH_LOCK_FORWARD_KEYBOARD = "system_touch_lock_forward_keyboard"
    private const val KEY_SYSTEM_TOUCH_LOCK_FORWARD_EDGES = "system_touch_lock_forward_edges"
    private const val KEY_SYSTEM_TOUCH_LOCK_EDGE_WIDTH_DP = "system_touch_lock_edge_width_dp"
    private const val KEY_HIDE_FROM_RECORDING = "hide_controller_from_recording"

    const val MIN_CAMERA_SENSITIVITY = 0.2f
    const val MAX_CAMERA_SENSITIVITY = 3.0f
    const val DEFAULT_CAMERA_SENSITIVITY = 1.0f

    const val MIN_UHID_DOUBLE_TAP_WAIT_MS = 120
    const val MAX_UHID_DOUBLE_TAP_WAIT_MS = 300
    const val DEFAULT_UHID_DOUBLE_TAP_WAIT_MS = 180

    const val MIN_BUTTON_SCALE_PERCENT = 50
    const val MAX_BUTTON_SCALE_PERCENT = 300
    const val DEFAULT_BUTTON_SCALE_PERCENT = 100

    const val MIN_TOUCH_LOCK_EDGE_WIDTH_DP = 16
    const val MAX_TOUCH_LOCK_EDGE_WIDTH_DP = 80
    const val DEFAULT_TOUCH_LOCK_EDGE_WIDTH_DP = 32

    private val _buttons = MutableStateFlow<List<ControllerButtonConfig>>(emptyList())
    val buttons: StateFlow<List<ControllerButtonConfig>> = _buttons.asStateFlow()

    private val _joysticks = MutableStateFlow<List<ControllerJoystickConfig>>(emptyList())
    val joysticks: StateFlow<List<ControllerJoystickConfig>> = _joysticks.asStateFlow()

    private val _cameraSensitivity = MutableStateFlow(DEFAULT_CAMERA_SENSITIVITY)
    val cameraSensitivity: StateFlow<Float> = _cameraSensitivity.asStateFlow()

    private val _uhidClickMode = MutableStateFlow(UhidClickMode.DOUBLE_TAP)
    val uhidClickMode: StateFlow<UhidClickMode> = _uhidClickMode.asStateFlow()

    private val _uhidDoubleTapWaitMs = MutableStateFlow(DEFAULT_UHID_DOUBLE_TAP_WAIT_MS)
    val uhidDoubleTapWaitMs: StateFlow<Int> = _uhidDoubleTapWaitMs.asStateFlow()

    private val _buttonScalePercent = MutableStateFlow(DEFAULT_BUTTON_SCALE_PERCENT)
    val buttonScalePercent: StateFlow<Int> = _buttonScalePercent.asStateFlow()

    private val _systemTouchLockEnabled = MutableStateFlow(false)
    val systemTouchLockEnabled: StateFlow<Boolean> = _systemTouchLockEnabled.asStateFlow()

    private val _systemTouchLockForwardKeyboard = MutableStateFlow(true)
    val systemTouchLockForwardKeyboard: StateFlow<Boolean> = _systemTouchLockForwardKeyboard.asStateFlow()

    private val _systemTouchLockForwardEdges = MutableStateFlow(true)
    val systemTouchLockForwardEdges: StateFlow<Boolean> = _systemTouchLockForwardEdges.asStateFlow()

    private val _systemTouchLockEdgeWidthDp = MutableStateFlow(DEFAULT_TOUCH_LOCK_EDGE_WIDTH_DP)
    val systemTouchLockEdgeWidthDp: StateFlow<Int> = _systemTouchLockEdgeWidthDp.asStateFlow()

    private val _hideFromRecording = MutableStateFlow(true)
    val hideFromRecording: StateFlow<Boolean> = _hideFromRecording.asStateFlow()

    @Volatile
    private var isInitialized = false

    @Synchronized
    fun ensureLoaded(context: Context): List<ControllerButtonConfig> {
        if (isInitialized) return _buttons.value
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val loaded = if (prefs.contains(KEY_LAYOUT_JSON)) {
            val raw = prefs.getString(KEY_LAYOUT_JSON, "[]") ?: "[]"
            try {
                ControllerKeyCatalog.decodeListFromJson(raw)
            } catch (t: Throwable) {
                Logger.log("Controller", "Gagal membaca tata letak tombol: ${t.message}")
                defaultStarterButtons()
            }
        } else {
            defaultStarterButtons().also { defaults ->
                saveInternal(context, defaults)
            }
        }
        val loadedJoysticks = if (prefs.contains(KEY_JOYSTICKS_JSON)) {
            val rawJoy = prefs.getString(KEY_JOYSTICKS_JSON, "[]") ?: "[]"
            try {
                ControllerKeyCatalog.decodeJoystickListFromJson(rawJoy)
            } catch (t: Throwable) {
                Logger.log("Controller", "Gagal membaca tata letak joystick: ${t.message}")
                emptyList()
            }
        } else {
            emptyList()
        }

        val storedSensitivity = prefs.getFloat(KEY_CAMERA_SENSITIVITY, DEFAULT_CAMERA_SENSITIVITY)
        _cameraSensitivity.value = normalizeSensitivity(storedSensitivity)

        val storedClickMode = prefs.getString(KEY_UHID_CLICK_MODE, UhidClickMode.DOUBLE_TAP.name)
        _uhidClickMode.value = if (storedClickMode == UhidClickMode.INSTANT.name) {
            UhidClickMode.INSTANT
        } else {
            UhidClickMode.DOUBLE_TAP
        }
        val storedWaitMs = prefs.getInt(KEY_UHID_DOUBLE_TAP_WAIT_MS, DEFAULT_UHID_DOUBLE_TAP_WAIT_MS)
        _uhidDoubleTapWaitMs.value = normalizeDoubleTapWaitMs(storedWaitMs)

        val storedButtonScale = prefs.getInt(KEY_BUTTON_SCALE_PERCENT, DEFAULT_BUTTON_SCALE_PERCENT)
        _buttonScalePercent.value = normalizeButtonScalePercent(storedButtonScale)

        _systemTouchLockEnabled.value = prefs.getBoolean(KEY_SYSTEM_TOUCH_LOCK_ENABLED, false)
        _systemTouchLockForwardKeyboard.value = prefs.getBoolean(KEY_SYSTEM_TOUCH_LOCK_FORWARD_KEYBOARD, true)
        _systemTouchLockForwardEdges.value = prefs.getBoolean(KEY_SYSTEM_TOUCH_LOCK_FORWARD_EDGES, true)
        val storedEdgeWidthDp = prefs.getInt(KEY_SYSTEM_TOUCH_LOCK_EDGE_WIDTH_DP, DEFAULT_TOUCH_LOCK_EDGE_WIDTH_DP)
        _systemTouchLockEdgeWidthDp.value = normalizeTouchLockEdgeWidthDp(storedEdgeWidthDp)
        _hideFromRecording.value = prefs.getBoolean(KEY_HIDE_FROM_RECORDING, true)

        _buttons.value = loaded
        _joysticks.value = loadedJoysticks
        isInitialized = true
        return loaded
    }

    @Synchronized
    fun ensureJoysticksLoaded(context: Context): List<ControllerJoystickConfig> {
        ensureLoaded(context)
        return _joysticks.value
    }

    fun setCameraSensitivity(context: Context, sensitivity: Float) {
        val normalized = normalizeSensitivity(sensitivity)
        _cameraSensitivity.value = normalized
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putFloat(KEY_CAMERA_SENSITIVITY, normalized).apply()
    }

    fun setUhidClickMode(context: Context, mode: UhidClickMode) {
        val prev = _uhidClickMode.value
        _uhidClickMode.value = mode
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_UHID_CLICK_MODE, mode.name).apply()
        if (prev != mode) {
            Logger.log("Controller", "Cara klik UHID=${mode.name}")
        }
    }

    fun setUhidDoubleTapWaitMs(context: Context, waitMs: Int) {
        val normalized = normalizeDoubleTapWaitMs(waitMs)
        _uhidDoubleTapWaitMs.value = normalized
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putInt(KEY_UHID_DOUBLE_TAP_WAIT_MS, normalized).apply()
    }

    fun setButtonScalePercent(context: Context, scalePercent: Int) {
        val normalized = normalizeButtonScalePercent(scalePercent)
        _buttonScalePercent.value = normalized
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putInt(KEY_BUTTON_SCALE_PERCENT, normalized).apply()
    }

    fun setSystemTouchLockEnabled(context: Context, enabled: Boolean) {
        val prev = _systemTouchLockEnabled.value
        _systemTouchLockEnabled.value = enabled
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_SYSTEM_TOUCH_LOCK_ENABLED, enabled).apply()
        if (prev != enabled) {
            Logger.log("Controller", "Kunci sentuh (eksperimental)=${if (enabled) "ON" else "OFF"}")
        }
    }

    fun setSystemTouchLockForwardKeyboard(context: Context, enabled: Boolean) {
        val prev = _systemTouchLockForwardKeyboard.value
        _systemTouchLockForwardKeyboard.value = enabled
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_SYSTEM_TOUCH_LOCK_FORWARD_KEYBOARD, enabled).apply()
        if (prev != enabled) {
            Logger.log("Controller", "Teruskan sentuhan keyboard=${if (enabled) "ON" else "OFF"}")
        }
    }

    fun setSystemTouchLockForwardEdges(context: Context, enabled: Boolean) {
        val prev = _systemTouchLockForwardEdges.value
        _systemTouchLockForwardEdges.value = enabled
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_SYSTEM_TOUCH_LOCK_FORWARD_EDGES, enabled).apply()
        if (prev != enabled) {
            Logger.log("Controller", "Teruskan sentuhan tepi layar=${if (enabled) "ON" else "OFF"}")
        }
    }

    fun setSystemTouchLockEdgeWidthDp(context: Context, widthDp: Int) {
        val normalized = normalizeTouchLockEdgeWidthDp(widthDp)
        _systemTouchLockEdgeWidthDp.value = normalized
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putInt(KEY_SYSTEM_TOUCH_LOCK_EDGE_WIDTH_DP, normalized).apply()
    }

    fun setHideFromRecording(context: Context, enabled: Boolean) {
        val prev = _hideFromRecording.value
        _hideFromRecording.value = enabled
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_HIDE_FROM_RECORDING, enabled).apply()
        if (prev != enabled) {
            Logger.log("Controller", "Sembunyikan controller dari rekaman=${if (enabled) "ON" else "OFF"}")
        }
    }

    private fun normalizeDoubleTapWaitMs(waitMs: Int): Int {
        return waitMs.coerceIn(MIN_UHID_DOUBLE_TAP_WAIT_MS, MAX_UHID_DOUBLE_TAP_WAIT_MS)
    }

    private fun normalizeButtonScalePercent(scalePercent: Int): Int {
        return scalePercent.coerceIn(MIN_BUTTON_SCALE_PERCENT, MAX_BUTTON_SCALE_PERCENT)
    }

    private fun normalizeTouchLockEdgeWidthDp(widthDp: Int): Int {
        return widthDp.coerceIn(MIN_TOUCH_LOCK_EDGE_WIDTH_DP, MAX_TOUCH_LOCK_EDGE_WIDTH_DP)
    }

    private fun normalizeSensitivity(value: Float): Float {
        if (!value.isFinite()) return DEFAULT_CAMERA_SENSITIVITY
        val stepped = (value * 10f).roundToInt() / 10f
        return stepped.coerceIn(MIN_CAMERA_SENSITIVITY, MAX_CAMERA_SENSITIVITY)
    }

    fun hasEditButton(list: List<ControllerButtonConfig> = _buttons.value): Boolean {
        return list.any { it.actionType == ControllerActionType.EDIT }
    }

    @Synchronized
    fun restoreEditButton(context: Context): Boolean {
        val current = ensureLoaded(context).toMutableList()
        if (hasEditButton(current)) return false
        current.add(defaultEditButtonConfig())
        commit(context, current)
        Logger.log("Controller", "Tombol Edit dipulihkan ke tata letak.")
        return true
    }

    @Synchronized
    fun addButton(context: Context, config: ControllerButtonConfig) {
        val current = ensureLoaded(context).toMutableList()
        current.add(config)
        commit(context, current)
    }

    @Synchronized
    fun updateButton(context: Context, config: ControllerButtonConfig) {
        val current = ensureLoaded(context).toMutableList()
        val idx = current.indexOfFirst { it.id == config.id }
        if (idx >= 0) {
            current[idx] = config
        } else {
            current.add(config)
        }
        commit(context, current)
    }

    @Synchronized
    fun removeButton(context: Context, buttonId: String): Boolean {
        val current = ensureLoaded(context)
        val target = current.firstOrNull { it.id == buttonId } ?: return false
        if (ControllerStateController.isControllerHidden.value &&
            target.actionType == ControllerActionType.HIDE
        ) {
            Logger.log("Controller", "Tombol Hide tidak dapat dihapus saat controller tersembunyi.")
            return false
        }
        commit(context, current.filterNot { it.id == buttonId })
        return true
    }

    @Synchronized
    fun moveButton(context: Context, buttonId: String, xRatio: Float, yRatio: Float) {
        val current = ensureLoaded(context).toMutableList()
        val idx = current.indexOfFirst { it.id == buttonId }
        if (idx >= 0) {
            current[idx] = current[idx].copy(
                xRatio = xRatio.coerceIn(0f, 1f),
                yRatio = yRatio.coerceIn(0f, 1f)
            )
            commit(context, current)
        }
    }

    private fun commit(context: Context, updated: List<ControllerButtonConfig>) {
        _buttons.value = updated
        saveInternal(context, updated)
    }

    private fun saveInternal(context: Context, list: List<ControllerButtonConfig>) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_LAYOUT_JSON, ControllerKeyCatalog.encodeListToJson(list)).apply()
    }

    @Synchronized
    fun addJoystick(context: Context, config: ControllerJoystickConfig) {
        val current = ensureJoysticksLoaded(context).toMutableList()
        current.add(config)
        commitJoysticks(context, current)
    }

    @Synchronized
    fun updateJoystick(context: Context, config: ControllerJoystickConfig) {
        val current = ensureJoysticksLoaded(context).toMutableList()
        val idx = current.indexOfFirst { it.id == config.id }
        if (idx >= 0) {
            current[idx] = config
        } else {
            current.add(config)
        }
        commitJoysticks(context, current)
    }

    @Synchronized
    fun removeJoystick(context: Context, joystickId: String) {
        val current = ensureJoysticksLoaded(context).filterNot { it.id == joystickId }
        commitJoysticks(context, current)
    }

    @Synchronized
    fun moveJoystick(context: Context, joystickId: String, xRatio: Float, yRatio: Float) {
        val current = ensureJoysticksLoaded(context).toMutableList()
        val idx = current.indexOfFirst { it.id == joystickId }
        if (idx >= 0) {
            val item = current[idx]
            val clampedX = xRatio.coerceIn(0f, 1f)
            val clampedY = yRatio.coerceIn(0f, 1f)
            current[idx] = if (item.mode == ControllerJoystickMode.FLOATING) {
                item.copy(areaXRatio = clampedX, areaYRatio = clampedY)
            } else {
                item.copy(xRatio = clampedX, yRatio = clampedY)
            }
            commitJoysticks(context, current)
        }
    }

    private fun commitJoysticks(context: Context, updated: List<ControllerJoystickConfig>) {
        _joysticks.value = updated
        saveJoysticksInternal(context, updated)
    }

    private fun saveJoysticksInternal(context: Context, list: List<ControllerJoystickConfig>) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_JOYSTICKS_JSON, ControllerKeyCatalog.encodeJoystickListToJson(list)).apply()
    }

    private fun defaultEditButtonConfig(): ControllerButtonConfig {
        return ControllerButtonConfig(
            id = "default_edit",
            label = "Edit",
            xRatio = 0.50f,
            yRatio = 0.06f,
            sizeDp = 52,
            alphaPercent = 80,
            actionType = ControllerActionType.EDIT
        )
    }

    private fun defaultStarterButtons(): List<ControllerButtonConfig> {
        return listOf(
            defaultEditButtonConfig(),
            ControllerButtonConfig(
                id = "default_space",
                label = "SPACE",
                xRatio = 0.88f,
                yRatio = 0.72f,
                sizeDp = 72,
                alphaPercent = 75,
                actionType = ControllerActionType.KEYBOARD,
                keyCode = KeyEvent.KEYCODE_SPACE
            ),
            ControllerButtonConfig(
                id = "default_shift",
                label = "Shift",
                xRatio = 0.12f,
                yRatio = 0.75f,
                sizeDp = 64,
                alphaPercent = 75,
                actionType = ControllerActionType.KEYBOARD,
                keyCode = KeyEvent.KEYCODE_SHIFT_LEFT
            ),
            ControllerButtonConfig(
                id = "default_e",
                label = "E",
                xRatio = 0.88f,
                yRatio = 0.45f,
                sizeDp = 60,
                alphaPercent = 75,
                actionType = ControllerActionType.KEYBOARD,
                keyCode = KeyEvent.KEYCODE_E
            ),
            ControllerButtonConfig(
                id = "default_esc",
                label = "Esc",
                xRatio = 0.08f,
                yRatio = 0.14f,
                sizeDp = 56,
                alphaPercent = 75,
                actionType = ControllerActionType.KEYBOARD,
                keyCode = KeyEvent.KEYCODE_ESCAPE
            )
        )
    }
}
