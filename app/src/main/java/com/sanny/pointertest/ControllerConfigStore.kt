package com.sanny.pointertest

import android.content.Context
import android.view.KeyEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object ControllerStateController {
    private val _isControllerOn = MutableStateFlow(false)
    val isControllerOn: StateFlow<Boolean> = _isControllerOn.asStateFlow()

    private val _isEditMode = MutableStateFlow(false)
    val isEditMode: StateFlow<Boolean> = _isEditMode.asStateFlow()

    private val _inputModeLabel = MutableStateFlow("Mati")
    val inputModeLabel: StateFlow<String> = _inputModeLabel.asStateFlow()

    fun setControllerOn(on: Boolean) {
        _isControllerOn.value = on
        if (!on && !_isEditMode.value) {
            _inputModeLabel.value = "Mati"
        }
    }

    fun setEditMode(editing: Boolean) {
        _isEditMode.value = editing
        if (!editing && !_isControllerOn.value) {
            _inputModeLabel.value = "Mati"
        }
    }

    fun setInputModeLabel(label: String) {
        _inputModeLabel.value = label
    }
}

object ControllerConfigStore {
    private const val PREFS_NAME = "controller_layout_prefs"
    private const val KEY_LAYOUT_JSON = "buttons_layout_json"

    private val _buttons = MutableStateFlow<List<ControllerButtonConfig>>(emptyList())
    val buttons: StateFlow<List<ControllerButtonConfig>> = _buttons.asStateFlow()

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
        _buttons.value = loaded
        isInitialized = true
        return loaded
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
    fun removeButton(context: Context, buttonId: String) {
        val current = ensureLoaded(context).filterNot { it.id == buttonId }
        commit(context, current)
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

    private fun defaultStarterButtons(): List<ControllerButtonConfig> {
        return listOf(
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
