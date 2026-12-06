package com.sanny.pointertest

import android.graphics.Rect
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Singleton untuk berbagi data tinggi dan batas keyboard IME dari AccessibilityService ke PointerService.
 */
object KeyboardDetector {
    data class KeyboardSnapshot(
        val visible: Boolean,
        val bounds: Rect,
        val updatedAtUptimeMs: Long
    )

    private val _keyboardHeight = MutableStateFlow(0)
    val keyboardHeight: StateFlow<Int> = _keyboardHeight.asStateFlow()

    private val _isServiceConnected = MutableStateFlow(false)
    val isServiceConnected: StateFlow<Boolean> = _isServiceConnected.asStateFlow()

    @Volatile
    private var snapshot = KeyboardSnapshot(
        visible = false,
        bounds = Rect(),
        updatedAtUptimeMs = 0L
    )

    private val lastLoggedBounds = Rect()

    fun getSnapshot(): KeyboardSnapshot = snapshot

    fun updateKeyboardState(
        heightPx: Int,
        visible: Boolean,
        bounds: Rect,
        screenWidth: Int,
        screenHeight: Int,
        isFocused: Boolean
    ) {
        val nowMs = SystemClock.uptimeMillis()
        val boundsCopy = Rect(bounds)
        snapshot = KeyboardSnapshot(
            visible = visible,
            bounds = boundsCopy,
            updatedAtUptimeMs = nowMs
        )

        val shouldLog = synchronized(lastLoggedBounds) {
            if (boundsCopy != lastLoggedBounds) {
                lastLoggedBounds.set(boundsCopy)
                true
            } else {
                false
            }
        }

        if (shouldLog) {
            Logger.log(
                "KeyboardDetector",
                "IME | tampil=${if (visible) "ya" else "tidak"} | " +
                    "batas=${boundsCopy.left},${boundsCopy.top},${boundsCopy.right},${boundsCopy.bottom} | " +
                    "tinggi=${boundsCopy.height()} | lebar=${boundsCopy.width()} | " +
                    "layar=$screenWidth x $screenHeight | " +
                    "jendelaTerfokus=${if (isFocused) "ya" else "tidak"}"
            )
        }

        updateKeyboardHeight(heightPx)
    }

    fun updateKeyboardHeight(heightPx: Int) {
        val sanitized = heightPx.coerceAtLeast(0)
        if (sanitized == 0 && snapshot.visible) {
            snapshot = KeyboardSnapshot(
                visible = false,
                bounds = Rect(),
                updatedAtUptimeMs = SystemClock.uptimeMillis()
            )
            synchronized(lastLoggedBounds) {
                lastLoggedBounds.setEmpty()
            }
        }
        if (_keyboardHeight.value != sanitized) {
            _keyboardHeight.value = sanitized
            Logger.log("KeyboardDetector", "Tinggi keyboard terbaca: ${sanitized}px")
        }
    }

    fun setConnected(connected: Boolean) {
        _isServiceConnected.value = connected
        Logger.log(
            "KeyboardDetector",
            "AccessibilityService status: ${if (connected) "AKTIF" else "NONAKTIF"}"
        )
    }
}
