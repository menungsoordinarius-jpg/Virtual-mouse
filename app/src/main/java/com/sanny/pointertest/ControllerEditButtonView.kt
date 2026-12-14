package com.sanny.pointertest

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.MotionEvent
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Tombol Edit melayang di atas aplikasi apa pun saat Controller ON.
 * - Ketuk singkat: masuk ke mode Edit controller di tempat.
 * - Tahan (~320 ms) lalu geser: memindahkan posisi tombol & menyimpannya.
 * - Mendukung sentuhan normal Android maupun sentuhan mentah (Kunci Sentuh EVIOCGRAB)
 *   serta menolak seluruh event mouse (hanya menerima jari).
 */
@SuppressLint("ViewConstructor")
class ControllerEditButtonView(
    context: Context
) : FrameLayout(context) {

    companion object {
        private const val HOLD_TO_DRAG_MS = 320L

        fun computeWindowSizePx(context: Context, sizeDp: Int): Pair<Int, Int> {
            val clampedDp = sizeDp.coerceIn(
                ControllerConfigStore.MIN_EDIT_BUTTON_SIZE_DP,
                ControllerConfigStore.MAX_EDIT_BUTTON_SIZE_DP
            )
            val density = context.resources.displayMetrics.density
            val heightPx = (clampedDp * density).roundToInt().coerceAtLeast(24)
            val widthPx = ((clampedDp * 1.55f) * density).roundToInt().coerceAtLeast(heightPx)
            return Pair(widthPx, heightPx)
        }
    }

    var onEditTap: (() -> Unit)? = null
    var onDragMove: ((Float, Float) -> Unit)? = null
    var onDragEnd: (() -> Unit)? = null

    @Volatile
    var isCurrentlyDragging: Boolean = false
        private set

    private var sizeDp: Int = ControllerConfigStore.DEFAULT_EDIT_BUTTON_SIZE_DP
    private var alphaPercent: Int = ControllerConfigStore.DEFAULT_EDIT_BUTTON_ALPHA_PERCENT

    private val mainHandler = Handler(Looper.getMainLooper())
    private val bgDrawable = GradientDrawable()
    private val iconView: ImageView
    private val labelView: TextView
    private val touchSlopPx = 8f * resources.displayMetrics.density

    private var isPointerActive = false
    private var isPressedVisual = false
    private var movedBeforeHold = false
    private var downScreenX = 0f
    private var downScreenY = 0f
    private var lastScreenX = 0f
    private var lastScreenY = 0f
    private var touchToken = 0L
    private var pendingHoldRunnable: Runnable? = null

    init {
        isClickable = true
        isFocusable = false
        contentDescription = context.getString(R.string.controller_floating_edit_cd)
        tag = "controller_floating_edit_button"

        val density = resources.displayMetrics.density
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            val hPad = (6 * density).roundToInt().coerceAtLeast(2)
            val vPad = (4 * density).roundToInt().coerceAtLeast(2)
            setPadding(hPad, vPad, hPad, vPad)
        }

        iconView = ImageView(context).apply {
            setImageResource(R.drawable.ic_edit_pencil)
            setColorFilter(Color.WHITE)
            contentDescription = null
            scaleType = ImageView.ScaleType.FIT_CENTER
        }

        labelView = TextView(context).apply {
            text = context.getString(R.string.controller_floating_edit_label)
            setTextColor(Color.WHITE)
            maxLines = 1
            paint.isFakeBoldText = true
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            includeFontPadding = false
        }

        val iconParams = LinearLayout.LayoutParams(
            (16 * density).roundToInt(),
            (16 * density).roundToInt()
        ).apply {
            marginEnd = (4 * density).roundToInt().coerceAtLeast(2)
        }
        row.addView(iconView, iconParams)
        row.addView(
            labelView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        addView(
            row,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
        background = bgDrawable
        applyVisualState()
    }

    fun updateAppearance(newSizeDp: Int, newAlphaPercent: Int) {
        sizeDp = newSizeDp.coerceIn(
            ControllerConfigStore.MIN_EDIT_BUTTON_SIZE_DP,
            ControllerConfigStore.MAX_EDIT_BUTTON_SIZE_DP
        )
        alphaPercent = newAlphaPercent.coerceIn(
            ControllerConfigStore.MIN_EDIT_BUTTON_ALPHA_PERCENT,
            ControllerConfigStore.MAX_EDIT_BUTTON_ALPHA_PERCENT
        )
        applyVisualState()
    }

    fun forceCancelInteraction() {
        val wasDragging = isCurrentlyDragging
        clearPendingHold()
        isPointerActive = false
        isCurrentlyDragging = false
        isPressedVisual = false
        movedBeforeHold = false
        applyVisualState()
        if (wasDragging) {
            onDragEnd?.invoke()
        }
    }

    fun onExternalTouchDown(screenX: Float, screenY: Float) {
        post {
            handleDown(screenX, screenY)
        }
    }

    fun onExternalTouchMove(screenX: Float, screenY: Float) {
        post {
            handleMove(screenX, screenY)
        }
    }

    fun onExternalTouchUp(isCancel: Boolean) {
        post {
            handleUpOrCancel(isCancel)
        }
    }

    private fun applyVisualState() {
        val density = resources.displayMetrics.density
        val clampedDp = sizeDp
        val iconPx = (clampedDp * 0.36f * density).roundToInt().coerceIn(
            (12 * density).roundToInt(),
            (32 * density).roundToInt()
        )
        val iconLp = iconView.layoutParams as? LinearLayout.LayoutParams
        if (iconLp != null && (iconLp.width != iconPx || iconLp.height != iconPx)) {
            iconLp.width = iconPx
            iconLp.height = iconPx
            iconLp.marginEnd = (clampedDp * 0.08f * density).roundToInt().coerceAtLeast(2)
            iconView.layoutParams = iconLp
        }

        val textSp = when {
            clampedDp >= 96 -> 16f
            clampedDp >= 64 -> 14f
            clampedDp >= 44 -> 12f
            clampedDp >= 34 -> 10f
            else -> 8.5f
        }
        labelView.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)

        bgDrawable.shape = GradientDrawable.RECTANGLE
        bgDrawable.cornerRadius = (clampedDp * 0.42f) * density

        val fillColor = when {
            isCurrentlyDragging -> Color.argb(235, 62, 145, 255)
            isPressedVisual -> Color.argb(225, 50, 118, 220)
            else -> Color.argb(205, 28, 30, 38)
        }
        bgDrawable.setColor(fillColor)

        val strokeWidthPx = ((if (isCurrentlyDragging) 2f else 1.5f) * density)
            .roundToInt()
            .coerceAtLeast(1)
        val strokeColor = if (isCurrentlyDragging || isPressedVisual) {
            Color.WHITE
        } else {
            Color.argb(165, 255, 255, 255)
        }
        bgDrawable.setStroke(strokeWidthPx, strokeColor)

        val userAlpha = alphaPercent / 100f
        alpha = if (isCurrentlyDragging || isPressedVisual) 1f else userAlpha
    }

    private fun isMouseOrNonFingerEvent(event: MotionEvent): Boolean {
        val src = event.source
        if ((src and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
            (src and InputDevice.SOURCE_MOUSE_RELATIVE) == InputDevice.SOURCE_MOUSE_RELATIVE
        ) {
            return true
        }
        for (i in 0 until event.pointerCount) {
            val tool = event.getToolType(i)
            if (tool == MotionEvent.TOOL_TYPE_MOUSE || tool != MotionEvent.TOOL_TYPE_FINGER) {
                return true
            }
        }
        return false
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (isMouseOrNonFingerEvent(event)) {
            return false
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onGenericMotionEvent(event: MotionEvent?): Boolean {
        return false
    }

    override fun onHoverEvent(event: MotionEvent?): Boolean {
        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isMouseOrNonFingerEvent(event)) {
            return false
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> handleDown(event.rawX, event.rawY)
            MotionEvent.ACTION_MOVE -> handleMove(event.rawX, event.rawY)
            MotionEvent.ACTION_UP -> handleUpOrCancel(isCancel = false)
            MotionEvent.ACTION_CANCEL -> handleUpOrCancel(isCancel = true)
        }
        return true
    }

    private fun clearPendingHold() {
        touchToken++
        pendingHoldRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingHoldRunnable = null
    }

    private fun handleDown(screenX: Float, screenY: Float) {
        clearPendingHold()
        isPointerActive = true
        isPressedVisual = true
        isCurrentlyDragging = false
        movedBeforeHold = false
        downScreenX = screenX
        downScreenY = screenY
        lastScreenX = screenX
        lastScreenY = screenY
        applyVisualState()

        val token = touchToken
        val holdRunnable = Runnable {
            if (token == touchToken && isPointerActive && !movedBeforeHold && !isCurrentlyDragging) {
                isCurrentlyDragging = true
                try {
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                } catch (_: Throwable) {}
                applyVisualState()
            }
            if (token == touchToken) {
                pendingHoldRunnable = null
            }
        }
        pendingHoldRunnable = holdRunnable
        mainHandler.postDelayed(holdRunnable, HOLD_TO_DRAG_MS)
    }

    private fun handleMove(screenX: Float, screenY: Float) {
        if (!isPointerActive) return
        if (!isCurrentlyDragging) {
            val dist = hypot(
                (screenX - downScreenX).toDouble(),
                (screenY - downScreenY).toDouble()
            ).toFloat()
            if (dist >= touchSlopPx) {
                movedBeforeHold = true
                clearPendingHold()
                if (isPressedVisual) {
                    isPressedVisual = false
                    applyVisualState()
                }
            } else {
                lastScreenX = screenX
                lastScreenY = screenY
            }
        } else {
            val dx = screenX - lastScreenX
            val dy = screenY - lastScreenY
            lastScreenX = screenX
            lastScreenY = screenY
            if (dx != 0f || dy != 0f) {
                onDragMove?.invoke(dx, dy)
            }
        }
    }

    private fun handleUpOrCancel(isCancel: Boolean) {
        if (!isPointerActive) return
        val wasDragging = isCurrentlyDragging
        val shouldTriggerTap = !isCancel && !wasDragging && !movedBeforeHold
        clearPendingHold()
        isPointerActive = false
        isCurrentlyDragging = false
        isPressedVisual = false
        movedBeforeHold = false
        applyVisualState()

        if (wasDragging) {
            onDragEnd?.invoke()
        } else if (shouldTriggerTap) {
            onEditTap?.invoke()
        }
    }
}
