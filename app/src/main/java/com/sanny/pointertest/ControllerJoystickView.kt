package com.sanny.pointertest

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

@SuppressLint("ViewConstructor")
class ControllerJoystickView(
    context: Context,
    initialConfig: ControllerJoystickConfig
) : View(context) {

    companion object {
        private const val SECTOR_HALF_WIDTH_DEG = 22.5
        private const val SECTOR_HYSTERESIS_DEG = 5.0
        private const val DEADZONE_RELEASE_HYSTERESIS = 0.03f
        private const val EDGE_LOCK_ENTER_NORM = 0.92f
        private const val EDGE_LOCK_CANCEL_NORM = 0.82f
    }

    var config: ControllerJoystickConfig = initialConfig
        private set

    var isEditMode: Boolean = false
        private set

    var isSelectedInEdit: Boolean = false
        private set

    var onDirectionChanged: ((String, JoystickDirection) -> Unit)? = null
    var onEditTap: ((ControllerJoystickConfig) -> Unit)? = null
    var onEditDragMove: ((String, Float, Float) -> Unit)? = null
    var onEditDragEnd: ((String) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val touchSlopPx = 8f * density

    private val trackingLock = Any()
    private var activePointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var externalActive: Boolean = false
    private var spawnCenterX: Float = 0f
    private var spawnCenterY: Float = 0f
    private var knobOffsetX: Float = 0f
    private var knobOffsetY: Float = 0f
    private var currentSector: Int = -1
    private var currentDirection: JoystickDirection = JoystickDirection.NONE
    private var hasReachedEdgeThisTouch: Boolean = false
    private var isEdgeLocked: Boolean = false

    private var editDownRawX: Float = 0f
    private var editDownRawY: Float = 0f
    private var editLastRawX: Float = 0f
    private var editLastRawY: Float = 0f
    private var isDraggingInEdit: Boolean = false

    private val areaRectF = RectF()

    private val baseFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val baseStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val deadzonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.4f * density
        pathEffect = DashPathEffect(floatArrayOf(6f * density, 5f * density), 0f)
    }
    private val knobFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val knobStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
    }
    private val areaStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(10f * density, 6f * density), 0f)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    init {
        isClickable = true
        isFocusable = false
    }

    fun updateConfig(newConfig: ControllerJoystickConfig, editMode: Boolean, selected: Boolean) {
        val modeChanged = config.mode != newConfig.mode
        val idChanged = config.id != newConfig.id
        config = newConfig
        isEditMode = editMode
        isSelectedInEdit = selected
        if (editMode || modeChanged || idChanged) {
            resetState()
        } else {
            invalidate()
        }
    }

    fun resetState() {
        var dirChangedToNone = false
        synchronized(trackingLock) {
            dirChangedToNone = currentDirection != JoystickDirection.NONE
            activePointerId = MotionEvent.INVALID_POINTER_ID
            externalActive = false
            knobOffsetX = 0f
            knobOffsetY = 0f
            currentSector = -1
            currentDirection = JoystickDirection.NONE
            hasReachedEdgeThisTouch = false
            isEdgeLocked = false
        }
        if (dirChangedToNone) {
            onDirectionChanged?.invoke(config.id, JoystickDirection.NONE)
        }
        postInvalidate()
    }

    fun onExternalTouchDown(
        screenX: Float,
        screenY: Float,
        winLeft: Int,
        winTop: Int,
        winW: Int,
        winH: Int
    ) {
        if (isEditMode) return
        val cfg = config
        var newDirNotify: JoystickDirection? = null
        synchronized(trackingLock) {
            if (externalActive || activePointerId != MotionEvent.INVALID_POINTER_ID) return
            externalActive = true
            isEdgeLocked = false
            hasReachedEdgeThisTouch = false
            val viewW = if (winW > 0) winW.toFloat() else width.toFloat().coerceAtLeast(1f)
            val viewH = if (winH > 0) winH.toFloat() else height.toFloat().coerceAtLeast(1f)
            val tx = screenX - winLeft.toFloat()
            val ty = screenY - winTop.toFloat()
            if (cfg.mode == ControllerJoystickMode.FLOATING) {
                spawnCenterX = tx
                spawnCenterY = ty
            } else {
                spawnCenterX = viewW / 2f
                spawnCenterY = viewH / 2f
            }
            newDirNotify = updateTrackingLocked(tx, ty, viewW, viewH, cfg)
        }
        if (newDirNotify != null) {
            onDirectionChanged?.invoke(cfg.id, newDirNotify!!)
        }
        postInvalidate()
    }

    fun onExternalTouchMove(
        screenX: Float,
        screenY: Float,
        winLeft: Int,
        winTop: Int,
        winW: Int,
        winH: Int
    ) {
        if (isEditMode) return
        val cfg = config
        var newDirNotify: JoystickDirection? = null
        synchronized(trackingLock) {
            if (!externalActive) return
            val viewW = if (winW > 0) winW.toFloat() else width.toFloat().coerceAtLeast(1f)
            val viewH = if (winH > 0) winH.toFloat() else height.toFloat().coerceAtLeast(1f)
            val tx = screenX - winLeft.toFloat()
            val ty = screenY - winTop.toFloat()
            newDirNotify = updateTrackingLocked(tx, ty, viewW, viewH, cfg)
        }
        if (newDirNotify != null) {
            onDirectionChanged?.invoke(cfg.id, newDirNotify!!)
        }
        postInvalidate()
    }

    fun onExternalTouchUp(isCancel: Boolean, winW: Int, winH: Int) {
        val cfg = config
        var newDirNotify: JoystickDirection? = null
        synchronized(trackingLock) {
            if (!externalActive) return
            val viewW = if (winW > 0) winW.toFloat() else width.toFloat().coerceAtLeast(1f)
            val viewH = if (winH > 0) winH.toFloat() else height.toFloat().coerceAtLeast(1f)
            newDirNotify = finishTrackingLocked(isCancel, viewW, viewH, cfg)
        }
        if (newDirNotify != null) {
            onDirectionChanged?.invoke(cfg.id, newDirNotify!!)
        }
        postInvalidate()
    }

    override fun onDetachedFromWindow() {
        resetState()
        super.onDetachedFromWindow()
    }

    override fun onGenericMotionEvent(event: MotionEvent?): Boolean {
        return false
    }

    override fun onHoverEvent(event: MotionEvent?): Boolean {
        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isMouseEvent(event)) {
            return false
        }
        if (isEditMode) {
            return handleEditTouch(event)
        }
        return handlePlayTouch(event)
    }

    private fun isMouseEvent(event: MotionEvent, pointerIndex: Int = -1): Boolean {
        val src = event.source
        if ((src and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
            (src and InputDevice.SOURCE_MOUSE_RELATIVE) == InputDevice.SOURCE_MOUSE_RELATIVE
        ) {
            return true
        }
        if (pointerIndex in 0 until event.pointerCount) {
            return event.getToolType(pointerIndex) != MotionEvent.TOOL_TYPE_FINGER
        }
        val idx = event.actionIndex.coerceIn(0, (event.pointerCount - 1).coerceAtLeast(0))
        if (event.pointerCount > 0 && event.getToolType(idx) != MotionEvent.TOOL_TYPE_FINGER) {
            return true
        }
        return false
    }

    private fun handlePlayTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val idx = event.actionIndex
                if (isMouseEvent(event, idx)) return false
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) {
                    activePointerId = event.getPointerId(idx)
                    isEdgeLocked = false
                    hasReachedEdgeThisTouch = false
                    val tx = event.getX(idx)
                    val ty = event.getY(idx)
                    if (config.mode == ControllerJoystickMode.FLOATING) {
                        spawnCenterX = tx
                        spawnCenterY = ty
                    } else {
                        spawnCenterX = width / 2f
                        spawnCenterY = height / 2f
                    }
                    updateTracking(tx, ty)
                }
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = event.actionIndex
                if (isMouseEvent(event, idx)) return true
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) {
                    activePointerId = event.getPointerId(idx)
                    isEdgeLocked = false
                    hasReachedEdgeThisTouch = false
                    val tx = event.getX(idx)
                    val ty = event.getY(idx)
                    if (config.mode == ControllerJoystickMode.FLOATING) {
                        spawnCenterX = tx
                        spawnCenterY = ty
                    } else {
                        spawnCenterX = width / 2f
                        spawnCenterY = height / 2f
                    }
                    updateTracking(tx, ty)
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
                    val idx = event.findPointerIndex(activePointerId)
                    if (idx >= 0) {
                        if (isMouseEvent(event, idx)) {
                            return false
                        }
                        updateTracking(event.getX(idx), event.getY(idx))
                    } else {
                        finishTracking(isCancel = true)
                    }
                }
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val idx = event.actionIndex
                if (event.getPointerId(idx) == activePointerId) {
                    finishTracking(isCancel = false)
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val idx = event.actionIndex
                if (event.getPointerId(idx) == activePointerId ||
                    activePointerId != MotionEvent.INVALID_POINTER_ID
                ) {
                    finishTracking(isCancel = false)
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                finishTracking(isCancel = true)
                return true
            }
        }
        return true
    }

    private fun joystickRadiusPx(viewW: Float = width.toFloat(), viewH: Float = height.toFloat(), cfg: ControllerJoystickConfig = config): Float {
        return if (cfg.mode == ControllerJoystickMode.FIXED && viewW > 0f && viewH > 0f) {
            (min(viewW, viewH) / 2f - 4f * density).coerceAtLeast(16f)
        } else {
            ((cfg.sizeDp * density) / 2f).coerceAtLeast(16f)
        }
    }

    private fun updateTracking(tx: Float, ty: Float) {
        val cfg = config
        var newDirNotify: JoystickDirection? = null
        synchronized(trackingLock) {
            newDirNotify = updateTrackingLocked(tx, ty, width.toFloat(), height.toFloat(), cfg)
        }
        if (newDirNotify != null) {
            onDirectionChanged?.invoke(cfg.id, newDirNotify!!)
        }
        invalidate()
    }

    private fun updateTrackingLocked(
        tx: Float,
        ty: Float,
        viewW: Float,
        viewH: Float,
        cfg: ControllerJoystickConfig
    ): JoystickDirection? {
        val cx = if (cfg.mode == ControllerJoystickMode.FIXED) viewW / 2f else spawnCenterX
        val cy = if (cfg.mode == ControllerJoystickMode.FIXED) viewH / 2f else spawnCenterY
        val dx = tx - cx
        val dy = ty - cy
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        val radiusPx = joystickRadiusPx(viewW, viewH, cfg)
        val normMag = dist / radiusPx

        if (dist > 0.001f) {
            val clamped = min(dist, radiusPx)
            knobOffsetX = (dx / dist) * clamped
            knobOffsetY = (dy / dist) * clamped
        } else {
            knobOffsetX = 0f
            knobOffsetY = 0f
        }

        if (cfg.edgeLockEnabled) {
            if (normMag >= EDGE_LOCK_ENTER_NORM) {
                hasReachedEdgeThisTouch = true
            } else if (normMag < EDGE_LOCK_CANCEL_NORM) {
                hasReachedEdgeThisTouch = false
            }
        } else {
            hasReachedEdgeThisTouch = false
        }

        val deadzoneFrac = cfg.deadzonePercent.coerceIn(
            ControllerJoystickConfig.MIN_DEADZONE_PERCENT,
            ControllerJoystickConfig.MAX_DEADZONE_PERCENT
        ) / 100f
        val effectiveThreshold = if (currentDirection == JoystickDirection.NONE) {
            deadzoneFrac
        } else {
            (deadzoneFrac - DEADZONE_RELEASE_HYSTERESIS).coerceAtLeast(0f)
        }

        val newDirection: JoystickDirection
        if (dist <= 0.001f || (deadzoneFrac > 0f && normMag < effectiveThreshold)) {
            currentSector = -1
            newDirection = JoystickDirection.NONE
        } else {
            val angleDeg = (Math.toDegrees(atan2(dx.toDouble(), (-dy).toDouble())) + 360.0) % 360.0
            val sector = computeSectorWithHysteresis(angleDeg, currentSector)
            currentSector = sector
            newDirection = JoystickDirection.fromSector(sector)
        }

        return if (newDirection != currentDirection) {
            currentDirection = newDirection
            newDirection
        } else {
            null
        }
    }

    private fun computeSectorWithHysteresis(angleDeg: Double, prevSector: Int): Int {
        if (prevSector in 0..7) {
            val center = prevSector * 45.0
            var diff = abs(angleDeg - center)
            if (diff > 180.0) diff = 360.0 - diff
            if (diff <= SECTOR_HALF_WIDTH_DEG + SECTOR_HYSTERESIS_DEG) {
                return prevSector
            }
        }
        return (((angleDeg + SECTOR_HALF_WIDTH_DEG) % 360.0) / 45.0).toInt().coerceIn(0, 7)
    }

    private fun finishTracking(isCancel: Boolean) {
        val cfg = config
        var newDirNotify: JoystickDirection? = null
        synchronized(trackingLock) {
            newDirNotify = finishTrackingLocked(isCancel, width.toFloat(), height.toFloat(), cfg)
        }
        if (newDirNotify != null) {
            onDirectionChanged?.invoke(cfg.id, newDirNotify!!)
        }
        invalidate()
    }

    private fun finishTrackingLocked(
        isCancel: Boolean,
        viewW: Float,
        viewH: Float,
        cfg: ControllerJoystickConfig
    ): JoystickDirection? {
        activePointerId = MotionEvent.INVALID_POINTER_ID
        externalActive = false
        if (!isCancel &&
            cfg.edgeLockEnabled &&
            hasReachedEdgeThisTouch &&
            currentDirection != JoystickDirection.NONE
        ) {
            isEdgeLocked = true
            hasReachedEdgeThisTouch = false
            val lockedSector = currentSector.coerceIn(0, 7)
            val rad = Math.toRadians(lockedSector * 45.0)
            val radiusPx = joystickRadiusPx(viewW, viewH, cfg)
            knobOffsetX = (sin(rad) * radiusPx).toFloat()
            knobOffsetY = (-cos(rad) * radiusPx).toFloat()
            return null
        }

        isEdgeLocked = false
        hasReachedEdgeThisTouch = false
        knobOffsetX = 0f
        knobOffsetY = 0f
        currentSector = -1
        if (currentDirection != JoystickDirection.NONE) {
            currentDirection = JoystickDirection.NONE
            return JoystickDirection.NONE
        }
        return null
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

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 1f || h <= 1f) return

        val userAlpha = config.alphaPercent.coerceIn(
            ControllerJoystickConfig.MIN_ALPHA_PERCENT,
            ControllerJoystickConfig.MAX_ALPHA_PERCENT
        ) / 100f

        if (config.mode == ControllerJoystickMode.FLOATING) {
            drawFloatingMode(canvas, w, h, userAlpha)
        } else {
            drawFixedMode(canvas, w, h, userAlpha)
        }
    }

    private fun drawFixedMode(canvas: Canvas, w: Float, h: Float, userAlpha: Float) {
        val cx = w / 2f
        val cy = h / 2f
        val radius = (min(w, h) / 2f - 4f * density).coerceAtLeast(12f)
        val isActive = synchronized(trackingLock) {
            activePointerId != MotionEvent.INVALID_POINTER_ID || externalActive || isEdgeLocked
        }
        val effectiveAlpha = if (isEditMode) {
            (0.45f + userAlpha * 0.55f).coerceIn(0.45f, 1f)
        } else if (isActive) {
            (userAlpha + 0.2f).coerceIn(0.35f, 1f)
        } else {
            userAlpha
        }

        drawJoystickCircle(canvas, cx, cy, radius, effectiveAlpha)
    }

    private fun drawFloatingMode(canvas: Canvas, w: Float, h: Float, userAlpha: Float) {
        val cornerR = 14f * density
        val inset = 2f * density
        areaRectF.set(inset, inset, w - inset, h - inset)

        if (isEditMode) {
            val editAlpha = (0.4f + userAlpha * 0.5f).coerceIn(0.4f, 0.95f)
            baseFillPaint.color = Color.argb((editAlpha * 70).toInt().coerceIn(20, 120), 28, 30, 38)
            canvas.drawRoundRect(areaRectF, cornerR, cornerR, baseFillPaint)

            areaStrokePaint.strokeWidth = (if (isSelectedInEdit) 2.5f else 1.6f) * density
            areaStrokePaint.color = if (isSelectedInEdit) {
                Color.parseColor("#3E91FF")
            } else {
                Color.argb(220, 255, 255, 255)
            }
            canvas.drawRoundRect(areaRectF, cornerR, cornerR, areaStrokePaint)

            val previewR = ((config.sizeDp * density) / 2f)
                .coerceAtMost((min(w, h) / 2f - 8f * density).coerceAtLeast(16f))
            drawJoystickCircle(canvas, w / 2f, h / 2f, previewR, editAlpha)

            textPaint.textSize = 11f * density
            textPaint.color = Color.argb(230, 255, 255, 255)
            canvas.drawText("Area Mengambang", w / 2f, 16f * density, textPaint)
            return
        }

        val snapIsActive: Boolean
        val snapSpawnX: Float
        val snapSpawnY: Float
        synchronized(trackingLock) {
            snapIsActive = activePointerId != MotionEvent.INVALID_POINTER_ID || externalActive || isEdgeLocked
            snapSpawnX = spawnCenterX
            snapSpawnY = spawnCenterY
        }
        if (!snapIsActive) {
            baseFillPaint.color = Color.argb((userAlpha * 24).toInt().coerceIn(6, 40), 28, 30, 38)
            canvas.drawRoundRect(areaRectF, cornerR, cornerR, baseFillPaint)

            areaStrokePaint.strokeWidth = 1.2f * density
            areaStrokePaint.color = Color.argb((userAlpha * 95).toInt().coerceIn(20, 120), 255, 255, 255)
            canvas.drawRoundRect(areaRectF, cornerR, cornerR, areaStrokePaint)

            textPaint.textSize = 10f * density
            textPaint.color = Color.argb((userAlpha * 110).toInt().coerceIn(25, 130), 255, 255, 255)
            canvas.drawText("WASD", w / 2f, h / 2f + 4f * density, textPaint)
        } else {
            val radius = ((config.sizeDp * density) / 2f).coerceAtLeast(16f)
            val activeAlpha = (userAlpha + 0.2f).coerceIn(0.35f, 1f)
            drawJoystickCircle(canvas, snapSpawnX, snapSpawnY, radius, activeAlpha)
        }
    }

    private fun drawJoystickCircle(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        alphaFactor: Float
    ) {
        val isActive: Boolean
        val snapEdgeLocked: Boolean
        val snapReachedEdge: Boolean
        val snapDir: JoystickDirection
        val snapKnobX: Float
        val snapKnobY: Float
        synchronized(trackingLock) {
            isActive = activePointerId != MotionEvent.INVALID_POINTER_ID || externalActive || isEdgeLocked
            snapEdgeLocked = isEdgeLocked
            snapReachedEdge = hasReachedEdgeThisTouch
            snapDir = currentDirection
            snapKnobX = knobOffsetX
            snapKnobY = knobOffsetY
        }
        val isEdgeFeedback = config.edgeLockEnabled && (snapEdgeLocked || snapReachedEdge)

        baseFillPaint.color = Color.argb((alphaFactor * 145).toInt().coerceIn(24, 195), 24, 26, 34)
        canvas.drawCircle(cx, cy, radius, baseFillPaint)

        baseStrokePaint.strokeWidth = when {
            isEditMode && isSelectedInEdit -> 2.5f * density
            isEdgeFeedback -> 2.4f * density
            else -> 1.6f * density
        }
        baseStrokePaint.color = when {
            isEditMode && isSelectedInEdit -> Color.parseColor("#3E91FF")
            isEdgeFeedback -> Color.parseColor("#38BDF8")
            isActive -> Color.argb((alphaFactor * 240).toInt().coerceIn(80, 255), 255, 255, 255)
            else -> Color.argb((alphaFactor * 165).toInt().coerceIn(50, 210), 255, 255, 255)
        }
        canvas.drawCircle(cx, cy, radius, baseStrokePaint)

        val dzFrac = config.deadzonePercent.coerceIn(
            ControllerJoystickConfig.MIN_DEADZONE_PERCENT,
            ControllerJoystickConfig.MAX_DEADZONE_PERCENT
        ) / 100f
        if (dzFrac > 0.01f) {
            deadzonePaint.color = Color.argb((alphaFactor * 120).toInt().coerceIn(30, 150), 255, 255, 255)
            canvas.drawCircle(cx, cy, radius * dzFrac, deadzonePaint)
        }

        // Petunjuk arah W / A / S / D
        val labelOffset = radius * 0.72f
        val dirTextSize = (radius * 0.20f).coerceIn(9f * density, 14f * density)
        textPaint.textSize = dirTextSize
        val textCenterAdjust = dirTextSize * 0.35f

        fun drawDirLabel(letter: String, x: Float, y: Float, highlighted: Boolean) {
            textPaint.color = if (highlighted) {
                Color.parseColor("#38BDF8")
            } else {
                Color.argb((alphaFactor * 160).toInt().coerceIn(40, 200), 255, 255, 255)
            }
            canvas.drawText(letter, x, y + textCenterAdjust, textPaint)
        }

        val activeKeys = snapDir.toKeyCodes()
        drawDirLabel("W", cx, cy - labelOffset, android.view.KeyEvent.KEYCODE_W in activeKeys)
        drawDirLabel("S", cx, cy + labelOffset, android.view.KeyEvent.KEYCODE_S in activeKeys)
        drawDirLabel("A", cx - labelOffset, cy, android.view.KeyEvent.KEYCODE_A in activeKeys)
        drawDirLabel("D", cx + labelOffset, cy, android.view.KeyEvent.KEYCODE_D in activeKeys)

        val knobRadius = (radius * 0.36f).coerceIn(10f * density, 34f * density)
        val kx = cx + snapKnobX
        val ky = cy + snapKnobY

        knobFillPaint.color = when {
            isEdgeFeedback -> Color.argb((alphaFactor * 235).toInt().coerceIn(90, 245), 56, 189, 248)
            isActive -> Color.argb((alphaFactor * 230).toInt().coerceIn(85, 240), 62, 145, 255)
            else -> Color.argb((alphaFactor * 185).toInt().coerceIn(50, 210), 190, 200, 220)
        }
        canvas.drawCircle(kx, ky, knobRadius, knobFillPaint)

        knobStrokePaint.color = if (isActive) {
            Color.WHITE
        } else {
            Color.argb((alphaFactor * 200).toInt().coerceIn(60, 230), 255, 255, 255)
        }
        canvas.drawCircle(kx, ky, knobRadius, knobStrokePaint)

        if (isActive && snapDir != JoystickDirection.NONE) {
            val badgeText = if (snapEdgeLocked) {
                "${snapDir.shortLabel()} • TAHAN"
            } else {
                snapDir.shortLabel()
            }
            textPaint.textSize = (knobRadius * 0.42f).coerceIn(8f * density, 12f * density)
            textPaint.color = Color.WHITE
            canvas.drawText(badgeText, kx, ky + textPaint.textSize * 0.35f, textPaint)
        }
    }
}
