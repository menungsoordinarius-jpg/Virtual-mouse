package com.sanny.pointertest

import android.content.Context
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Mesin pemrosesan sentuhan mentah (Type-B multi-touch) untuk mengonversi koordinat mentah
 * ke koordinat layar sesuai rotasi dan mengenali gestur mouse UHID (hover/kamera relatif,
 * ketuk/ketuk 2x/instan, tahan lalu geser, klik kanan & scroll 2 jari), serta opsional
 * menangani hit-test tombol Controller & joystick WASD langsung dari koordinat mentah.
 */
class RawTouchGestureProcessor(
    private val appContext: Context,
    private val hitTestMode: SlotHitTestMode,
    private val callbacks: Callbacks
) {

    enum class SlotHitTestMode {
        /** Abaikan sentuhan di area keyboard atau tombol/joystick (dipakai jalur getevent normal). */
        IGNORE_CONTROLLER_AND_KEYBOARD,

        /** Arahkan sentuhan pada tombol/joystick Controller langsung dari data mentah (Tahap B1 Kunci Sentuh). */
        DRIVE_CONTROLLER_DIRECTLY
    }

    interface Callbacks {
        fun canEmitRawMouseMove(): Boolean
        fun onRelativeMouseMove(dx: Float, dy: Float)
        fun onMoveStarted()
        fun onMoveEnded()
        fun onLeftClick()
        fun onRightClick()
        fun onDragStarted(button: Int)
        fun onDragEnded(button: Int)
        fun onScroll(vScroll: Float)
        fun onControllerButtonDown(config: ControllerButtonConfig) {}
        fun onControllerButtonUp(buttonId: String) {}
        fun onForwardedTouchActions(actions: List<ForwardedTouchOp>) {}
        fun onCancelAllForwardedTouches(reason: String) {}
    }

    companion object {
        const val MAX_SLOTS = 32
        const val ACTION_MOVE = 0
        const val ACTION_DOWN = 1
        const val ACTION_UP = 2
    }

    private enum class SlotOwnerType {
        NONE,
        GESTURE,
        IGNORED,
        BUTTON,
        JOYSTICK,
        EDIT_BUTTON,
        FORWARDED
    }

    private class SlotState {
        var isActive: Boolean = false
        var trackingId: Int = -1
        var rawX: Int = 0
        var rawY: Int = 0
        var hasRawX: Boolean = false
        var hasRawY: Boolean = false
        var dirtyInFrame: Boolean = false
        var decisionMade: Boolean = false
        var ignoredAsButton: Boolean = false
        var currScreenX: Float = Float.NaN
        var currScreenY: Float = Float.NaN
        var prevScreenX: Float = Float.NaN
        var prevScreenY: Float = Float.NaN

        var ownerType: SlotOwnerType = SlotOwnerType.NONE
        var ownerButtonTarget: RawControllerTarget.ButtonTarget? = null
        var ownerJoystickTarget: RawControllerTarget.JoystickTarget? = null
        var ownerEditButtonTarget: RawControllerTarget.EditButtonTarget? = null

        fun reset() {
            isActive = false
            trackingId = -1
            rawX = 0
            rawY = 0
            hasRawX = false
            hasRawY = false
            dirtyInFrame = false
            decisionMade = false
            ignoredAsButton = false
            currScreenX = Float.NaN
            currScreenY = Float.NaN
            prevScreenX = Float.NaN
            prevScreenY = Float.NaN
            ownerType = SlotOwnerType.NONE
            ownerButtonTarget = null
            ownerJoystickTarget = null
            ownerEditButtonTarget = null
        }
    }

    private sealed class ControllerDispatchAction {
        data class ButtonDown(val target: RawControllerTarget.ButtonTarget) : ControllerDispatchAction()
        data class ButtonUp(val target: RawControllerTarget.ButtonTarget) : ControllerDispatchAction()
        data class JoyDown(
            val target: RawControllerTarget.JoystickTarget,
            val sx: Float,
            val sy: Float
        ) : ControllerDispatchAction()

        data class JoyMove(
            val target: RawControllerTarget.JoystickTarget,
            val sx: Float,
            val sy: Float
        ) : ControllerDispatchAction()

        data class JoyUp(
            val target: RawControllerTarget.JoystickTarget,
            val isCancel: Boolean
        ) : ControllerDispatchAction()

        data class EditButtonDown(
            val target: RawControllerTarget.EditButtonTarget,
            val sx: Float,
            val sy: Float
        ) : ControllerDispatchAction()

        data class EditButtonMove(
            val target: RawControllerTarget.EditButtonTarget,
            val sx: Float,
            val sy: Float
        ) : ControllerDispatchAction()

        data class EditButtonUp(
            val target: RawControllerTarget.EditButtonTarget,
            val isCancel: Boolean
        ) : ControllerDispatchAction()
    }

    private val lifecycleLock = Any()
    private val touchLock = Any()
    private val gestureHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var activeSessionId = 0L

    private var displayManager: DisplayManager? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private var keyboardObserverScope: CoroutineScope? = null
    private var keyboardObserverJob: Job? = null

    // Geometri layar, area keyboard (mode IGNORE), & range mentah (dilindungi touchLock)
    private var screenWidthPx = 1080
    private var screenHeightPx = 2400
    private var displayRotation = Surface.ROTATION_0
    private val keyboardExclusionRect = Rect()
    private var rawMinX = 0
    private var rawMaxX = 1079
    private var rawMinY = 0
    private var rawMaxY = 2399

    // State multi-touch per slot (dilindungi touchLock)
    private val slots = Array(MAX_SLOTS) { SlotState() }
    private var currentSlot = 0
    private var cameraSlot = -1
    private var prevSynKernelMs = Double.NaN
    private var prevFrameUptimeMs = 0L
    private var prevNonButtonMask = 0

    // Ownership Controller untuk mode DRIVE_CONTROLLER_DIRECTLY (dilindungi touchLock)
    private val pressedButtonCounts = HashMap<String, Int>()
    private val pressedButtonTargets = HashMap<String, RawControllerTarget.ButtonTarget>()
    private val activeJoystickSlots = HashMap<String, Int>()
    private val activeJoystickTargets = HashMap<String, RawControllerTarget.JoystickTarget>()
    private var activeEditButtonSlot = -1
    private var activeEditButtonTarget: RawControllerTarget.EditButtonTarget? = null
    private val pendingControllerActions = ArrayList<ControllerDispatchAction>(8)
    private val pendingForwardedActions = ArrayList<ForwardedTouchOp>(8)

    // State deteksi gestur (dilindungi touchLock)
    private var gestureIsFingerDown = false
    private var gesturePrimarySlot = -1
    private var gestureIsHolding = false
    private var gestureActiveDragButton = 0
    private var gestureIsSecondTap = false
    private var gestureHasCrossedSlop = false
    private var gestureMoveStartedEmitted = false
    private var gestureIgnoreUntilAllUp = false

    private var gestureDownScreenX = 0f
    private var gestureDownScreenY = 0f
    private var gestureDownTimeMs = 0L
    private var gestureTotalMovementPx = 0f

    private var gestureFinger1DownX = 0f
    private var gestureFinger1DownY = 0f
    private var gestureFinger1DownTimeMs = 0L
    private var gestureFinger1MaxDispPx = 0f

    private var finger2DownX = 0f
    private var finger2DownY = 0f
    private var finger2DownTimeMs = 0L
    private var finger2MaxDispPx = 0f

    private var isTwoFingerPending = false
    private var twoFingerOneLifted = false
    private var twoFingerEligibleForTap = false
    private var isTwoFingerDragging = false
    private var isTwoFingerScrolling = false
    private var scrollSlot1 = -1
    private var scrollSlot2 = -1
    private var twoFingerHoldRef1X = 0f
    private var twoFingerHoldRef1Y = 0f
    private var lastPendingMidX = 0f
    private var lastPendingMidY = 0f
    private var lastPendingAvgY = 0f
    private var lastPendingTimeMs = 0L
    private var prevTwoFingerMidX = 0f
    private var prevTwoFingerMidY = 0f
    private var prevTwoFingerTimeMs = 0L
    private var prevScrollAvgY = 0f
    private var prevScrollTimeMs = 0L

    private var gestureHoldToken = 0L
    private var pendingHoldRunnable: Runnable? = null
    private var twoFingerHoldToken = 0L
    private var pendingTwoFingerHoldRunnable: Runnable? = null
    private var pendingTapToken = 0L
    private var pendingSingleTapRunnable: Runnable? = null

    fun startSession(): Long {
        stopSession()
        ControllerConfigStore.ensureLoaded(appContext)
        val sessionId: Long
        synchronized(lifecycleLock) {
            sessionId = ++activeSessionId
        }
        resetState(cancelPendingTap = true)
        refreshDisplayGeometry()
        registerDisplayListener()
        if (hitTestMode == SlotHitTestMode.IGNORE_CONTROLLER_AND_KEYBOARD ||
            hitTestMode == SlotHitTestMode.DRIVE_CONTROLLER_DIRECTLY
        ) {
            startKeyboardBoundsObserver()
        }
        return sessionId
    }

    fun bumpSessionId(): Long {
        synchronized(lifecycleLock) {
            return ++activeSessionId
        }
    }

    fun currentSessionId(): Long = activeSessionId

    fun stopSession() {
        synchronized(lifecycleLock) {
            activeSessionId++
        }
        stopKeyboardBoundsObserver()
        unregisterDisplayListener()
        resetState(cancelPendingTap = true)
    }

    fun getDisplaySnapshot(): Triple<Int, Int, Int> {
        synchronized(touchLock) {
            return Triple(screenWidthPx, screenHeightPx, displayRotation)
        }
    }

    fun getRawRangeSummary(): String {
        synchronized(touchLock) {
            return "rangeX=$rawMinX..$rawMaxX rangeY=$rawMinY..$rawMaxY | rot=${rotationLabel(displayRotation)}"
        }
    }

    fun setRawRange(
        hasXRange: Boolean,
        minX: Int,
        maxX: Int,
        hasYRange: Boolean,
        minY: Int,
        maxY: Int
    ) {
        synchronized(touchLock) {
            val isLandscape = displayRotation == Surface.ROTATION_90 || displayRotation == Surface.ROTATION_270
            val naturalW = if (isLandscape) screenHeightPx else screenWidthPx
            val naturalH = if (isLandscape) screenWidthPx else screenHeightPx
            rawMinX = if (hasXRange) minX else 0
            rawMaxX = if (hasXRange && maxX > minX) maxX else (naturalW - 1).coerceAtLeast(1)
            rawMinY = if (hasYRange) minY else 0
            rawMaxY = if (hasYRange && maxY > minY) maxY else (naturalH - 1).coerceAtLeast(1)
        }
    }

    fun setRawRangeArray(range: IntArray?) {
        if (range != null && range.size >= 4) {
            setRawRange(
                hasXRange = range[1] > range[0],
                minX = range[0],
                maxX = range[1],
                hasYRange = range[3] > range[2],
                minY = range[2],
                maxY = range[3]
            )
        } else {
            setRawRange(false, 0, 0, false, 0, 0)
        }
    }

    fun resetState(cancelPendingTap: Boolean = true) {
        val actionsToDispatch: List<ControllerDispatchAction>
        synchronized(touchLock) {
            currentSlot = 0
            cameraSlot = -1
            prevSynKernelMs = Double.NaN
            prevFrameUptimeMs = 0L
            prevNonButtonMask = 0
            resetGestureStateLocked(cancelPendingTap)
            collectAllControllerReleasesLocked()
            pendingForwardedActions.clear()
            for (slot in slots) {
                slot.reset()
            }
            actionsToDispatch = drainControllerActionsLocked()
        }
        ControllerStateController.setRawTouchFingerDown(false)
        if (hitTestMode == SlotHitTestMode.DRIVE_CONTROLLER_DIRECTLY) {
            callbacks.onCancelAllForwardedTouches("reset")
        }
        dispatchControllerActions(actionsToDispatch)
    }

    // =====================================================
    // Jalur input dari baris getevent -lt (per event)
    // =====================================================

    fun selectSlot(slotIndex: Int) {
        synchronized(touchLock) {
            if (slotIndex in 0 until MAX_SLOTS) {
                currentSlot = slotIndex
            }
        }
    }

    fun onMtTrackingId(trackingId: Int?) {
        val actionsToDispatch: List<ControllerDispatchAction>
        val forwardedToDispatch: List<ForwardedTouchOp>
        synchronized(touchLock) {
            val slotIdx = currentSlot
            val slot = slots[slotIdx]
            if (trackingId == null || trackingId == -1) {
                releaseSlotOwnerLocked(slotIdx, isCancel = false)
                slot.reset()
                if (cameraSlot == slotIdx) {
                    cameraSlot = -1
                }
            } else {
                if (slot.isActive && slot.trackingId != -1 && slot.trackingId != trackingId) {
                    releaseSlotOwnerLocked(slotIdx, isCancel = true)
                    slot.reset()
                }
                if (!slot.isActive || slot.trackingId != trackingId) {
                    slot.isActive = true
                    slot.trackingId = trackingId
                    slot.decisionMade = false
                    slot.ignoredAsButton = false
                    slot.ownerType = SlotOwnerType.NONE
                    slot.ownerButtonTarget = null
                    slot.ownerJoystickTarget = null
                    slot.ownerEditButtonTarget = null
                    slot.currScreenX = Float.NaN
                    slot.currScreenY = Float.NaN
                    slot.prevScreenX = Float.NaN
                    slot.prevScreenY = Float.NaN
                }
            }
            actionsToDispatch = drainControllerActionsLocked()
            forwardedToDispatch = drainForwardedActionsLocked()
        }
        dispatchControllerActions(actionsToDispatch)
        if (forwardedToDispatch.isNotEmpty()) {
            callbacks.onForwardedTouchActions(forwardedToDispatch)
        }
    }

    fun onMtPosX(parsedX: Int) {
        synchronized(touchLock) {
            val slot = slots[currentSlot]
            if (!slot.isActive) {
                slot.isActive = true
            }
            slot.rawX = parsedX
            slot.hasRawX = true
            slot.dirtyInFrame = true
        }
    }

    fun onMtPosY(parsedY: Int) {
        synchronized(touchLock) {
            val slot = slots[currentSlot]
            if (!slot.isActive) {
                slot.isActive = true
            }
            slot.rawY = parsedY
            slot.hasRawY = true
            slot.dirtyInFrame = true
        }
    }

    fun onBtnTouchUp() {
        val actionsToDispatch: List<ControllerDispatchAction>
        val forwardedToDispatch: List<ForwardedTouchOp>
        synchronized(touchLock) {
            for (s in 0 until MAX_SLOTS) {
                if (slots[s].isActive) {
                    releaseSlotOwnerLocked(s, isCancel = false)
                }
                slots[s].reset()
            }
            cameraSlot = -1
            actionsToDispatch = drainControllerActionsLocked()
            forwardedToDispatch = drainForwardedActionsLocked()
        }
        ControllerStateController.setRawTouchFingerDown(false)
        dispatchControllerActions(actionsToDispatch)
        if (forwardedToDispatch.isNotEmpty()) {
            callbacks.onForwardedTouchActions(forwardedToDispatch)
        }
    }

    fun onSynReportFromGetevent(sessionId: Long, kernelMs: Double) {
        val nowUptime = SystemClock.uptimeMillis()
        processFrame(sessionId, nowUptime, kernelMs)
    }

    // =====================================================
    // Jalur input terstruktur batch dari UserService (Kunci Sentuh B1)
    // =====================================================

    fun processRawTouchBatch(
        sessionId: Long,
        slotsArr: IntArray?,
        trackingIds: IntArray?,
        posX: IntArray?,
        posY: IntArray?,
        actions: IntArray?
    ) {
        if (slotsArr == null || trackingIds == null || posX == null || posY == null || actions == null) {
            return
        }
        val count = minOf(slotsArr.size, trackingIds.size, posX.size, posY.size, actions.size)
        if (count <= 0) return

        val nowUptime = SystemClock.uptimeMillis()
        var hasDirtyUnflushed = false

        for (i in 0 until count) {
            if (sessionId != activeSessionId) return
            val slotIdx = slotsArr[i]
            if (slotIdx == -1) {
                processFrame(sessionId, nowUptime, Double.NaN)
                hasDirtyUnflushed = false
                continue
            }
            if (slotIdx !in 0 until MAX_SLOTS) continue

            val tid = trackingIds[i]
            val rx = posX[i]
            val ry = posY[i]
            val act = actions[i]

            val actionsToDispatch: List<ControllerDispatchAction>
            val forwardedToDispatch: List<ForwardedTouchOp>
            synchronized(touchLock) {
                if (sessionId != activeSessionId) return
                val slot = slots[slotIdx]
                if (act == ACTION_UP || tid < 0) {
                    releaseSlotOwnerLocked(slotIdx, isCancel = false)
                    slot.reset()
                    if (cameraSlot == slotIdx) {
                        cameraSlot = -1
                    }
                    hasDirtyUnflushed = true
                } else {
                    if (act == ACTION_DOWN || !slot.isActive || (slot.trackingId != -1 && slot.trackingId != tid)) {
                        if (slot.isActive) {
                            releaseSlotOwnerLocked(slotIdx, isCancel = true)
                            slot.reset()
                        }
                        slot.isActive = true
                        slot.trackingId = tid
                        slot.decisionMade = false
                        slot.ignoredAsButton = false
                        slot.ownerType = SlotOwnerType.NONE
                        slot.ownerButtonTarget = null
                        slot.ownerJoystickTarget = null
                        slot.ownerEditButtonTarget = null
                        slot.currScreenX = Float.NaN
                        slot.currScreenY = Float.NaN
                        slot.prevScreenX = Float.NaN
                        slot.prevScreenY = Float.NaN
                    }
                    slot.rawX = rx
                    slot.rawY = ry
                    slot.hasRawX = true
                    slot.hasRawY = true
                    slot.dirtyInFrame = true
                    hasDirtyUnflushed = true
                }
                actionsToDispatch = drainControllerActionsLocked()
                forwardedToDispatch = drainForwardedActionsLocked()
            }
            dispatchControllerActions(actionsToDispatch)
            if (forwardedToDispatch.isNotEmpty()) {
                callbacks.onForwardedTouchActions(forwardedToDispatch)
            }
        }

        if (hasDirtyUnflushed && sessionId == activeSessionId) {
            processFrame(sessionId, nowUptime, Double.NaN)
        }
    }

    private fun processFrame(sessionId: Long, nowUptime: Long, kernelMs: Double) {
        var pendingMoveDx = 0f
        var pendingMoveDy = 0f
        var pendingMoveStarted = false
        var pendingMoveEnded = false
        var pendingLeftClick = false
        var pendingRightClick = false
        var pendingDragEndedButton = 0
        var pendingScrollV = 0f
        var controllerActions: List<ControllerDispatchAction> = emptyList()
        var forwardedActions: List<ForwardedTouchOp> = emptyList()
        var cancelAllForwardedReason: String? = null

        synchronized(touchLock) {
            if (sessionId != activeSessionId) return

            val dtMs = if (!kernelMs.isNaN()) {
                val delta = if (!prevSynKernelMs.isNaN()) (kernelMs - prevSynKernelMs).toFloat() else 8f
                prevSynKernelMs = kernelMs
                delta.coerceIn(1f, 100f)
            } else {
                val delta = if (prevFrameUptimeMs > 0L) (nowUptime - prevFrameUptimeMs).toFloat() else 8f
                prevFrameUptimeMs = nowUptime
                delta.coerceIn(4f, 100f)
            }

            if (ControllerStateController.isEditMode.value) {
                for (s in 0 until MAX_SLOTS) {
                    val slot = slots[s]
                    if (slot.isActive) {
                        if (slot.ownerType == SlotOwnerType.FORWARDED) {
                            slot.ownerType = SlotOwnerType.IGNORED
                        }
                        slot.decisionMade = true
                        slot.ignoredAsButton = true
                        slot.dirtyInFrame = false
                    }
                }
                resetGestureStateLocked(cancelPendingTap = true)
                collectAllControllerReleasesLocked()
                pendingForwardedActions.clear()
                if (hitTestMode == SlotHitTestMode.DRIVE_CONTROLLER_DIRECTLY) {
                    cancelAllForwardedReason = "edit_mode"
                }
                prevNonButtonMask = 0
                cameraSlot = -1
                ControllerStateController.setRawTouchFingerDown(false)
                controllerActions = drainControllerActionsLocked()
            } else {
                val isControllerOn = ControllerStateController.isControllerOn.value
                val buttonRects = if (hitTestMode == SlotHitTestMode.IGNORE_CONTROLLER_AND_KEYBOARD &&
                    isControllerOn
                ) {
                    ControllerStateController.controllerButtonRects.value
                } else {
                    emptyList()
                }
                val rawTargets = if (hitTestMode == SlotHitTestMode.DRIVE_CONTROLLER_DIRECTLY &&
                    isControllerOn
                ) {
                    ControllerStateController.rawControllerTargets
                } else {
                    emptyList()
                }
                val kbRect = keyboardExclusionRect
                val forwardKeyboard = (hitTestMode == SlotHitTestMode.DRIVE_CONTROLLER_DIRECTLY) &&
                    ControllerConfigStore.systemTouchLockForwardKeyboard.value
                val forwardEdges = (hitTestMode == SlotHitTestMode.DRIVE_CONTROLLER_DIRECTLY) &&
                    ControllerConfigStore.systemTouchLockForwardEdges.value
                val edgeWidthPx = if (forwardEdges) {
                    val density = appContext.resources.displayMetrics.density
                    (ControllerConfigStore.systemTouchLockEdgeWidthDp.value * density)
                        .roundToInt()
                        .coerceIn(1, (minOf(screenWidthPx, screenHeightPx) / 2).coerceAtLeast(1))
                } else {
                    0
                }
                val maxScreenX = (screenWidthPx - 1).coerceAtLeast(1).toFloat()
                val maxScreenY = (screenHeightPx - 1).coerceAtLeast(1).toFloat()
                val canEmit = callbacks.canEmitRawMouseMove()
                var currNonButtonMask = 0
                var unresolvedNonButtonDown = false

                for (s in 0 until MAX_SLOTS) {
                    val slot = slots[s]
                    if (!slot.isActive) continue
                    if (!slot.hasRawX || !slot.hasRawY) {
                        if (!slot.decisionMade || !slot.ignoredAsButton) {
                            unresolvedNonButtonDown = true
                        }
                        slot.dirtyInFrame = false
                        continue
                    }

                    val screenPt = convertRawToScreenLocked(slot.rawX, slot.rawY)
                    val sx = screenPt.first
                    val sy = screenPt.second
                    slot.currScreenX = sx
                    slot.currScreenY = sy

                    if (!slot.decisionMade) {
                        slot.decisionMade = true
                        slot.prevScreenX = sx
                        slot.prevScreenY = sy
                        val ix = sx.toInt()
                        val iy = sy.toInt()

                        if (hitTestMode == SlotHitTestMode.IGNORE_CONTROLLER_AND_KEYBOARD) {
                            var hitIgnoredArea = !kbRect.isEmpty && kbRect.contains(ix, iy)
                            if (!hitIgnoredArea) {
                                for (i in 0 until buttonRects.size) {
                                    if (buttonRects[i].contains(ix, iy)) {
                                        hitIgnoredArea = true
                                        break
                                    }
                                }
                            }
                            slot.ignoredAsButton = hitIgnoredArea
                            slot.ownerType = if (hitIgnoredArea) SlotOwnerType.IGNORED else SlotOwnerType.GESTURE
                        } else {
                            var claimed = false
                            // 1) Prioritaskan area keyboard (standar maupun melayang + handle geser/resize) bila tampil
                            if (forwardKeyboard && !kbRect.isEmpty && kbRect.contains(ix, iy)) {
                                claimed = true
                                slot.ignoredAsButton = true
                                slot.ownerType = SlotOwnerType.FORWARDED
                                val fx = sx.coerceIn(0f, maxScreenX)
                                val fy = sy.coerceIn(0f, maxScreenY)
                                pendingForwardedActions.add(ForwardedTouchOp.Down(s, fx, fy, "keyboard"))
                            }
                            // 2) Tombol Edit melayang Controller (prioritas sebelum tombol game agar selalu bisa disentuh)
                            if (!claimed) {
                                for (i in 0 until rawTargets.size) {
                                    val target = rawTargets[i]
                                    if (target is RawControllerTarget.EditButtonTarget && target.contains(ix, iy)) {
                                        claimed = true
                                        slot.ignoredAsButton = true
                                        if (activeEditButtonSlot == -1) {
                                            slot.ownerType = SlotOwnerType.EDIT_BUTTON
                                            slot.ownerEditButtonTarget = target
                                            activeEditButtonSlot = s
                                            activeEditButtonTarget = target
                                            pendingControllerActions.add(
                                                ControllerDispatchAction.EditButtonDown(target, sx, sy)
                                            )
                                        } else {
                                            slot.ownerType = SlotOwnerType.IGNORED
                                        }
                                        break
                                    }
                                }
                            }
                            // 3) Tombol Controller
                            if (!claimed) {
                                for (i in 0 until rawTargets.size) {
                                    val target = rawTargets[i]
                                    if (target is RawControllerTarget.ButtonTarget && target.contains(ix, iy)) {
                                        claimed = true
                                        slot.ignoredAsButton = true
                                        slot.ownerType = SlotOwnerType.BUTTON
                                        slot.ownerButtonTarget = target
                                        val prevCount = pressedButtonCounts[target.id] ?: 0
                                        pressedButtonCounts[target.id] = prevCount + 1
                                        pressedButtonTargets[target.id] = target
                                        if (prevCount == 0) {
                                            pendingControllerActions.add(ControllerDispatchAction.ButtonDown(target))
                                        }
                                        break
                                    }
                                }
                            }
                            // 4) Joystick WASD Controller
                            if (!claimed) {
                                for (i in 0 until rawTargets.size) {
                                    val target = rawTargets[i]
                                    if (target is RawControllerTarget.JoystickTarget && target.contains(ix, iy)) {
                                        claimed = true
                                        slot.ignoredAsButton = true
                                        val existingSlot = activeJoystickSlots[target.id]
                                        if (existingSlot == null) {
                                            slot.ownerType = SlotOwnerType.JOYSTICK
                                            slot.ownerJoystickTarget = target
                                            activeJoystickSlots[target.id] = s
                                            activeJoystickTargets[target.id] = target
                                            pendingControllerActions.add(ControllerDispatchAction.JoyDown(target, sx, sy))
                                        } else {
                                            slot.ownerType = SlotOwnerType.IGNORED
                                        }
                                        break
                                    }
                                }
                            }
                            // 5) Zona tepi layar (atas, bawah, kiri, kanan) untuk panel notifikasi / home / back
                            if (!claimed && forwardEdges && edgeWidthPx > 0) {
                                val edgeZone = when {
                                    iy < edgeWidthPx -> "tepi-atas"
                                    iy >= (screenHeightPx - edgeWidthPx) -> "tepi-bawah"
                                    ix < edgeWidthPx -> "tepi-kiri"
                                    ix >= (screenWidthPx - edgeWidthPx) -> "tepi-kanan"
                                    else -> null
                                }
                                if (edgeZone != null) {
                                    claimed = true
                                    slot.ignoredAsButton = true
                                    slot.ownerType = SlotOwnerType.FORWARDED
                                    val fx = sx.coerceIn(0f, maxScreenX)
                                    val fy = sy.coerceIn(0f, maxScreenY)
                                    pendingForwardedActions.add(ForwardedTouchOp.Down(s, fx, fy, edgeZone))
                                }
                            }
                            if (!claimed) {
                                slot.ignoredAsButton = false
                                slot.ownerType = SlotOwnerType.GESTURE
                            }
                        }
                    } else if (slot.dirtyInFrame && slot.ownerType == SlotOwnerType.EDIT_BUTTON) {
                        val editTarget = slot.ownerEditButtonTarget
                        if (editTarget != null && activeEditButtonSlot == s) {
                            pendingControllerActions.add(
                                ControllerDispatchAction.EditButtonMove(editTarget, sx, sy)
                            )
                        }
                    } else if (slot.dirtyInFrame && slot.ownerType == SlotOwnerType.JOYSTICK) {
                        val joyTarget = slot.ownerJoystickTarget
                        if (joyTarget != null && activeJoystickSlots[joyTarget.id] == s) {
                            pendingControllerActions.add(ControllerDispatchAction.JoyMove(joyTarget, sx, sy))
                        }
                    } else if (slot.dirtyInFrame && slot.ownerType == SlotOwnerType.FORWARDED) {
                        val fx = sx.coerceIn(0f, maxScreenX)
                        val fy = sy.coerceIn(0f, maxScreenY)
                        if (slot.prevScreenX.isNaN() || slot.prevScreenY.isNaN() ||
                            sx != slot.prevScreenX || sy != slot.prevScreenY
                        ) {
                            pendingForwardedActions.add(ForwardedTouchOp.Move(s, fx, fy))
                        }
                    }

                    if (!slot.ignoredAsButton) {
                        currNonButtonMask = currNonButtonMask or (1 shl s)
                    }
                }

                ControllerStateController.setRawTouchFingerDown(currNonButtonMask != 0 || unresolvedNonButtonDown)

                val prevMask = prevNonButtonMask
                val newlyDownMask = currNonButtonMask and prevMask.inv()
                val liftedMask = prevMask and currNonButtonMask.inv()
                prevNonButtonMask = currNonButtonMask

                // 1) Jari baru terangkat saat masih ada jari lain
                if (liftedMask != 0 && currNonButtonMask != 0) {
                    if (isTwoFingerPending) {
                        val s1Lifted = scrollSlot1 >= 0 && ((liftedMask ushr scrollSlot1) and 1) != 0
                        val s2Lifted = scrollSlot2 >= 0 && ((liftedMask ushr scrollSlot2) and 1) != 0
                        if (s1Lifted || s2Lifted) {
                            cancelTwoFingerHoldLocked()
                            if (s1Lifted) scrollSlot1 = -1
                            if (s2Lifted) scrollSlot2 = -1
                            twoFingerOneLifted = true
                            if ((nowUptime - gestureFinger1DownTimeMs) > PointerConfig.twoFingerTapMaxMs) {
                                twoFingerEligibleForTap = false
                            }
                        }
                    } else if (isTwoFingerDragging) {
                        if (scrollSlot1 >= 0 && ((liftedMask ushr scrollSlot1) and 1) != 0) {
                            scrollSlot1 = -1
                            if (scrollSlot2 in 0 until MAX_SLOTS && slots[scrollSlot2].isActive) {
                                prevTwoFingerMidX = slots[scrollSlot2].currScreenX
                                prevTwoFingerMidY = slots[scrollSlot2].currScreenY
                                prevTwoFingerTimeMs = nowUptime
                            }
                        } else if (scrollSlot2 >= 0 && ((liftedMask ushr scrollSlot2) and 1) != 0) {
                            scrollSlot2 = -1
                            if (scrollSlot1 in 0 until MAX_SLOTS && slots[scrollSlot1].isActive) {
                                prevTwoFingerMidX = slots[scrollSlot1].currScreenX
                                prevTwoFingerMidY = slots[scrollSlot1].currScreenY
                                prevTwoFingerTimeMs = nowUptime
                            }
                        }
                    } else if (isTwoFingerScrolling) {
                        val s1Lifted = scrollSlot1 >= 0 && ((liftedMask ushr scrollSlot1) and 1) != 0
                        val s2Lifted = scrollSlot2 >= 0 && ((liftedMask ushr scrollSlot2) and 1) != 0
                        if (s1Lifted || s2Lifted) {
                            isTwoFingerScrolling = false
                            gestureIgnoreUntilAllUp = true
                            scrollSlot1 = -1
                            scrollSlot2 = -1
                        }
                    } else if (gestureIsHolding && gesturePrimarySlot >= 0 &&
                        ((liftedMask ushr gesturePrimarySlot) and 1) != 0
                    ) {
                        gestureIsHolding = false
                        gestureIsFingerDown = false
                        gestureIgnoreUntilAllUp = true
                        val btn = gestureActiveDragButton
                        gestureActiveDragButton = 0
                        gesturePrimarySlot = -1
                        if (btn != 0 && canEmit) {
                            pendingDragEndedButton = btn
                        }
                    }
                }

                // 2) Jari baru turun (non-tombol)
                if (newlyDownMask != 0 && canEmit) {
                    for (s in 0 until MAX_SLOTS) {
                        if (((newlyDownMask ushr s) and 1) == 0) continue
                        val slot = slots[s]
                        if (!gestureIsFingerDown &&
                            !gestureIsHolding &&
                            !isTwoFingerPending &&
                            !isTwoFingerDragging &&
                            !isTwoFingerScrolling &&
                            !gestureIgnoreUntilAllUp
                        ) {
                            val clickMode = ControllerConfigStore.uhidClickMode.value
                            val hasPendingTap = (clickMode == UhidClickMode.DOUBLE_TAP) && (pendingSingleTapRunnable != null)
                            cancelPendingSingleTapLocked()
                            cancelHoldLocked()
                            cancelTwoFingerHoldLocked()

                            gestureIsSecondTap = hasPendingTap
                            gestureHasCrossedSlop = false
                            gestureMoveStartedEmitted = false
                            gestureIsFingerDown = true
                            gestureIsHolding = false
                            gestureActiveDragButton = 0
                            gesturePrimarySlot = s

                            gestureDownScreenX = slot.currScreenX
                            gestureDownScreenY = slot.currScreenY
                            gestureDownTimeMs = nowUptime
                            gestureTotalMovementPx = 0f

                            gestureFinger1DownX = slot.currScreenX
                            gestureFinger1DownY = slot.currScreenY
                            gestureFinger1DownTimeMs = nowUptime
                            gestureFinger1MaxDispPx = 0f
                            finger2MaxDispPx = 0f

                            if (cameraSlot == -1) {
                                cameraSlot = s
                            }
                            scheduleHoldLocked(sessionId)
                        } else if (gestureIsFingerDown &&
                            !gestureIsHolding &&
                            !isTwoFingerPending &&
                            !isTwoFingerDragging &&
                            !isTwoFingerScrolling &&
                            !gestureIgnoreUntilAllUp &&
                            s != gesturePrimarySlot &&
                            gesturePrimarySlot in 0 until MAX_SLOTS &&
                            slots[gesturePrimarySlot].isActive
                        ) {
                            cancelPendingSingleTapLocked()
                            cancelHoldLocked()
                            gestureIsFingerDown = false
                            gestureIsSecondTap = false

                            scrollSlot1 = gesturePrimarySlot
                            scrollSlot2 = s
                            val slot1 = slots[scrollSlot1]
                            val disp1 = hypot(
                                (slot1.currScreenX - gestureFinger1DownX).toDouble(),
                                (slot1.currScreenY - gestureFinger1DownY).toDouble()
                            ).toFloat()
                            if (disp1 > gestureFinger1MaxDispPx) {
                                gestureFinger1MaxDispPx = disp1
                            }

                            finger2DownX = slot.currScreenX
                            finger2DownY = slot.currScreenY
                            finger2DownTimeMs = nowUptime
                            finger2MaxDispPx = 0f

                            twoFingerHoldRef1X = slot1.currScreenX
                            twoFingerHoldRef1Y = slot1.currScreenY

                            val touchGapMs = (finger2DownTimeMs - gestureFinger1DownTimeMs).coerceAtLeast(0L)
                            twoFingerEligibleForTap =
                                (touchGapMs <= PointerConfig.twoFingerTapWindowMs) &&
                                    (gestureFinger1MaxDispPx < PointerConfig.twoFingerSlopPx)

                            isTwoFingerPending = true
                            twoFingerOneLifted = false
                            lastPendingMidX = (slot1.currScreenX + slot.currScreenX) / 2f
                            lastPendingMidY = (slot1.currScreenY + slot.currScreenY) / 2f
                            lastPendingAvgY = lastPendingMidY
                            lastPendingTimeMs = nowUptime

                            scheduleTwoFingerHoldLocked(sessionId)
                        }
                    }
                }

                // 3) Pergerakan (scroll 2 jari, drag 2 jari, atau geseran/hover 1 jari)
                if (currNonButtonMask != 0) {
                    if (isTwoFingerPending) {
                        val s1 = if (scrollSlot1 in 0 until MAX_SLOTS && slots[scrollSlot1].isActive) slots[scrollSlot1] else null
                        val s2 = if (scrollSlot2 in 0 until MAX_SLOTS && slots[scrollSlot2].isActive) slots[scrollSlot2] else null
                        if (!twoFingerOneLifted && s1 != null && s2 != null) {
                            val tapDisp1 = hypot(
                                (s1.currScreenX - gestureFinger1DownX).toDouble(),
                                (s1.currScreenY - gestureFinger1DownY).toDouble()
                            ).toFloat()
                            if (tapDisp1 > gestureFinger1MaxDispPx) gestureFinger1MaxDispPx = tapDisp1
                            val tapDisp2 = hypot(
                                (s2.currScreenX - finger2DownX).toDouble(),
                                (s2.currScreenY - finger2DownY).toDouble()
                            ).toFloat()
                            if (tapDisp2 > finger2MaxDispPx) finger2MaxDispPx = tapDisp2

                            val holdDisp1 = hypot(
                                (s1.currScreenX - twoFingerHoldRef1X).toDouble(),
                                (s1.currScreenY - twoFingerHoldRef1Y).toDouble()
                            ).toFloat()
                            val holdDisp2 = hypot(
                                (s2.currScreenX - finger2DownX).toDouble(),
                                (s2.currScreenY - finger2DownY).toDouble()
                            ).toFloat()

                            if (holdDisp1 >= PointerConfig.twoFingerSlopPx ||
                                holdDisp2 >= PointerConfig.twoFingerSlopPx
                            ) {
                                cancelTwoFingerHoldLocked()
                                isTwoFingerPending = false
                                twoFingerEligibleForTap = false
                                isTwoFingerScrolling = true
                                prevScrollAvgY = lastPendingAvgY
                                prevScrollTimeMs = lastPendingTimeMs
                                if (canEmit && !gestureMoveStartedEmitted) {
                                    gestureMoveStartedEmitted = true
                                    pendingMoveStarted = true
                                }
                                val avgY = (s1.currScreenY + s2.currScreenY) / 2f
                                val dy = avgY - prevScrollAvgY
                                val dt = (nowUptime - prevScrollTimeMs).coerceAtLeast(1L)
                                prevScrollAvgY = avgY
                                prevScrollTimeMs = nowUptime
                                if (canEmit && abs(dy) > 0.01f) {
                                    val gain = PointerConfig.calculateScrollGain(abs(dy) / dt.toFloat())
                                    val rawV = (dy * gain) / PointerConfig.scrollPxPerNotch
                                    pendingScrollV += if (PointerConfig.naturalScroll) rawV else -rawV
                                }
                            } else {
                                lastPendingMidX = (s1.currScreenX + s2.currScreenX) / 2f
                                lastPendingMidY = (s1.currScreenY + s2.currScreenY) / 2f
                                lastPendingAvgY = lastPendingMidY
                                lastPendingTimeMs = nowUptime
                            }
                        } else {
                            if (s1 != null) {
                                val d = hypot(
                                    (s1.currScreenX - gestureFinger1DownX).toDouble(),
                                    (s1.currScreenY - gestureFinger1DownY).toDouble()
                                ).toFloat()
                                if (d > gestureFinger1MaxDispPx) gestureFinger1MaxDispPx = d
                                if (gestureFinger1MaxDispPx >= PointerConfig.twoFingerSlopPx) {
                                    twoFingerEligibleForTap = false
                                }
                            }
                            if (s2 != null) {
                                val d = hypot(
                                    (s2.currScreenX - finger2DownX).toDouble(),
                                    (s2.currScreenY - finger2DownY).toDouble()
                                ).toFloat()
                                if (d > finger2MaxDispPx) finger2MaxDispPx = d
                                if (finger2MaxDispPx >= PointerConfig.twoFingerSlopPx) {
                                    twoFingerEligibleForTap = false
                                }
                            }
                        }
                    } else if (isTwoFingerDragging) {
                        val s1 = if (scrollSlot1 in 0 until MAX_SLOTS && slots[scrollSlot1].isActive) slots[scrollSlot1] else null
                        val s2 = if (scrollSlot2 in 0 until MAX_SLOTS && slots[scrollSlot2].isActive) slots[scrollSlot2] else null
                        val midX: Float
                        val midY: Float
                        val hasPos: Boolean
                        when {
                            s1 != null && s2 != null -> {
                                midX = (s1.currScreenX + s2.currScreenX) / 2f
                                midY = (s1.currScreenY + s2.currScreenY) / 2f
                                hasPos = true
                            }
                            s1 != null -> {
                                midX = s1.currScreenX
                                midY = s1.currScreenY
                                hasPos = true
                            }
                            s2 != null -> {
                                midX = s2.currScreenX
                                midY = s2.currScreenY
                                hasPos = true
                            }
                            else -> {
                                midX = 0f
                                midY = 0f
                                hasPos = false
                            }
                        }
                        if (hasPos) {
                            val dx = midX - prevTwoFingerMidX
                            val dy = midY - prevTwoFingerMidY
                            val dt = (nowUptime - prevTwoFingerTimeMs).coerceAtLeast(1L)
                            prevTwoFingerMidX = midX
                            prevTwoFingerMidY = midY
                            prevTwoFingerTimeMs = nowUptime
                            if (canEmit && (dx != 0f || dy != 0f)) {
                                val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                                val gain = PointerConfig.calculateGain(dist / dt.toFloat())
                                pendingMoveDx += dx * gain
                                pendingMoveDy += dy * gain
                            }
                        }
                    } else if (isTwoFingerScrolling) {
                        val s1 = if (scrollSlot1 in 0 until MAX_SLOTS && slots[scrollSlot1].isActive) slots[scrollSlot1] else null
                        val s2 = if (scrollSlot2 in 0 until MAX_SLOTS && slots[scrollSlot2].isActive) slots[scrollSlot2] else null
                        if (s1 != null && s2 != null && (s1.dirtyInFrame || s2.dirtyInFrame)) {
                            val avgY = (s1.currScreenY + s2.currScreenY) / 2f
                            val dy = avgY - prevScrollAvgY
                            val dt = (nowUptime - prevScrollTimeMs).coerceAtLeast(1L)
                            prevScrollAvgY = avgY
                            prevScrollTimeMs = nowUptime
                            if (canEmit && abs(dy) > 0.01f) {
                                val gain = PointerConfig.calculateScrollGain(abs(dy) / dt.toFloat())
                                val rawV = (dy * gain) / PointerConfig.scrollPxPerNotch
                                pendingScrollV += if (PointerConfig.naturalScroll) rawV else -rawV
                            }
                        }
                    } else if (!gestureIgnoreUntilAllUp) {
                        val pSlot = if (gesturePrimarySlot in 0 until MAX_SLOTS && slots[gesturePrimarySlot].isActive) {
                            slots[gesturePrimarySlot]
                        } else {
                            null
                        }
                        if (pSlot != null && pSlot.dirtyInFrame && !pSlot.prevScreenX.isNaN() && !pSlot.prevScreenY.isNaN()) {
                            val dx = pSlot.currScreenX - pSlot.prevScreenX
                            val dy = pSlot.currScreenY - pSlot.prevScreenY
                            val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                            gestureTotalMovementPx += dist
                            val netDist = hypot(
                                (pSlot.currScreenX - gestureDownScreenX).toDouble(),
                                (pSlot.currScreenY - gestureDownScreenY).toDouble()
                            ).toFloat()
                            if (netDist > gestureFinger1MaxDispPx) {
                                gestureFinger1MaxDispPx = netDist
                            }

                            if (!gestureIsHolding &&
                                !gestureHasCrossedSlop &&
                                (netDist >= PointerConfig.tapSlopPx || gestureTotalMovementPx >= PointerConfig.tapSlopPx)
                            ) {
                                cancelHoldLocked()
                                gestureIsSecondTap = false
                                gestureHasCrossedSlop = true
                                if (canEmit && !gestureMoveStartedEmitted) {
                                    gestureMoveStartedEmitted = true
                                    pendingMoveStarted = true
                                }
                            }

                            if (canEmit && (dx != 0f || dy != 0f)) {
                                val speed = dist / dtMs
                                val gain = PointerConfig.calculateGain(speed)
                                pendingMoveDx += dx * gain
                                pendingMoveDy += dy * gain
                            }
                        }
                    }
                }

                // Perbarui anchor screen tiap slot aktif & bersihkan dirty flag
                for (s in 0 until MAX_SLOTS) {
                    val slot = slots[s]
                    if (slot.isActive && !slot.currScreenX.isNaN() && !slot.currScreenY.isNaN()) {
                        slot.prevScreenX = slot.currScreenX
                        slot.prevScreenY = slot.currScreenY
                    }
                    slot.dirtyInFrame = false
                }

                // 4) Semua jari non-tombol sudah terangkat
                if (currNonButtonMask == 0 && !unresolvedNonButtonDown) {
                    cameraSlot = -1
                    if (isTwoFingerPending) {
                        val touchGapMs = (finger2DownTimeMs - gestureFinger1DownTimeMs).coerceAtLeast(0L)
                        val totalDurationMs = (nowUptime - gestureFinger1DownTimeMs).coerceAtLeast(0L)
                        val shouldRightClick = canEmit &&
                            twoFingerEligibleForTap &&
                            touchGapMs <= PointerConfig.twoFingerTapWindowMs &&
                            totalDurationMs <= PointerConfig.twoFingerTapMaxMs &&
                            gestureFinger1MaxDispPx < PointerConfig.twoFingerSlopPx &&
                            finger2MaxDispPx < PointerConfig.twoFingerSlopPx
                        resetGestureStateLocked(cancelPendingTap = true)
                        if (shouldRightClick) {
                            pendingRightClick = true
                        } else {
                            pendingMoveEnded = true
                        }
                    } else if (isTwoFingerDragging) {
                        val btn = gestureActiveDragButton
                        resetGestureStateLocked(cancelPendingTap = true)
                        if (btn != 0 && canEmit) {
                            pendingDragEndedButton = btn
                        } else {
                            pendingMoveEnded = true
                        }
                    } else if (isTwoFingerScrolling || gestureIgnoreUntilAllUp) {
                        resetGestureStateLocked(cancelPendingTap = true)
                        pendingMoveEnded = true
                    } else if (gestureIsHolding) {
                        val btn = gestureActiveDragButton
                        resetGestureStateLocked(cancelPendingTap = true)
                        if (btn != 0 && canEmit) {
                            pendingDragEndedButton = btn
                        } else {
                            pendingMoveEnded = true
                        }
                    } else if (gestureIsFingerDown) {
                        val wasSecondTap = gestureIsSecondTap
                        val durationMs = (nowUptime - gestureDownTimeMs).coerceAtLeast(0L)
                        val maxDisp = gestureFinger1MaxDispPx
                        val totalMove = gestureTotalMovementPx
                        val crossedSlop = gestureHasCrossedSlop
                        val clickMode = ControllerConfigStore.uhidClickMode.value
                        resetGestureStateLocked(cancelPendingTap = false)

                        if (canEmit &&
                            clickMode == UhidClickMode.DOUBLE_TAP &&
                            wasSecondTap &&
                            durationMs < PointerConfig.holdThresholdMs &&
                            maxDisp < PointerConfig.tapSlopPx &&
                            totalMove < PointerConfig.tapSlopPx &&
                            !crossedSlop
                        ) {
                            pendingRightClick = true
                        } else if (canEmit &&
                            (clickMode == UhidClickMode.INSTANT || !wasSecondTap) &&
                            durationMs < PointerConfig.tapMaxDurationMs &&
                            maxDisp < PointerConfig.tapSlopPx &&
                            totalMove < PointerConfig.tapSlopPx &&
                            !crossedSlop
                        ) {
                            if (clickMode == UhidClickMode.INSTANT) {
                                pendingLeftClick = true
                            } else {
                                scheduleSingleTapLocked(sessionId)
                                pendingMoveEnded = true
                            }
                        } else {
                            pendingMoveEnded = true
                        }
                    }
                }

                controllerActions = drainControllerActionsLocked()
            }
            forwardedActions = drainForwardedActionsLocked()
        }

        if (cancelAllForwardedReason != null) {
            callbacks.onCancelAllForwardedTouches(cancelAllForwardedReason!!)
        }
        if (forwardedActions.isNotEmpty()) {
            callbacks.onForwardedTouchActions(forwardedActions)
        }
        if (controllerActions.isNotEmpty()) {
            dispatchControllerActions(controllerActions)
        }
        if (pendingMoveStarted) {
            callbacks.onMoveStarted()
        }
        if (pendingMoveDx != 0f || pendingMoveDy != 0f) {
            callbacks.onRelativeMouseMove(pendingMoveDx, pendingMoveDy)
        }
        if (pendingScrollV != 0f) {
            callbacks.onScroll(pendingScrollV)
        }
        if (pendingLeftClick) {
            callbacks.onLeftClick()
        }
        if (pendingRightClick) {
            callbacks.onRightClick()
        }
        if (pendingDragEndedButton != 0) {
            callbacks.onDragEnded(pendingDragEndedButton)
        }
        if (pendingMoveEnded) {
            callbacks.onMoveEnded()
        }
    }

    private fun releaseSlotOwnerLocked(slotIndex: Int, isCancel: Boolean) {
        val slot = slots[slotIndex]
        when (slot.ownerType) {
            SlotOwnerType.BUTTON -> {
                val target = slot.ownerButtonTarget
                if (target != null) {
                    val prev = pressedButtonCounts[target.id] ?: 0
                    if (prev <= 1) {
                        pressedButtonCounts.remove(target.id)
                        pressedButtonTargets.remove(target.id)
                        pendingControllerActions.add(ControllerDispatchAction.ButtonUp(target))
                    } else {
                        pressedButtonCounts[target.id] = prev - 1
                    }
                }
            }
            SlotOwnerType.JOYSTICK -> {
                val target = slot.ownerJoystickTarget
                if (target != null && activeJoystickSlots[target.id] == slotIndex) {
                    activeJoystickSlots.remove(target.id)
                    activeJoystickTargets.remove(target.id)
                    pendingControllerActions.add(ControllerDispatchAction.JoyUp(target, isCancel))
                }
            }
            SlotOwnerType.EDIT_BUTTON -> {
                val target = slot.ownerEditButtonTarget
                if (target != null && activeEditButtonSlot == slotIndex) {
                    activeEditButtonSlot = -1
                    activeEditButtonTarget = null
                    pendingControllerActions.add(ControllerDispatchAction.EditButtonUp(target, isCancel))
                }
            }
            SlotOwnerType.FORWARDED -> {
                val maxScreenX = (screenWidthPx - 1).coerceAtLeast(1).toFloat()
                val maxScreenY = (screenHeightPx - 1).coerceAtLeast(1).toFloat()
                val rawScreenX = if (slot.currScreenX.isFinite()) slot.currScreenX else slot.prevScreenX
                val rawScreenY = if (slot.currScreenY.isFinite()) slot.currScreenY else slot.prevScreenY
                val fx = if (rawScreenX.isFinite()) rawScreenX.coerceIn(0f, maxScreenX) else Float.NaN
                val fy = if (rawScreenY.isFinite()) rawScreenY.coerceIn(0f, maxScreenY) else Float.NaN
                pendingForwardedActions.add(
                    ForwardedTouchOp.Up(
                        slotIndex = slotIndex,
                        sx = fx,
                        sy = fy,
                        isCancel = isCancel
                    )
                )
            }
            else -> Unit
        }
        slot.ownerType = SlotOwnerType.NONE
        slot.ownerButtonTarget = null
        slot.ownerJoystickTarget = null
        slot.ownerEditButtonTarget = null
    }

    private fun collectAllControllerReleasesLocked() {
        if (pressedButtonTargets.isNotEmpty()) {
            for (target in pressedButtonTargets.values) {
                pendingControllerActions.add(ControllerDispatchAction.ButtonUp(target))
            }
            pressedButtonTargets.clear()
            pressedButtonCounts.clear()
        }
        if (activeJoystickTargets.isNotEmpty()) {
            for (target in activeJoystickTargets.values) {
                pendingControllerActions.add(ControllerDispatchAction.JoyUp(target, true))
            }
            activeJoystickTargets.clear()
            activeJoystickSlots.clear()
        }
        val editTarget = activeEditButtonTarget
        if (editTarget != null) {
            pendingControllerActions.add(ControllerDispatchAction.EditButtonUp(editTarget, true))
            activeEditButtonTarget = null
            activeEditButtonSlot = -1
        }
    }

    private fun drainControllerActionsLocked(): List<ControllerDispatchAction> {
        if (pendingControllerActions.isEmpty()) return emptyList()
        val copy = ArrayList<ControllerDispatchAction>(pendingControllerActions)
        pendingControllerActions.clear()
        return copy
    }

    private fun drainForwardedActionsLocked(): List<ForwardedTouchOp> {
        if (pendingForwardedActions.isEmpty()) return emptyList()
        val copy = ArrayList<ForwardedTouchOp>(pendingForwardedActions)
        pendingForwardedActions.clear()
        return copy
    }

    private fun dispatchControllerActions(actions: List<ControllerDispatchAction>) {
        if (actions.isEmpty()) return
        for (i in 0 until actions.size) {
            when (val act = actions[i]) {
                is ControllerDispatchAction.ButtonDown -> {
                    act.target.view.setExternalPressed(true)
                    callbacks.onControllerButtonDown(act.target.config)
                }
                is ControllerDispatchAction.ButtonUp -> {
                    act.target.view.setExternalPressed(false)
                    callbacks.onControllerButtonUp(act.target.id)
                }
                is ControllerDispatchAction.JoyDown -> {
                    val t = act.target
                    t.view.onExternalTouchDown(
                        screenX = act.sx,
                        screenY = act.sy,
                        winLeft = t.left,
                        winTop = t.top,
                        winW = (t.right - t.left).coerceAtLeast(1),
                        winH = (t.bottom - t.top).coerceAtLeast(1)
                    )
                }
                is ControllerDispatchAction.JoyMove -> {
                    val t = act.target
                    t.view.onExternalTouchMove(
                        screenX = act.sx,
                        screenY = act.sy,
                        winLeft = t.left,
                        winTop = t.top,
                        winW = (t.right - t.left).coerceAtLeast(1),
                        winH = (t.bottom - t.top).coerceAtLeast(1)
                    )
                }
                is ControllerDispatchAction.JoyUp -> {
                    val t = act.target
                    t.view.onExternalTouchUp(
                        isCancel = act.isCancel,
                        winW = (t.right - t.left).coerceAtLeast(1),
                        winH = (t.bottom - t.top).coerceAtLeast(1)
                    )
                }
                is ControllerDispatchAction.EditButtonDown -> {
                    act.target.view.onExternalTouchDown(act.sx, act.sy)
                }
                is ControllerDispatchAction.EditButtonMove -> {
                    act.target.view.onExternalTouchMove(act.sx, act.sy)
                }
                is ControllerDispatchAction.EditButtonUp -> {
                    act.target.view.onExternalTouchUp(act.isCancel)
                }
            }
        }
    }

    private fun resetGestureStateLocked(cancelPendingTap: Boolean) {
        cancelHoldLocked()
        cancelTwoFingerHoldLocked()
        if (cancelPendingTap) {
            cancelPendingSingleTapLocked()
        }
        gestureIsFingerDown = false
        gesturePrimarySlot = -1
        gestureIsHolding = false
        gestureActiveDragButton = 0
        gestureIsSecondTap = false
        gestureHasCrossedSlop = false
        gestureMoveStartedEmitted = false
        gestureIgnoreUntilAllUp = false
        gestureDownScreenX = 0f
        gestureDownScreenY = 0f
        gestureDownTimeMs = 0L
        gestureTotalMovementPx = 0f
        gestureFinger1DownX = 0f
        gestureFinger1DownY = 0f
        gestureFinger1DownTimeMs = 0L
        gestureFinger1MaxDispPx = 0f
        finger2DownX = 0f
        finger2DownY = 0f
        finger2DownTimeMs = 0L
        finger2MaxDispPx = 0f
        isTwoFingerPending = false
        twoFingerOneLifted = false
        twoFingerEligibleForTap = false
        isTwoFingerDragging = false
        isTwoFingerScrolling = false
        scrollSlot1 = -1
        scrollSlot2 = -1
        twoFingerHoldRef1X = 0f
        twoFingerHoldRef1Y = 0f
        lastPendingMidX = 0f
        lastPendingMidY = 0f
        lastPendingAvgY = 0f
        lastPendingTimeMs = 0L
        prevTwoFingerMidX = 0f
        prevTwoFingerMidY = 0f
        prevTwoFingerTimeMs = 0L
        prevScrollAvgY = 0f
        prevScrollTimeMs = 0L
    }

    private fun cancelHoldLocked() {
        gestureHoldToken++
        pendingHoldRunnable?.let { gestureHandler.removeCallbacks(it) }
        pendingHoldRunnable = null
    }

    private fun cancelTwoFingerHoldLocked() {
        twoFingerHoldToken++
        pendingTwoFingerHoldRunnable?.let { gestureHandler.removeCallbacks(it) }
        pendingTwoFingerHoldRunnable = null
    }

    private fun cancelPendingSingleTapLocked() {
        pendingTapToken++
        pendingSingleTapRunnable?.let { gestureHandler.removeCallbacks(it) }
        pendingSingleTapRunnable = null
    }

    private fun scheduleHoldLocked(sessionId: Long) {
        cancelHoldLocked()
        val token = gestureHoldToken
        val r = Runnable {
            var dragButton = 0
            synchronized(touchLock) {
                if (token == gestureHoldToken &&
                    sessionId == activeSessionId &&
                    callbacks.canEmitRawMouseMove() &&
                    gestureIsFingerDown &&
                    !gestureIsHolding &&
                    !isTwoFingerPending &&
                    !isTwoFingerDragging &&
                    !isTwoFingerScrolling &&
                    !gestureIgnoreUntilAllUp &&
                    !gestureHasCrossedSlop &&
                    gestureFinger1MaxDispPx < PointerConfig.tapSlopPx &&
                    gestureTotalMovementPx < PointerConfig.tapSlopPx
                ) {
                    gestureIsHolding = true
                    dragButton = if (gestureIsSecondTap) {
                        MotionEvent.BUTTON_SECONDARY
                    } else {
                        MotionEvent.BUTTON_PRIMARY
                    }
                    gestureActiveDragButton = dragButton
                    gestureIsSecondTap = false
                }
                if (token == gestureHoldToken) {
                    pendingHoldRunnable = null
                }
            }
            if (dragButton != 0) {
                callbacks.onDragStarted(dragButton)
            }
        }
        pendingHoldRunnable = r
        gestureHandler.postDelayed(r, PointerConfig.holdThresholdMs)
    }

    private fun scheduleTwoFingerHoldLocked(sessionId: Long) {
        cancelTwoFingerHoldLocked()
        val token = twoFingerHoldToken
        val r = Runnable {
            var startedRightDrag = false
            synchronized(touchLock) {
                if (token == twoFingerHoldToken &&
                    sessionId == activeSessionId &&
                    callbacks.canEmitRawMouseMove() &&
                    isTwoFingerPending &&
                    !twoFingerOneLifted &&
                    !isTwoFingerDragging &&
                    !isTwoFingerScrolling
                ) {
                    val s1 = if (scrollSlot1 in 0 until MAX_SLOTS && slots[scrollSlot1].isActive) slots[scrollSlot1] else null
                    val s2 = if (scrollSlot2 in 0 until MAX_SLOTS && slots[scrollSlot2].isActive) slots[scrollSlot2] else null
                    val d1 = if (s1 != null && !s1.currScreenX.isNaN()) {
                        hypot((s1.currScreenX - twoFingerHoldRef1X).toDouble(), (s1.currScreenY - twoFingerHoldRef1Y).toDouble()).toFloat()
                    } else {
                        0f
                    }
                    val d2 = if (s2 != null && !s2.currScreenX.isNaN()) {
                        hypot((s2.currScreenX - finger2DownX).toDouble(), (s2.currScreenY - finger2DownY).toDouble()).toFloat()
                    } else {
                        0f
                    }
                    if (d1 < PointerConfig.twoFingerSlopPx && d2 < PointerConfig.twoFingerSlopPx) {
                        isTwoFingerPending = false
                        twoFingerEligibleForTap = false
                        isTwoFingerDragging = true
                        gestureIsHolding = true
                        gestureActiveDragButton = MotionEvent.BUTTON_SECONDARY
                        prevTwoFingerMidX = lastPendingMidX
                        prevTwoFingerMidY = lastPendingMidY
                        prevTwoFingerTimeMs = lastPendingTimeMs
                        startedRightDrag = true
                    }
                }
                if (token == twoFingerHoldToken) {
                    pendingTwoFingerHoldRunnable = null
                }
            }
            if (startedRightDrag) {
                callbacks.onDragStarted(MotionEvent.BUTTON_SECONDARY)
            }
        }
        pendingTwoFingerHoldRunnable = r
        gestureHandler.postDelayed(r, PointerConfig.twoFingerHoldMs)
    }

    private fun scheduleSingleTapLocked(sessionId: Long) {
        cancelPendingSingleTapLocked()
        val token = pendingTapToken
        val r = Runnable {
            var shouldClick = false
            synchronized(touchLock) {
                if (token == pendingTapToken &&
                    sessionId == activeSessionId &&
                    callbacks.canEmitRawMouseMove() &&
                    !gestureIsFingerDown &&
                    !gestureIsHolding &&
                    !isTwoFingerPending &&
                    !isTwoFingerDragging &&
                    !isTwoFingerScrolling
                ) {
                    shouldClick = true
                }
                if (token == pendingTapToken) {
                    pendingSingleTapRunnable = null
                }
            }
            if (shouldClick) {
                callbacks.onLeftClick()
            }
        }
        pendingSingleTapRunnable = r
        val waitMs = ControllerConfigStore.uhidDoubleTapWaitMs.value.toLong().coerceIn(
            ControllerConfigStore.MIN_UHID_DOUBLE_TAP_WAIT_MS.toLong(),
            ControllerConfigStore.MAX_UHID_DOUBLE_TAP_WAIT_MS.toLong()
        )
        gestureHandler.postDelayed(r, waitMs)
    }

    private fun invalidatePreviousScreenAnchorsLocked() {
        for (slot in slots) {
            slot.prevScreenX = Float.NaN
            slot.prevScreenY = Float.NaN
        }
    }

    private fun registerDisplayListener() {
        val dm = appContext.getSystemService(DisplayManager::class.java) ?: return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) {
                    refreshDisplayGeometry()
                }
            }
        }
        synchronized(lifecycleLock) {
            displayManager = dm
            displayListener = listener
        }
        try {
            dm.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
        } catch (_: Throwable) {}
    }

    private fun unregisterDisplayListener() {
        val dm: DisplayManager?
        val listener: DisplayManager.DisplayListener?
        synchronized(lifecycleLock) {
            dm = displayManager
            listener = displayListener
            displayManager = null
            displayListener = null
        }
        if (dm != null && listener != null) {
            try {
                dm.unregisterDisplayListener(listener)
            } catch (_: Throwable) {}
        }
    }

    private fun refreshDisplayGeometry() {
        val wm = appContext.getSystemService(WindowManager::class.java)
        val dm = appContext.getSystemService(DisplayManager::class.java)
        val w: Int
        val h: Int
        if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            w = bounds.width().coerceAtLeast(1)
            h = bounds.height().coerceAtLeast(1)
        } else if (wm != null) {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            w = metrics.widthPixels.coerceAtLeast(1)
            h = metrics.heightPixels.coerceAtLeast(1)
        } else {
            val dmRes = appContext.resources.displayMetrics
            w = dmRes.widthPixels.coerceAtLeast(1)
            h = dmRes.heightPixels.coerceAtLeast(1)
        }

        val rot = try {
            dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation
                ?: @Suppress("DEPRECATION") wm?.defaultDisplay?.rotation
                ?: Surface.ROTATION_0
        } catch (_: Throwable) {
            Surface.ROTATION_0
        }

        synchronized(touchLock) {
            val rotationChanged = displayRotation != rot || screenWidthPx != w || screenHeightPx != h
            screenWidthPx = w
            screenHeightPx = h
            displayRotation = rot
            if (rotationChanged) {
                invalidatePreviousScreenAnchorsLocked()
            }
            if (hitTestMode == SlotHitTestMode.IGNORE_CONTROLLER_AND_KEYBOARD ||
                hitTestMode == SlotHitTestMode.DRIVE_CONTROLLER_DIRECTLY
            ) {
                val kbSnapshot = KeyboardDetector.getSnapshot()
                updateKeyboardExclusionRectLocked(kbSnapshot.visible, kbSnapshot.bounds)
            } else {
                keyboardExclusionRect.setEmpty()
            }
        }
    }

    private fun startKeyboardBoundsObserver() {
        stopKeyboardBoundsObserver()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val snapshot = KeyboardDetector.getSnapshot()
        synchronized(touchLock) {
            updateKeyboardExclusionRectLocked(snapshot.visible, snapshot.bounds)
        }
        val job = scope.launch {
            KeyboardDetector.keyboardState.collect { state ->
                synchronized(touchLock) {
                    updateKeyboardExclusionRectLocked(state.visible, state.bounds)
                }
            }
        }
        synchronized(lifecycleLock) {
            keyboardObserverScope = scope
            keyboardObserverJob = job
        }
    }

    private fun stopKeyboardBoundsObserver() {
        val scope: CoroutineScope?
        val job: Job?
        synchronized(lifecycleLock) {
            scope = keyboardObserverScope
            job = keyboardObserverJob
            keyboardObserverScope = null
            keyboardObserverJob = null
        }
        job?.cancel()
        scope?.cancel()
    }

    private fun updateKeyboardExclusionRectLocked(visible: Boolean, bounds: Rect) {
        val kbHeight = bounds.height()
        val isActive = visible &&
            !bounds.isEmpty &&
            kbHeight >= PointerConfig.keyboardMinHeightPx
        if (!isActive) {
            keyboardExclusionRect.setEmpty()
            return
        }
        val w = screenWidthPx.coerceAtLeast(1)
        val h = screenHeightPx.coerceAtLeast(1)
        val isDocked = bounds.bottom >= (h - PointerConfig.keyboardDockedBottomTolerancePx) &&
            bounds.width() >= (w * 0.9f)
        if (isDocked) {
            val pad = PointerConfig.keyboardHolePaddingPx
            keyboardExclusionRect.set(
                (bounds.left - pad).coerceIn(0, w),
                (bounds.top - pad).coerceIn(0, h),
                (bounds.right + pad).coerceIn(0, w),
                (bounds.bottom + pad).coerceIn(0, h)
            )
        } else {
            val density = appContext.resources.displayMetrics.density
            val sideTopPad = maxOf(PointerConfig.keyboardHolePaddingPx, (24f * density).roundToInt())
            val bottomPad = maxOf(PointerConfig.keyboardHolePaddingPx, (32f * density).roundToInt())
            keyboardExclusionRect.set(
                (bounds.left - sideTopPad).coerceIn(0, w),
                (bounds.top - sideTopPad).coerceIn(0, h),
                (bounds.right + sideTopPad).coerceIn(0, w),
                (bounds.bottom + bottomPad).coerceIn(0, h)
            )
        }
    }

    private fun convertRawToScreenLocked(rawX: Int, rawY: Int): Pair<Float, Float> {
        val spanX = (rawMaxX - rawMinX).coerceAtLeast(1).toFloat()
        val spanY = (rawMaxY - rawMinY).coerceAtLeast(1).toFloat()
        val normX = ((rawX - rawMinX).toFloat() / spanX).coerceIn(0f, 1f)
        val normY = ((rawY - rawMinY).toFloat() / spanY).coerceIn(0f, 1f)

        val w = screenWidthPx.toFloat()
        val h = screenHeightPx.toFloat()

        return when (displayRotation) {
            Surface.ROTATION_90 -> Pair(normY * w, (1f - normX) * h)
            Surface.ROTATION_180 -> Pair((1f - normX) * w, (1f - normY) * h)
            Surface.ROTATION_270 -> Pair((1f - normY) * w, normX * h)
            else -> Pair(normX * w, normY * h)
        }
    }

    private fun rotationLabel(rot: Int): String {
        return when (rot) {
            Surface.ROTATION_90 -> "90(landscape)"
            Surface.ROTATION_180 -> "180(portrait-terbalik)"
            Surface.ROTATION_270 -> "270(landscape-terbalik)"
            else -> "0(portrait)"
        }
    }
}
