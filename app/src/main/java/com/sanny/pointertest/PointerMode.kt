package com.sanny.pointertest

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import androidx.appcompat.app.AppCompatDelegate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import rikka.shizuku.Shizuku

enum class PointerMode {
    NORMAL,
    MOUSE
}

enum class PointerAppMode {
    NORMAL,
    APP_MOUSE,
    SYSTEM_MOUSE;

    fun toEngineMode(): PointerMode = when (this) {
        NORMAL -> PointerMode.NORMAL
        APP_MOUSE, SYSTEM_MOUSE -> PointerMode.MOUSE
    }

    fun displayName(): String = when (this) {
        NORMAL -> "Mode Biasa"
        APP_MOUSE -> "Mouse Aplikasi"
        SYSTEM_MOUSE -> "Mouse Sistem"
    }
}

/**
 * Singleton pengelola status mode pointer terpilih (NORMAL, APP_MOUSE, atau SYSTEM_MOUSE)
 * beserta mode internal PointerEngine (NORMAL atau MOUSE).
 * Pilihan mode disimpan permanen dan tidak pernah berpindah otomatis.
 */
object PointerModeController {

    private const val PREFS_NAME = "pointer_backend_prefs"
    private const val KEY_SELECTED_APP_MODE = "selected_app_mode"
    private const val KEY_LAST_MOUSE_APP_MODE = "last_mouse_app_mode"

    private val _appMode = MutableStateFlow(PointerAppMode.NORMAL)
    val appMode: StateFlow<PointerAppMode> = _appMode.asStateFlow()

    private val _mode = MutableStateFlow(PointerMode.NORMAL)
    val mode: StateFlow<PointerMode> = _mode.asStateFlow()

    private val _lastMouseAppMode = MutableStateFlow(PointerAppMode.APP_MOUSE)
    val lastMouseAppMode: StateFlow<PointerAppMode> = _lastMouseAppMode.asStateFlow()

    @Volatile
    private var isInitialized = false

    fun isShizukuReady(): Boolean {
        return try {
            Shizuku.pingBinder() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    @Synchronized
    fun ensureLoaded(context: Context): PointerAppMode {
        if (isInitialized) return _appMode.value
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedAppMode = parseAppMode(prefs.getString(KEY_SELECTED_APP_MODE, null))
        val savedLastMouse = parseMouseAppMode(prefs.getString(KEY_LAST_MOUSE_APP_MODE, null))
        val effectiveLastMouse = if (savedAppMode == PointerAppMode.APP_MOUSE || savedAppMode == PointerAppMode.SYSTEM_MOUSE) {
            savedAppMode
        } else {
            savedLastMouse
        }

        _lastMouseAppMode.value = effectiveLastMouse
        _appMode.value = savedAppMode
        _mode.value = savedAppMode.toEngineMode()
        ControllerStateController.syncUhidMouseRoutingForAppMode(savedAppMode)
        isInitialized = true
        return savedAppMode
    }

    @Synchronized
    fun setAppMode(context: Context?, targetMode: PointerAppMode): Boolean {
        val appCtx = context?.applicationContext
        if (appCtx != null && !isInitialized) {
            ensureLoaded(appCtx)
        }

        val prevMode = _appMode.value
        val nextLastMouse = if (targetMode == PointerAppMode.APP_MOUSE || targetMode == PointerAppMode.SYSTEM_MOUSE) {
            targetMode
        } else {
            _lastMouseAppMode.value
        }

        _lastMouseAppMode.value = nextLastMouse
        _appMode.value = targetMode
        _mode.value = targetMode.toEngineMode()
        isInitialized = true

        if (appCtx != null) {
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putString(KEY_SELECTED_APP_MODE, targetMode.name)
                .putString(KEY_LAST_MOUSE_APP_MODE, nextLastMouse.name)
                .apply()
        }

        ControllerStateController.syncUhidMouseRoutingForAppMode(targetMode)

        if (prevMode != targetMode) {
            Logger.log("Mode", "Mode pointer aktif: ${targetMode.name}")
            appCtx?.let { BasePointerTileService.requestBothTilesUpdate(it) }
        }
        return true
    }

    fun setMode(context: Context?, targetMode: PointerMode): Boolean {
        val resolved = when (targetMode) {
            PointerMode.NORMAL -> PointerAppMode.NORMAL
            PointerMode.MOUSE -> _lastMouseAppMode.value
        }
        return setAppMode(context, resolved)
    }

    fun cycleNextAppMode(context: Context?): PointerAppMode {
        val next = when (_appMode.value) {
            PointerAppMode.NORMAL -> PointerAppMode.APP_MOUSE
            PointerAppMode.APP_MOUSE -> PointerAppMode.SYSTEM_MOUSE
            PointerAppMode.SYSTEM_MOUSE -> PointerAppMode.NORMAL
        }
        setAppMode(context, next)
        return next
    }

    private fun parseAppMode(raw: String?): PointerAppMode {
        return when (raw) {
            PointerAppMode.APP_MOUSE.name -> PointerAppMode.APP_MOUSE
            PointerAppMode.SYSTEM_MOUSE.name -> PointerAppMode.SYSTEM_MOUSE
            else -> PointerAppMode.NORMAL
        }
    }

    private fun parseMouseAppMode(raw: String?): PointerAppMode {
        return when (raw) {
            PointerAppMode.SYSTEM_MOUSE.name -> PointerAppMode.SYSTEM_MOUSE
            else -> PointerAppMode.APP_MOUSE
        }
    }
}

/**
 * Pengaturan khusus Mode Biasa (disimpan terpisah dari mode mouse).
 */
object NormalModeSettings {
    private const val PREFS_NAME = "pointer_mode_normal_prefs"
    private const val KEY_SHOW_CURSOR = "show_cursor_in_normal"

    private val _showCursor = MutableStateFlow(true)
    val showCursor: StateFlow<Boolean> = _showCursor.asStateFlow()

    @Volatile
    private var isInitialized = false

    @Synchronized
    fun ensureLoaded(context: Context): Boolean {
        if (isInitialized) return _showCursor.value
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val value = prefs.getBoolean(KEY_SHOW_CURSOR, true)
        _showCursor.value = value
        isInitialized = true
        return value
    }

    fun setShowCursor(context: Context, enabled: Boolean): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_SHOW_CURSOR, enabled).apply()
        isInitialized = true
        if (_showCursor.value != enabled) {
            _showCursor.value = enabled
            Logger.log("ModeBiasa", "Tampilkan penunjuk layar: ${if (enabled) "YA" else "TIDAK"}")
        }
        return enabled
    }
}

enum class AppCursorStyle {
    ARROW,
    CIRCLE
}

enum class AppCursorColor(val fillColor: Int, val strokeColor: Int) {
    WHITE(Color.WHITE, Color.BLACK),
    BLUE(Color.parseColor("#3E91FF"), Color.WHITE),
    GREEN(Color.parseColor("#22C55E"), Color.BLACK),
    YELLOW(Color.parseColor("#FACC15"), Color.BLACK)
}

/**
 * Pengaturan tampilan pointer khusus Mouse Bawaan Aplikasi (disimpan terpisah).
 */
object AppMouseSettings {
    private const val PREFS_NAME = "pointer_mode_app_mouse_prefs"
    private const val KEY_CURSOR_STYLE = "cursor_style"
    private const val KEY_CURSOR_COLOR = "cursor_color"
    private const val KEY_CURSOR_SIZE_PERCENT = "cursor_size_percent"

    const val MIN_CURSOR_SIZE_PERCENT = 50
    const val MAX_CURSOR_SIZE_PERCENT = 200
    const val DEFAULT_CURSOR_SIZE_PERCENT = 100

    private val _cursorStyle = MutableStateFlow(AppCursorStyle.ARROW)
    val cursorStyle: StateFlow<AppCursorStyle> = _cursorStyle.asStateFlow()

    private val _cursorColor = MutableStateFlow(AppCursorColor.WHITE)
    val cursorColor: StateFlow<AppCursorColor> = _cursorColor.asStateFlow()

    private val _cursorSizePercent = MutableStateFlow(DEFAULT_CURSOR_SIZE_PERCENT)
    val cursorSizePercent: StateFlow<Int> = _cursorSizePercent.asStateFlow()

    @Volatile
    private var isInitialized = false

    @Synchronized
    fun ensureLoaded(context: Context) {
        if (isInitialized) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val styleRaw = prefs.getString(KEY_CURSOR_STYLE, AppCursorStyle.ARROW.name)
        _cursorStyle.value = if (styleRaw == AppCursorStyle.CIRCLE.name) {
            AppCursorStyle.CIRCLE
        } else {
            AppCursorStyle.ARROW
        }
        val colorRaw = prefs.getString(KEY_CURSOR_COLOR, AppCursorColor.WHITE.name)
        _cursorColor.value = AppCursorColor.entries.firstOrNull { it.name == colorRaw }
            ?: AppCursorColor.WHITE
        val sizeRaw = prefs.getInt(KEY_CURSOR_SIZE_PERCENT, DEFAULT_CURSOR_SIZE_PERCENT)
        _cursorSizePercent.value = sizeRaw.coerceIn(MIN_CURSOR_SIZE_PERCENT, MAX_CURSOR_SIZE_PERCENT)
        isInitialized = true
    }

    fun setCursorStyle(context: Context, style: AppCursorStyle) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_CURSOR_STYLE, style.name).apply()
        isInitialized = true
        if (_cursorStyle.value != style) {
            _cursorStyle.value = style
            Logger.log("MouseApp", "Bentuk pointer aplikasi: ${style.name}")
        }
    }

    fun setCursorColor(context: Context, color: AppCursorColor) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_CURSOR_COLOR, color.name).apply()
        isInitialized = true
        if (_cursorColor.value != color) {
            _cursorColor.value = color
            Logger.log("MouseApp", "Warna pointer aplikasi: ${color.name}")
        }
    }

    fun setCursorSizePercent(context: Context, sizePercent: Int) {
        val normalized = sizePercent.coerceIn(MIN_CURSOR_SIZE_PERCENT, MAX_CURSOR_SIZE_PERCENT)
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putInt(KEY_CURSOR_SIZE_PERCENT, normalized).apply()
        isInitialized = true
        _cursorSizePercent.value = normalized
    }
}

enum class AppThemeMode(val nightMode: Int) {
    SYSTEM(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM),
    LIGHT(AppCompatDelegate.MODE_NIGHT_NO),
    DARK(AppCompatDelegate.MODE_NIGHT_YES)
}

/**
 * Pengaturan umum aplikasi yang berlaku di semua mode (goyang untuk berhenti, tema).
 */
object GeneralAppSettings {
    private const val PREFS_NAME = "pointer_general_prefs"
    private const val KEY_SHAKE_TO_STOP = "shake_to_stop_enabled"
    private const val KEY_THEME_MODE = "app_theme_mode"

    private val _shakeToStopEnabled = MutableStateFlow(true)
    val shakeToStopEnabled: StateFlow<Boolean> = _shakeToStopEnabled.asStateFlow()

    private val _themeMode = MutableStateFlow(AppThemeMode.SYSTEM)
    val themeMode: StateFlow<AppThemeMode> = _themeMode.asStateFlow()

    @Volatile
    private var isInitialized = false

    @Synchronized
    fun ensureLoaded(context: Context) {
        if (isInitialized) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        _shakeToStopEnabled.value = prefs.getBoolean(KEY_SHAKE_TO_STOP, true)
        val themeRaw = prefs.getString(KEY_THEME_MODE, AppThemeMode.SYSTEM.name)
        _themeMode.value = AppThemeMode.entries.firstOrNull { it.name == themeRaw }
            ?: AppThemeMode.SYSTEM
        isInitialized = true
    }

    fun setShakeToStopEnabled(context: Context, enabled: Boolean) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_SHAKE_TO_STOP, enabled).apply()
        isInitialized = true
        if (_shakeToStopEnabled.value != enabled) {
            _shakeToStopEnabled.value = enabled
            Logger.log("Shake", "Goyang untuk berhenti: ${if (enabled) "NYALA" else "MATI"}")
        }
    }

    fun setThemeMode(context: Context, mode: AppThemeMode) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_THEME_MODE, mode.name).apply()
        isInitialized = true
        val changed = _themeMode.value != mode
        _themeMode.value = mode
        if (changed) {
            Logger.log("Tema", "Tema aplikasi: ${mode.name}")
        }
        applyTheme(mode)
    }

    fun applyTheme(mode: AppThemeMode = _themeMode.value) {
        if (AppCompatDelegate.getDefaultNightMode() != mode.nightMode) {
            AppCompatDelegate.setDefaultNightMode(mode.nightMode)
        }
    }
}

/**
 * Pengelola opsi "Hover real-time" untuk Mouse Bawaan Aplikasi.
 * Disimpan di SharedPreferences dengan kunci "hoverRealtime" (boolean, default false)
 * dan disinkronkan antara layar utama dan panel notifikasi melalui StateFlow.
 */
object HoverRealtimeSettings {
    private const val PREFS_NAME = "pointer_backend_prefs"
    const val KEY_HOVER_REALTIME = "hoverRealtime"

    private val _hoverRealtime = MutableStateFlow(false)
    val hoverRealtime: StateFlow<Boolean> = _hoverRealtime.asStateFlow()

    fun read(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val value = prefs.getBoolean(KEY_HOVER_REALTIME, false)
        if (_hoverRealtime.value != value) {
            _hoverRealtime.value = value
        }
        return value
    }

    fun set(context: Context, enabled: Boolean): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_HOVER_REALTIME, enabled).apply()
        if (_hoverRealtime.value != enabled) {
            _hoverRealtime.value = enabled
            Logger.log(
                "Mouse",
                "Opsi hover real-time: ${if (enabled) "NYALA" else "MATI"}"
            )
        }
        return enabled
    }

    fun toggle(context: Context): Boolean {
        val current = read(context)
        return set(context, !current)
    }
}

enum class ClickMode {
    SEIMBANG,
    CEPAT
}

/**
 * Pengelola opsi eksperimental "Gestur klik" untuk Mouse Bawaan Aplikasi.
 * Disimpan di SharedPreferences dengan kunci "clickMode" (SEIMBANG default atau CEPAT).
 */
object ClickModeSettings {
    private const val PREFS_NAME = "pointer_backend_prefs"
    const val KEY_CLICK_MODE = "clickMode"

    private val _clickMode = MutableStateFlow(ClickMode.SEIMBANG)
    val clickMode: StateFlow<ClickMode> = _clickMode.asStateFlow()

    fun read(context: Context): ClickMode {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_CLICK_MODE, ClickMode.SEIMBANG.name)
        val value = if (raw == ClickMode.CEPAT.name) ClickMode.CEPAT else ClickMode.SEIMBANG
        if (_clickMode.value != value) {
            _clickMode.value = value
        }
        return value
    }

    fun set(context: Context, mode: ClickMode): ClickMode {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_CLICK_MODE, mode.name).apply()
        if (_clickMode.value != mode) {
            _clickMode.value = mode
            Logger.log("Klik", "mode klik=${mode.name}")
        }
        return mode
    }
}
