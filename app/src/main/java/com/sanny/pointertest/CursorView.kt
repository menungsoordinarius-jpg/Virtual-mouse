package com.sanny.pointertest

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import android.view.animation.LinearInterpolator

/**
 * View kustom untuk menggambar kursor pointer di jendela overlay.
 * Mendukung pengaturan tampilan (bentuk, warna, ukuran) untuk Mouse Bawaan Aplikasi
 * serta panah standar untuk Mode Biasa.
 */
class CursorView(context: Context) : View(context) {

    var pointerX: Float = 0f
        private set
    var pointerY: Float = 0f
        private set

    var isBackendReady: Boolean = false
        private set

    var isHolding: Boolean = false
        private set

    var isHiddenForUhidMouse: Boolean = false
        private set

    var isHiddenByModeSetting: Boolean = false
        private set

    private var cursorStyle: AppCursorStyle = AppCursorStyle.ARROW
    private var cursorColor: AppCursorColor = AppCursorColor.WHITE
    private var cursorScale: Float = 1.0f

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    // Paints & Paths pre-allocated untuk render mulus 60 fps tanpa garbage collection
    private val arrowPath = Path()
    private val arrowFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val arrowStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.BLACK
        strokeWidth = dp(1.3f)
        strokeJoin = Paint.Join.ROUND
    }

    private var circleRadius = dp(7.5f)
    private var circleCenterDotRadius = dp(2.0f)
    private val circleCenterDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.BLACK
    }

    // Penanda HOLD aktif: lingkaran tipis di sekitar panah/kursor
    private var holdCenterX = dp(7f)
    private var holdCenterY = dp(13f)
    private var holdRingRadius = dp(18f)
    private val holdRingOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.4f)
        color = Color.argb(170, 0, 0, 0)
    }
    private val holdRingInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.4f)
        color = Color.parseColor("#38BDF8")
    }

    // Loading spinner assets
    private val spinnerRadius = dp(14f)
    private val spinnerRect = RectF(-spinnerRadius, -spinnerRadius, spinnerRadius, spinnerRadius)
    private val spinnerTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(3f)
        color = Color.argb(120, 15, 23, 42)
    }
    private val spinnerArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(3.2f)
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#38BDF8")
    }
    private val spinnerDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.RED
    }

    private var currentSpinnerAngle = 0f
    private var spinnerAnimator: ValueAnimator? = null

    init {
        setBackgroundColor(Color.TRANSPARENT)
        rebuildGeometryAndPaints()
    }

    private fun rebuildGeometryAndPaints() {
        val s = dp(1.15f) * cursorScale
        arrowPath.reset()
        // Ujung panah berada tepat di (0, 0)
        arrowPath.moveTo(0f, 0f)
        arrowPath.lineTo(0f, 17f * s)
        arrowPath.lineTo(4.5f * s, 13f * s)
        arrowPath.lineTo(7.5f * s, 20f * s)
        arrowPath.lineTo(10f * s, 19f * s)
        arrowPath.lineTo(7f * s, 12f * s)
        arrowPath.lineTo(13f * s, 12f * s)
        arrowPath.close()

        arrowFillPaint.color = cursorColor.fillColor
        arrowStrokePaint.color = cursorColor.strokeColor
        arrowStrokePaint.strokeWidth = dp(1.3f) * cursorScale.coerceIn(0.8f, 1.5f)

        circleRadius = dp(7.5f) * cursorScale
        circleCenterDotRadius = dp(2.0f) * cursorScale.coerceIn(0.8f, 1.5f)
        circleCenterDotPaint.color = cursorColor.strokeColor

        if (cursorStyle == AppCursorStyle.CIRCLE) {
            holdCenterX = 0f
            holdCenterY = 0f
            holdRingRadius = dp(14f) * cursorScale
        } else {
            holdCenterX = dp(7f) * cursorScale
            holdCenterY = dp(13f) * cursorScale
            holdRingRadius = dp(18f) * cursorScale
        }
    }

    fun applyAppearance(style: AppCursorStyle, color: AppCursorColor, sizePercent: Int) {
        val clampedScale = (sizePercent.coerceIn(
            AppMouseSettings.MIN_CURSOR_SIZE_PERCENT,
            AppMouseSettings.MAX_CURSOR_SIZE_PERCENT
        ) / 100f)
        if (cursorStyle == style && cursorColor == color && cursorScale == clampedScale) {
            return
        }
        cursorStyle = style
        cursorColor = color
        cursorScale = clampedScale
        rebuildGeometryAndPaints()
        if (!isHiddenForUhidMouse && !isHiddenByModeSetting) {
            postInvalidateOnAnimation()
        }
    }

    fun updatePosition(x: Float, y: Float) {
        pointerX = x
        pointerY = y
        if (!isHiddenForUhidMouse && !isHiddenByModeSetting) {
            postInvalidateOnAnimation()
        }
    }

    fun setBackendReady(ready: Boolean) {
        val changed = isBackendReady != ready
        isBackendReady = ready
        if (!isBackendReady && !isHiddenForUhidMouse && !isHiddenByModeSetting) {
            startSpinnerAnimation()
        } else {
            stopSpinnerAnimation()
        }
        if (changed && !isHiddenForUhidMouse && !isHiddenByModeSetting) {
            postInvalidateOnAnimation()
        }
    }

    fun setHolding(holding: Boolean) {
        if (isHolding == holding) return
        isHolding = holding
        if (!isHiddenForUhidMouse && !isHiddenByModeSetting) {
            postInvalidateOnAnimation()
        }
    }

    fun setHiddenForUhidMouse(hidden: Boolean) {
        if (isHiddenForUhidMouse == hidden) return
        isHiddenForUhidMouse = hidden
        if (hidden || isHiddenByModeSetting) {
            stopSpinnerAnimation()
        } else if (!isBackendReady) {
            startSpinnerAnimation()
        }
        invalidate()
    }

    fun setHiddenByModeSetting(hidden: Boolean) {
        if (isHiddenByModeSetting == hidden) return
        isHiddenByModeSetting = hidden
        if (hidden || isHiddenForUhidMouse) {
            stopSpinnerAnimation()
        } else if (!isBackendReady) {
            startSpinnerAnimation()
        }
        invalidate()
    }

    private fun startSpinnerAnimation() {
        if (isHiddenForUhidMouse || isHiddenByModeSetting) return
        if (spinnerAnimator == null) {
            spinnerAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
                duration = 1000L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener { anim ->
                    currentSpinnerAngle = anim.animatedValue as Float
                    postInvalidateOnAnimation()
                }
            }
        }
        if (spinnerAnimator?.isRunning != true) {
            spinnerAnimator?.start()
        }
    }

    private fun stopSpinnerAnimation() {
        spinnerAnimator?.cancel()
        currentSpinnerAngle = 0f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (isHiddenForUhidMouse || isHiddenByModeSetting) return

        canvas.save()
        canvas.translate(pointerX, pointerY)

        if (isBackendReady) {
            if (isHolding) {
                canvas.drawCircle(holdCenterX, holdCenterY, holdRingRadius, holdRingOuterPaint)
                canvas.drawCircle(holdCenterX, holdCenterY, holdRingRadius, holdRingInnerPaint)
            }
            if (cursorStyle == AppCursorStyle.CIRCLE) {
                canvas.drawCircle(0f, 0f, circleRadius, arrowFillPaint)
                canvas.drawCircle(0f, 0f, circleRadius, arrowStrokePaint)
                canvas.drawCircle(0f, 0f, circleCenterDotRadius, circleCenterDotPaint)
            } else {
                canvas.drawPath(arrowPath, arrowFillPaint)
                canvas.drawPath(arrowPath, arrowStrokePaint)
            }
        } else {
            canvas.drawCircle(0f, 0f, spinnerRadius, spinnerTrackPaint)
            canvas.save()
            canvas.rotate(currentSpinnerAngle)
            canvas.drawArc(spinnerRect, 0f, 100f, false, spinnerArcPaint)
            canvas.restore()
            canvas.drawCircle(0f, 0f, dp(2.2f), spinnerDotPaint)
        }

        canvas.restore()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stopSpinnerAnimation()
    }
}
