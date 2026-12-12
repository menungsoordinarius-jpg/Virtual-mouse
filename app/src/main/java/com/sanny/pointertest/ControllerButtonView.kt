package com.sanny.pointertest

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.hypot
import kotlin.math.roundToInt

@SuppressLint("ViewConstructor")
class ControllerButtonView(
    context: Context,
    initialConfig: ControllerButtonConfig
) : FrameLayout(context) {

    var config: ControllerButtonConfig = initialConfig
        private set

    var isEditMode: Boolean = false
        private set

    var isSelectedInEdit: Boolean = false
        private set

    var scalePercent: Int = ControllerConfigStore.DEFAULT_BUTTON_SCALE_PERCENT
        private set

    var onPlayPress: ((ControllerButtonConfig) -> Unit)? = null
    var onPlayRelease: ((String) -> Unit)? = null
    var onEditTap: ((ControllerButtonConfig) -> Unit)? = null
    var onEditDragMove: ((String, Float, Float) -> Unit)? = null
    var onEditDragEnd: ((String) -> Unit)? = null

    private val labelView: TextView
    private val bgDrawable = GradientDrawable()
    private val touchSlopPx = 8f * resources.displayMetrics.density

    private var isPlayPressed = false
    @Volatile
    private var externalPressed = false
    private var editDownRawX = 0f
    private var editDownRawY = 0f
    private var editLastRawX = 0f
    private var editLastRawY = 0f
    private var isDraggingInEdit = false

    init {
        isClickable = true
        isFocusable = false

        labelView = TextView(context).apply {
            gravity = Gravity.CENTER
            maxLines = 2
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            paint.isFakeBoldText = true
            val pad = (4 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        addView(
            labelView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
        background = bgDrawable
        applyVisualState()
    }

    fun updateConfig(
        newConfig: ControllerButtonConfig,
        editMode: Boolean,
        selected: Boolean,
        newScalePercent: Int = scalePercent
    ) {
        val idChanged = config.id != newConfig.id
        config = newConfig
        isEditMode = editMode
        isSelectedInEdit = selected
        scalePercent = newScalePercent.coerceIn(
            ControllerConfigStore.MIN_BUTTON_SCALE_PERCENT,
            ControllerConfigStore.MAX_BUTTON_SCALE_PERCENT
        )
        if (idChanged || editMode) {
            externalPressed = false
            isPlayPressed = false
        }
        applyVisualState()
    }

    fun setExternalPressed(pressed: Boolean) {
        externalPressed = pressed
        post {
            val target = !isEditMode && externalPressed
            if (isPlayPressed != target) {
                isPlayPressed = target
                applyVisualState()
            }
        }
    }

    fun forceReleaseVisual() {
        externalPressed = false
        if (isPlayPressed) {
            isPlayPressed = false
            applyVisualState()
        }
    }

    private fun effectiveSizeDp(): Int {
        return ((config.sizeDp * scalePercent) / 100f).roundToInt().coerceAtLeast(20)
    }

    private fun applyVisualState() {
        val displaySizeDp = effectiveSizeDp()
        labelView.text = config.label
        val textSp = when {
            config.label.length >= 6 -> if (displaySizeDp >= 110) 13f else 10f
            config.label.length >= 4 -> if (displaySizeDp >= 110) 14f else 11f
            displaySizeDp >= 140 -> 18f
            displaySizeDp >= 80 -> 15f
            else -> 13f
        }
        labelView.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)

        val density = resources.displayMetrics.density
        bgDrawable.shape = GradientDrawable.RECTANGLE
        bgDrawable.cornerRadius = (displaySizeDp * 0.28f) * density

        val userAlpha = (config.alphaPercent.coerceIn(15, 100) / 100f)

        if (isEditMode) {
            val fillAlpha = (userAlpha * 210).toInt().coerceIn(32, 220)
            val baseColor = when (config.actionType) {
                ControllerActionType.MOUSE_LEFT -> Color.argb(fillAlpha, 34, 139, 94)
                ControllerActionType.MOUSE_RIGHT -> Color.argb(fillAlpha, 180, 95, 30)
                ControllerActionType.KEYBOARD -> Color.argb(fillAlpha, 28, 30, 38)
            }
            bgDrawable.setColor(baseColor)
            val strokeColor = if (isSelectedInEdit) {
                Color.parseColor("#3E91FF")
            } else {
                Color.argb(220, 255, 255, 255)
            }
            val strokePx = ((if (isSelectedInEdit) 2.5f else 1.5f) * density).toInt().coerceAtLeast(2)
            bgDrawable.setStroke(strokePx, strokeColor)
            labelView.alpha = 1f
            alpha = 1f
        } else {
            val fillColor = if (isPlayPressed) {
                Color.argb(220, 62, 145, 255)
            } else {
                when (config.actionType) {
                    ControllerActionType.MOUSE_LEFT -> Color.argb(190, 30, 120, 82)
                    ControllerActionType.MOUSE_RIGHT -> Color.argb(190, 165, 85, 28)
                    ControllerActionType.KEYBOARD -> Color.argb(190, 28, 30, 38)
                }
            }
            bgDrawable.setColor(fillColor)
            val strokeColor = if (isPlayPressed) {
                Color.WHITE
            } else {
                Color.argb(140, 255, 255, 255)
            }
            bgDrawable.setStroke((1.5f * density).toInt().coerceAtLeast(1), strokeColor)
            labelView.alpha = 1f
            alpha = if (isPlayPressed) 1f else userAlpha
        }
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
        if (isEditMode) {
            return handleEditTouch(event)
        }
        return handlePlayTouch(event)
    }

    private fun handlePlayTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!isPlayPressed) {
                    isPlayPressed = true
                    applyVisualState()
                    onPlayPress?.invoke(config)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isPlayPressed) {
                    isPlayPressed = false
                    applyVisualState()
                    onPlayRelease?.invoke(config.id)
                }
                return true
            }
        }
        return true
    }

    private fun handleEditTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                editDownRawX = event.rawX
                editDownRawY = event.rawY
                editLastRawX = event.rawX
                editLastRawY = event.rawY
                isDraggingInEdit = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val totalDist = hypot(
                    (event.rawX - editDownRawX).toDouble(),
                    (event.rawY - editDownRawY).toDouble()
                ).toFloat()
                if (!isDraggingInEdit && totalDist >= touchSlopPx) {
                    isDraggingInEdit = true
                }
                if (isDraggingInEdit) {
                    val dx = event.rawX - editLastRawX
                    val dy = event.rawY - editLastRawY
                    editLastRawX = event.rawX
                    editLastRawY = event.rawY
                    onEditDragMove?.invoke(config.id, dx, dy)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (isDraggingInEdit) {
                    isDraggingInEdit = false
                    onEditDragEnd?.invoke(config.id)
                } else {
                    onEditTap?.invoke(config)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (isDraggingInEdit) {
                    isDraggingInEdit = false
                    onEditDragEnd?.invoke(config.id)
                }
                return true
            }
        }
        return true
    }
}
