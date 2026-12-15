package com.sanny.pointertest

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import java.util.UUID
import kotlin.math.roundToInt

class ControllerOverlayManager(
    private val context: Context,
    private val dispatcher: ControllerInputDispatcher
) {

    private data class AttachedButton(
        val view: ControllerButtonView,
        val lp: WindowManager.LayoutParams,
        val wm: WindowManager
    )

    private data class AttachedJoystick(
        val view: ControllerJoystickView,
        val lp: WindowManager.LayoutParams,
        val wm: WindowManager
    )

    private enum class SelectedElementType {
        BUTTON,
        JOYSTICK
    }

    private val attachedButtons = LinkedHashMap<String, AttachedButton>()
    private val attachedJoysticks = LinkedHashMap<String, AttachedJoystick>()
    private var toolbarView: View? = null
    private var toolbarLp: WindowManager.LayoutParams? = null
    private var toolbarWm: WindowManager? = null
    private var toolbarSelectionUpdater: ((Boolean, Boolean) -> Unit)? = null
    private var toolbarLayoutLabelUpdater: ((String) -> Unit)? = null

    private var configPanelView: View? = null
    private var configPanelWm: WindowManager? = null
    private var addChooserView: View? = null
    private var addChooserWm: WindowManager? = null

    private var screenWidth = 1080
    private var screenHeight = 2400
    private var isEditMode = false
    private var isHidden = ControllerStateController.isControllerHidden.value
    private var isShown = false
    private var selectedButtonId: String? = null
    private var selectedElementType: SelectedElementType? = null

    private val recordHideHelper = ControllerRecordHideHelper(context) {
        collectAllAttachedOverlayViews()
    }

    private fun collectAllAttachedOverlayViews(): List<View> {
        val list = ArrayList<View>(attachedButtons.size + attachedJoysticks.size + 4)
        for (attached in attachedButtons.values) {
            list.add(attached.view)
        }
        for (attached in attachedJoysticks.values) {
            list.add(attached.view)
        }
        toolbarView?.let { list.add(it) }
        addChooserView?.let { list.add(it) }
        configPanelView?.let { list.add(it) }
        return list
    }

    fun onHideFromRecordingChanged(enabled: Boolean) {
        recordHideHelper.onHideSettingChanged(enabled)
    }

    fun onControllerHiddenChanged(hidden: Boolean) {
        if (isHidden == hidden) return
        isHidden = hidden
        if (hidden) {
            resetAllJoysticksVisuals()
            dispatcher.releaseControllerOnlyInputs()
        }
        if (isShown) {
            syncButtons(ControllerConfigStore.ensureLoaded(context))
            syncJoysticks(ControllerConfigStore.ensureJoysticksLoaded(context))
            recordHideHelper.startOrRefreshSession()
            publishInteractionRects()
        }
    }

    fun updateScreenSize(width: Int, height: Int) {
        screenWidth = width.coerceAtLeast(1)
        screenHeight = height.coerceAtLeast(1)
        dispatcher.updateScreenSize(screenWidth, screenHeight)
        if (isShown) {
            syncButtons(ControllerConfigStore.ensureLoaded(context))
            syncJoysticks(ControllerConfigStore.ensureJoysticksLoaded(context))
            clampToolbarPosition()
            recordHideHelper.scheduleReapplyAllActiveViews()
            publishInteractionRects()
        }
    }

    fun show(editMode: Boolean) {
        isEditMode = editMode
        isHidden = ControllerStateController.isControllerHidden.value
        isShown = true
        if (!editMode) {
            closeAddChooser()
            closeConfigPanel()
            selectedButtonId = null
            selectedElementType = null
        } else {
            resetAllJoysticksVisuals()
        }
        val list = ControllerConfigStore.ensureLoaded(context)
        val joysticks = ControllerConfigStore.ensureJoysticksLoaded(context)
        syncButtons(list)
        syncJoysticks(joysticks)
        if (editMode) {
            attachToolbarIfNeeded()
        } else {
            removeToolbar()
        }
        publishInteractionRects()
        recordHideHelper.startOrRefreshSession()
    }

    fun hideAll() {
        isShown = false
        isEditMode = false
        isHidden = false
        selectedButtonId = null
        selectedElementType = null
        recordHideHelper.onControllerHidden()
        closeAddChooser()
        closeConfigPanel()
        removeToolbar()
        removeAllButtonViews()
        removeAllJoystickViews()
        dispatcher.releaseAllJoystickKeys()
        ControllerStateController.setControllerButtonRects(emptyList())
        ControllerStateController.setRawControllerTargets(emptyList())
        ControllerStateController.setControllerEditForwardRects(emptyList())
    }

    fun resetAllJoysticksVisuals() {
        for (attached in attachedButtons.values) {
            attached.view.forceReleaseVisual()
        }
        for (attached in attachedJoysticks.values) {
            attached.view.resetState()
        }
        dispatcher.releaseAllJoystickKeys()
    }

    fun reattachOverlaysToFront() {
        if (!isShown) return
        val wasConfigOpenForId = if (configPanelView != null) selectedButtonId else null
        val wasConfigType = if (configPanelView != null) selectedElementType else null
        closeAddChooser()
        closeConfigPanel()
        removeToolbar()
        removeAllButtonViews()
        removeAllJoystickViews()
        syncButtons(ControllerConfigStore.ensureLoaded(context))
        syncJoysticks(ControllerConfigStore.ensureJoysticksLoaded(context))
        if (isEditMode) {
            attachToolbarIfNeeded()
            if (wasConfigOpenForId != null) {
                when (wasConfigType) {
                    SelectedElementType.JOYSTICK -> {
                        val joy = ControllerConfigStore.ensureJoysticksLoaded(context)
                            .firstOrNull { it.id == wasConfigOpenForId }
                        if (joy != null) {
                            openJoystickConfigPanel(joy)
                        }
                    }
                    else -> {
                        val btn = ControllerConfigStore.ensureLoaded(context)
                            .firstOrNull { it.id == wasConfigOpenForId }
                        if (btn != null) {
                            openConfigPanel(btn)
                        }
                    }
                }
            }
        }
        publishInteractionRects()
        recordHideHelper.startOrRefreshSession()
    }

    fun onButtonsChanged(list: List<ControllerButtonConfig>) {
        if (!isShown) return
        syncButtons(list)
    }

    fun onButtonScaleChanged() {
        if (!isShown) return
        syncButtons(ControllerConfigStore.ensureLoaded(context))
    }

    fun onJoysticksChanged(list: List<ControllerJoystickConfig>) {
        if (!isShown) return
        syncJoysticks(list)
    }

    fun onLatchedButtonsChanged(latchedIds: Set<String>) {
        if (!isShown) return
        for ((id, attached) in attachedButtons) {
            attached.view.setLeverLatched(!isEditMode && (id in latchedIds))
        }
    }

    fun onActiveLayoutDisplayNameChanged(label: String) {
        toolbarLayoutLabelUpdater?.invoke(label)
    }

    private fun resolveTarget(): Pair<WindowManager?, Int> {
        val accService = if (KeyboardAccessibilityService.isConnected.value) {
            KeyboardAccessibilityService.instance
        } else {
            null
        }
        val accWm = accService?.getSystemService(WindowManager::class.java)
        if (accWm != null) {
            return Pair(accWm, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        }
        val appWm = context.getSystemService(WindowManager::class.java)
        val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        return Pair(appWm, flag)
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)
    }

    private fun syncButtons(list: List<ControllerButtonConfig>) {
        val (targetWm, layoutFlag) = resolveTarget()
        val wm = targetWm ?: return

        val visibleList = if (isHidden) {
            list.filter { it.actionType == ControllerActionType.HIDE }
        } else {
            list
        }

        val desiredIds = visibleList.map { it.id }.toSet()
        val toRemove = attachedButtons.keys.filter { it !in desiredIds }
        for (id in toRemove) {
            attachedButtons.remove(id)?.let { attached ->
                dispatcher.onButtonReleased(id, isCancel = true)
                try {
                    attached.wm.removeView(attached.view)
                } catch (_: Throwable) {}
            }
        }

        if (selectedElementType == SelectedElementType.BUTTON &&
            selectedButtonId != null &&
            selectedButtonId !in desiredIds
        ) {
            selectedButtonId = null
            selectedElementType = null
            closeConfigPanel()
        }

        val scalePercent = ControllerConfigStore.buttonScalePercent.value
        val latchedIds = ControllerStateController.latchedButtonIds.value
        for (cfg in visibleList) {
            val baseSize = (cfg.sizeDp * scalePercent) / 100f
            val effectiveSizeDp = if (!isEditMode && isHidden && cfg.actionType == ControllerActionType.HIDE) {
                (baseSize * 0.65f).roundToInt().coerceAtLeast(32)
            } else {
                baseSize.roundToInt().coerceAtLeast(20)
            }
            val sizePx = dpToPx(effectiveSizeDp)
            val maxX = (screenWidth - sizePx).coerceAtLeast(0)
            val maxY = (screenHeight - sizePx).coerceAtLeast(0)
            val targetX = (cfg.xRatio * maxX).toInt().coerceIn(0, maxX)
            val targetY = (cfg.yRatio * maxY).toInt().coerceIn(0, maxY)
            val isSelected = isEditMode &&
                selectedElementType == SelectedElementType.BUTTON &&
                (cfg.id == selectedButtonId)
            val isLatched = !isEditMode && (cfg.id in latchedIds)

            val existing = attachedButtons[cfg.id]
            if (existing != null && existing.wm === wm && existing.lp.type == layoutFlag) {
                existing.view.updateConfig(cfg, isEditMode, isSelected, scalePercent, isHidden, isLatched)
                if (existing.lp.width != sizePx ||
                    existing.lp.height != sizePx ||
                    existing.lp.x != targetX ||
                    existing.lp.y != targetY
                ) {
                    existing.lp.width = sizePx
                    existing.lp.height = sizePx
                    existing.lp.x = targetX
                    existing.lp.y = targetY
                    try {
                        existing.wm.updateViewLayout(existing.view, existing.lp)
                        recordHideHelper.protectUpdatedWindow(existing.view)
                    } catch (_: Throwable) {}
                }
            } else {
                if (existing != null) {
                    try {
                        existing.wm.removeView(existing.view)
                    } catch (_: Throwable) {}
                    attachedButtons.remove(cfg.id)
                }

                val view = createButtonView(cfg, isSelected, scalePercent)
                val lp = WindowManager.LayoutParams(
                    sizePx,
                    sizePx,
                    layoutFlag,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = targetX
                    y = targetY
                }
                try {
                    wm.addView(view, lp)
                    attachedButtons[cfg.id] = AttachedButton(view, lp, wm)
                    recordHideHelper.protectNewWindow(view)
                } catch (t: Throwable) {
                    Logger.log("Controller", "Gagal memasang tombol ${cfg.label}: ${t.message}")
                }
            }
        }

        if (toRemove.isNotEmpty()) {
            recordHideHelper.scheduleReapplyAllActiveViews()
        }

        updateToolbarSelectionUi()
        publishInteractionRects()
    }

    private fun syncJoysticks(list: List<ControllerJoystickConfig>) {
        val (targetWm, layoutFlag) = resolveTarget()
        val wm = targetWm ?: return

        val visibleList = if (isHidden) emptyList() else list
        val desiredIds = visibleList.map { it.id }.toSet()
        val toRemove = attachedJoysticks.keys.filter { it !in desiredIds }
        for (id in toRemove) {
            attachedJoysticks.remove(id)?.let { attached ->
                attached.view.resetState()
                dispatcher.releaseJoystick(id)
                try {
                    attached.wm.removeView(attached.view)
                } catch (_: Throwable) {}
            }
        }

        if (selectedElementType == SelectedElementType.JOYSTICK &&
            selectedButtonId != null &&
            selectedButtonId !in desiredIds
        ) {
            selectedButtonId = null
            selectedElementType = null
            closeConfigPanel()
        }

        for (cfg in visibleList) {
            val winW: Int
            val winH: Int
            val targetX: Int
            val targetY: Int

            if (cfg.mode == ControllerJoystickMode.FLOATING) {
                winW = dpToPx(cfg.areaWidthDp).coerceAtMost(screenWidth)
                winH = dpToPx(cfg.areaHeightDp).coerceAtMost(screenHeight)
                val maxX = (screenWidth - winW).coerceAtLeast(0)
                val maxY = (screenHeight - winH).coerceAtLeast(0)
                targetX = (cfg.areaXRatio * maxX).toInt().coerceIn(0, maxX)
                targetY = (cfg.areaYRatio * maxY).toInt().coerceIn(0, maxY)
            } else {
                winW = dpToPx(cfg.sizeDp).coerceAtMost(screenWidth)
                winH = dpToPx(cfg.sizeDp).coerceAtMost(screenHeight)
                val maxX = (screenWidth - winW).coerceAtLeast(0)
                val maxY = (screenHeight - winH).coerceAtLeast(0)
                targetX = (cfg.xRatio * maxX).toInt().coerceIn(0, maxX)
                targetY = (cfg.yRatio * maxY).toInt().coerceIn(0, maxY)
            }

            val isSelected = isEditMode &&
                selectedElementType == SelectedElementType.JOYSTICK &&
                (cfg.id == selectedButtonId)

            val existing = attachedJoysticks[cfg.id]
            if (existing != null && existing.wm === wm && existing.lp.type == layoutFlag) {
                existing.view.updateConfig(cfg, isEditMode, isSelected)
                if (existing.lp.width != winW ||
                    existing.lp.height != winH ||
                    existing.lp.x != targetX ||
                    existing.lp.y != targetY
                ) {
                    existing.lp.width = winW
                    existing.lp.height = winH
                    existing.lp.x = targetX
                    existing.lp.y = targetY
                    try {
                        existing.wm.updateViewLayout(existing.view, existing.lp)
                        recordHideHelper.protectUpdatedWindow(existing.view)
                    } catch (_: Throwable) {}
                }
            } else {
                if (existing != null) {
                    existing.view.resetState()
                    dispatcher.releaseJoystick(cfg.id)
                    try {
                        existing.wm.removeView(existing.view)
                    } catch (_: Throwable) {}
                    attachedJoysticks.remove(cfg.id)
                }

                val view = createJoystickView(cfg, isSelected)
                val lp = WindowManager.LayoutParams(
                    winW,
                    winH,
                    layoutFlag,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_SPLIT_TOUCH or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = targetX
                    y = targetY
                }
                try {
                    wm.addView(view, lp)
                    attachedJoysticks[cfg.id] = AttachedJoystick(view, lp, wm)
                    recordHideHelper.protectNewWindow(view)
                } catch (t: Throwable) {
                    Logger.log("Controller", "Gagal memasang joystick WASD: ${t.message}")
                }
            }
        }

        if (toRemove.isNotEmpty()) {
            recordHideHelper.scheduleReapplyAllActiveViews()
        }

        updateToolbarSelectionUi()
        publishInteractionRects()
    }

    private fun updateToolbarSelectionUi() {
        val hasSelection = selectedButtonId != null
        val canDelete = if (!hasSelection) {
            false
        } else if (isHidden && selectedElementType == SelectedElementType.BUTTON) {
            attachedButtons[selectedButtonId]?.view?.config?.actionType != ControllerActionType.HIDE
        } else {
            true
        }
        toolbarSelectionUpdater?.invoke(hasSelection, canDelete)
    }

    private fun readViewScreenRect(
        view: View,
        fallbackLp: WindowManager.LayoutParams? = null
    ): Rect? {
        if (view.visibility != View.VISIBLE) return null
        val w = view.width
        val h = view.height
        if (view.isAttachedToWindow && w > 0 && h > 0) {
            val loc = IntArray(2)
            view.getLocationOnScreen(loc)
            return Rect(loc[0], loc[1], loc[0] + w, loc[1] + h)
        }
        if (fallbackLp != null && fallbackLp.width > 0 && fallbackLp.height > 0) {
            return Rect(
                fallbackLp.x,
                fallbackLp.y,
                fallbackLp.x + fallbackLp.width,
                fallbackLp.y + fallbackLp.height
            )
        }
        return null
    }

    private fun attachEditForwardLayoutWatcher(view: View) {
        view.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (isShown && isEditMode &&
                (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom)
            ) {
                publishInteractionRects()
            }
        }
        view.post {
            if (isShown && isEditMode) {
                publishInteractionRects()
            }
        }
    }

    private fun publishInteractionRects() {
        if (!isShown) {
            ControllerStateController.setControllerButtonRects(emptyList())
            ControllerStateController.setRawControllerTargets(emptyList())
            ControllerStateController.setControllerEditForwardRects(emptyList())
            return
        }

        if (isEditMode) {
            ControllerStateController.setControllerButtonRects(emptyList())
            ControllerStateController.setRawControllerTargets(emptyList())
            val editRects = ArrayList<Rect>(attachedButtons.size + attachedJoysticks.size + 4)
            for (attached in attachedButtons.values) {
                readViewScreenRect(attached.view, attached.lp)?.let { editRects.add(it) }
            }
            for (attached in attachedJoysticks.values) {
                readViewScreenRect(attached.view, attached.lp)?.let { editRects.add(it) }
            }
            toolbarView?.let { tv ->
                readViewScreenRect(tv, toolbarLp)?.let { editRects.add(it) }
            }
            addChooserView?.let { chooser ->
                readViewScreenRect(chooser)?.let { editRects.add(it) }
            }
            configPanelView?.let { panel ->
                readViewScreenRect(panel)?.let { editRects.add(it) }
            }
            ControllerStateController.setControllerEditForwardRects(editRects)
            return
        }

        ControllerStateController.setControllerEditForwardRects(emptyList())
        val rects = ArrayList<Rect>(attachedButtons.size + attachedJoysticks.size)
        val targets = ArrayList<RawControllerTarget>(attachedButtons.size + attachedJoysticks.size)
        for (attached in attachedButtons.values) {
            val lp = attached.lp
            val left = lp.x
            val top = lp.y
            val right = left + lp.width
            val bottom = top + lp.height
            rects.add(Rect(left, top, right, bottom))
            targets.add(
                RawControllerTarget.ButtonTarget(
                    id = attached.view.config.id,
                    left = left,
                    top = top,
                    right = right,
                    bottom = bottom,
                    config = attached.view.config,
                    view = attached.view
                )
            )
        }
        for (attached in attachedJoysticks.values) {
            val lp = attached.lp
            val left = lp.x
            val top = lp.y
            val right = left + lp.width
            val bottom = top + lp.height
            rects.add(Rect(left, top, right, bottom))
            targets.add(
                RawControllerTarget.JoystickTarget(
                    id = attached.view.config.id,
                    left = left,
                    top = top,
                    right = right,
                    bottom = bottom,
                    config = attached.view.config,
                    view = attached.view
                )
            )
        }
        ControllerStateController.setControllerButtonRects(rects)
        ControllerStateController.setRawControllerTargets(targets)
    }

    private fun createButtonView(
        cfg: ControllerButtonConfig,
        isSelected: Boolean,
        scalePercent: Int
    ): ControllerButtonView {
        val isLatched = !isEditMode && (cfg.id in ControllerStateController.latchedButtonIds.value)
        return ControllerButtonView(context, cfg).apply {
            updateConfig(cfg, isEditMode, isSelected, scalePercent, isHidden, isLatched)
            onPlayPress = { pressedConfig ->
                dispatcher.onButtonPressed(pressedConfig)
            }
            onPlayRelease = { buttonId, isCancel ->
                dispatcher.onButtonReleased(buttonId, isCancel)
            }
            onEditTap = { tappedConfig ->
                val wasAlreadySelected =
                    (selectedElementType == SelectedElementType.BUTTON && selectedButtonId == tappedConfig.id)
                selectedButtonId = tappedConfig.id
                selectedElementType = SelectedElementType.BUTTON
                refreshButtonSelectionVisuals()
                updateToolbarSelectionUi()
                if (wasAlreadySelected || configPanelView != null) {
                    openConfigPanel(tappedConfig)
                }
            }
            onEditDragMove = { buttonId, dx, dy ->
                val attached = attachedButtons[buttonId]
                if (attached != null) {
                    val maxX = (screenWidth - attached.lp.width).coerceAtLeast(0)
                    val maxY = (screenHeight - attached.lp.height).coerceAtLeast(0)
                    attached.lp.x = (attached.lp.x + dx.toInt()).coerceIn(0, maxX)
                    attached.lp.y = (attached.lp.y + dy.toInt()).coerceIn(0, maxY)
                    try {
                        attached.wm.updateViewLayout(attached.view, attached.lp)
                        recordHideHelper.protectUpdatedWindow(attached.view)
                    } catch (_: Throwable) {}
                    publishInteractionRects()
                }
            }
            onEditDragEnd = { buttonId ->
                val attached = attachedButtons[buttonId]
                if (attached != null) {
                    val maxX = (screenWidth - attached.lp.width).coerceAtLeast(1)
                    val maxY = (screenHeight - attached.lp.height).coerceAtLeast(1)
                    val newXRatio = (attached.lp.x.toFloat() / maxX.toFloat()).coerceIn(0f, 1f)
                    val newYRatio = (attached.lp.y.toFloat() / maxY.toFloat()).coerceIn(0f, 1f)
                    selectedButtonId = buttonId
                    selectedElementType = SelectedElementType.BUTTON
                    ControllerConfigStore.moveButton(context, buttonId, newXRatio, newYRatio)
                    updateToolbarSelectionUi()
                    publishInteractionRects()
                }
            }
        }
    }

    private fun createJoystickView(
        cfg: ControllerJoystickConfig,
        isSelected: Boolean
    ): ControllerJoystickView {
        return ControllerJoystickView(context, cfg).apply {
            updateConfig(cfg, isEditMode, isSelected)
            onDirectionChanged = { joyId, direction ->
                dispatcher.onJoystickDirectionChanged(joyId, direction)
            }
            onEditTap = { tappedConfig ->
                val wasAlreadySelected =
                    (selectedElementType == SelectedElementType.JOYSTICK && selectedButtonId == tappedConfig.id)
                selectedButtonId = tappedConfig.id
                selectedElementType = SelectedElementType.JOYSTICK
                refreshButtonSelectionVisuals()
                updateToolbarSelectionUi()
                if (wasAlreadySelected || configPanelView != null) {
                    openJoystickConfigPanel(tappedConfig)
                }
            }
            onEditDragMove = { joyId, dx, dy ->
                val attached = attachedJoysticks[joyId]
                if (attached != null) {
                    val maxX = (screenWidth - attached.lp.width).coerceAtLeast(0)
                    val maxY = (screenHeight - attached.lp.height).coerceAtLeast(0)
                    attached.lp.x = (attached.lp.x + dx.toInt()).coerceIn(0, maxX)
                    attached.lp.y = (attached.lp.y + dy.toInt()).coerceIn(0, maxY)
                    try {
                        attached.wm.updateViewLayout(attached.view, attached.lp)
                        recordHideHelper.protectUpdatedWindow(attached.view)
                    } catch (_: Throwable) {}
                    publishInteractionRects()
                }
            }
            onEditDragEnd = { joyId ->
                val attached = attachedJoysticks[joyId]
                if (attached != null) {
                    val maxX = (screenWidth - attached.lp.width).coerceAtLeast(1)
                    val maxY = (screenHeight - attached.lp.height).coerceAtLeast(1)
                    val newXRatio = (attached.lp.x.toFloat() / maxX.toFloat()).coerceIn(0f, 1f)
                    val newYRatio = (attached.lp.y.toFloat() / maxY.toFloat()).coerceIn(0f, 1f)
                    selectedButtonId = joyId
                    selectedElementType = SelectedElementType.JOYSTICK
                    ControllerConfigStore.moveJoystick(context, joyId, newXRatio, newYRatio)
                    updateToolbarSelectionUi()
                    publishInteractionRects()
                }
            }
        }
    }

    private fun refreshButtonSelectionVisuals() {
        val scalePercent = ControllerConfigStore.buttonScalePercent.value
        for ((id, attached) in attachedButtons) {
            attached.view.updateConfig(
                attached.view.config,
                isEditMode,
                isEditMode && selectedElementType == SelectedElementType.BUTTON && id == selectedButtonId,
                scalePercent,
                isHidden
            )
        }
        for ((id, attached) in attachedJoysticks) {
            attached.view.updateConfig(
                attached.view.config,
                isEditMode,
                isEditMode && selectedElementType == SelectedElementType.JOYSTICK && id == selectedButtonId
            )
        }
    }

    private fun attachToolbarIfNeeded() {
        if (toolbarView != null) {
            toolbarLayoutLabelUpdater?.invoke(ControllerConfigStore.activeLayoutDisplayName.value)
            updateToolbarSelectionUi()
            publishInteractionRects()
            return
        }
        val (targetWm, layoutFlag) = resolveTarget()
        val wm = targetWm ?: return

        val toolbarHandle = ControllerEditorPanelView.createToolbarView(
            baseContext = context,
            initialLayoutLabel = ControllerConfigStore.activeLayoutDisplayName.value,
            onAddClicked = {
                openAddElementChooser()
            },
            onConfigClicked = {
                val id = selectedButtonId ?: return@createToolbarView
                if (selectedElementType == SelectedElementType.JOYSTICK) {
                    val joy = ControllerConfigStore.ensureJoysticksLoaded(context)
                        .firstOrNull { it.id == id } ?: return@createToolbarView
                    openJoystickConfigPanel(joy)
                } else {
                    val btn = ControllerConfigStore.ensureLoaded(context)
                        .firstOrNull { it.id == id } ?: return@createToolbarView
                    openConfigPanel(btn)
                }
            },
            onDeleteClicked = {
                val id = selectedButtonId ?: return@createToolbarView
                val type = selectedElementType
                if (type == SelectedElementType.JOYSTICK) {
                    closeConfigPanel()
                    selectedButtonId = null
                    selectedElementType = null
                    dispatcher.releaseJoystick(id)
                    ControllerConfigStore.removeJoystick(context, id)
                } else {
                    if (!ControllerConfigStore.removeButton(context, id)) {
                        return@createToolbarView
                    }
                    closeConfigPanel()
                    selectedButtonId = null
                    selectedElementType = null
                }
                updateToolbarSelectionUi()
            },
            onScaleClicked = {
                openGlobalScalePanel()
            },
            onDoneClicked = {
                ControllerService.exitEditMode(context)
            },
            onDragToolbar = { dx, dy ->
                val lp = toolbarLp ?: return@createToolbarView
                val tv = toolbarView ?: return@createToolbarView
                val maxX = (screenWidth - tv.width.coerceAtLeast(dpToPx(240))).coerceAtLeast(0)
                val maxY = (screenHeight - tv.height.coerceAtLeast(dpToPx(52))).coerceAtLeast(0)
                lp.x = (lp.x + dx.toInt()).coerceIn(0, maxX)
                lp.y = (lp.y + dy.toInt()).coerceIn(0, maxY)
                try {
                    toolbarWm?.updateViewLayout(tv, lp)
                    recordHideHelper.protectUpdatedWindow(tv)
                } catch (_: Throwable) {}
                publishInteractionRects()
            }
        )
        val view = toolbarHandle.view
        val selectionUpdater = toolbarHandle.updateSelection

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutFlag,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = ((screenWidth - dpToPx(300)) / 2).coerceAtLeast(dpToPx(8))
            y = dpToPx(24)
        }

        try {
            wm.addView(view, lp)
            toolbarView = view
            toolbarLp = lp
            toolbarWm = wm
            toolbarSelectionUpdater = selectionUpdater
            toolbarLayoutLabelUpdater = toolbarHandle.updateLayoutLabel
            updateToolbarSelectionUi()
            attachEditForwardLayoutWatcher(view)
            recordHideHelper.protectNewWindow(view)
            publishInteractionRects()
        } catch (t: Throwable) {
            Logger.log("Controller", "Gagal memasang toolbar edit: ${t.message}")
        }
    }

    private fun openAddElementChooser() {
        closeAddChooser()
        closeConfigPanel()
        val (targetWm, layoutFlag) = resolveTarget()
        val wm = targetWm ?: return

        val chooser = ControllerEditorPanelView.createAddElementChooserPanel(
            baseContext = context,
            onAddButton = {
                closeAddChooser()
                val newConfig = ControllerButtonConfig(
                    id = UUID.randomUUID().toString(),
                    label = "W",
                    xRatio = 0.5f,
                    yRatio = 0.5f,
                    sizeDp = ControllerButtonConfig.DEFAULT_SIZE_DP,
                    alphaPercent = ControllerButtonConfig.DEFAULT_ALPHA_PERCENT,
                    actionType = ControllerActionType.KEYBOARD,
                    keyCode = KeyEvent.KEYCODE_W
                )
                selectedButtonId = newConfig.id
                selectedElementType = SelectedElementType.BUTTON
                ControllerConfigStore.addButton(context, newConfig)
                openConfigPanel(newConfig)
            },
            onAddJoystick = {
                closeAddChooser()
                val newJoystick = ControllerJoystickConfig(
                    id = UUID.randomUUID().toString()
                )
                selectedButtonId = newJoystick.id
                selectedElementType = SelectedElementType.JOYSTICK
                ControllerConfigStore.addJoystick(context, newJoystick)
                openJoystickConfigPanel(newJoystick)
            },
            onCancel = {
                closeAddChooser()
            }
        )

        val panelWidth = dpToPx(270).coerceAtMost((screenWidth * 0.85f).toInt())
        val lp = WindowManager.LayoutParams(
            panelWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutFlag,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }

        try {
            wm.addView(chooser, lp)
            addChooserView = chooser
            addChooserWm = wm
            attachEditForwardLayoutWatcher(chooser)
            recordHideHelper.protectNewWindow(chooser)
            publishInteractionRects()
        } catch (t: Throwable) {
            Logger.log("Controller", "Gagal membuka pemilih elemen controller: ${t.message}")
        }
    }

    private fun closeAddChooser() {
        val view = addChooserView ?: return
        val wm = addChooserWm
        addChooserView = null
        addChooserWm = null
        try {
            wm?.removeView(view)
        } catch (_: Throwable) {}
        publishInteractionRects()
    }

    private fun clampToolbarPosition() {
        val lp = toolbarLp ?: return
        val tv = toolbarView ?: return
        val wm = toolbarWm ?: return
        val maxX = (screenWidth - dpToPx(240)).coerceAtLeast(0)
        val maxY = (screenHeight - dpToPx(60)).coerceAtLeast(0)
        lp.x = lp.x.coerceIn(0, maxX)
        lp.y = lp.y.coerceIn(0, maxY)
        try {
            wm.updateViewLayout(tv, lp)
            recordHideHelper.protectUpdatedWindow(tv)
        } catch (_: Throwable) {}
        publishInteractionRects()
    }

    private fun getVisibleWindowBoundsPx(wm: WindowManager): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val metrics = wm.currentWindowMetrics
                val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                )
                val bounds = metrics.bounds
                val w = (bounds.width() - insets.left - insets.right).coerceAtLeast(1)
                val h = (bounds.height() - insets.top - insets.bottom).coerceAtLeast(1)
                return Pair(w, h)
            } catch (_: Throwable) {}
        }
        val dm = context.resources.displayMetrics
        val w = dm.widthPixels.coerceAtLeast(1)
        val h = dm.heightPixels.coerceAtLeast(1)
        return Pair(w, h)
    }

    private fun openConfigPanel(config: ControllerButtonConfig) {
        closeAddChooser()
        closeConfigPanel()
        val (targetWm, layoutFlag) = resolveTarget()
        val wm = targetWm ?: return

        val (visibleWidth, visibleHeight) = getVisibleWindowBoundsPx(wm)
        val panelWidth = dpToPx(340).coerceAtMost((visibleWidth * 0.94f).roundToInt().coerceAtLeast(180))
        val maxHeight = (visibleHeight * 0.85f).roundToInt().coerceAtLeast(120)

        val panel = ControllerEditorPanelView.createButtonConfigPanel(
            baseContext = context,
            initialConfig = config,
            maxHeightPx = maxHeight,
            isControllerHidden = isHidden,
            onConfigChanged = { updated ->
                ControllerConfigStore.updateButton(context, updated)
            },
            onDelete = { id ->
                if (ControllerConfigStore.removeButton(context, id)) {
                    closeConfigPanel()
                    selectedButtonId = null
                    selectedElementType = null
                    updateToolbarSelectionUi()
                }
            },
            onClose = {
                closeConfigPanel()
            }
        )

        @Suppress("DEPRECATION")
        val softInputResize = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE

        val lp = WindowManager.LayoutParams(
            panelWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutFlag,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            height = WindowManager.LayoutParams.WRAP_CONTENT
            softInputMode = softInputResize
        }

        try {
            wm.addView(panel, lp)
            configPanelView = panel
            configPanelWm = wm
            attachEditForwardLayoutWatcher(panel)
            recordHideHelper.protectNewWindow(panel)
            publishInteractionRects()
        } catch (t: Throwable) {
            Logger.log("Controller", "Gagal membuka panel atur tombol: ${t.message}")
        }
    }

    private fun openGlobalScalePanel() {
        closeAddChooser()
        closeConfigPanel()
        val (targetWm, layoutFlag) = resolveTarget()
        val wm = targetWm ?: return

        val panel = ControllerEditorPanelView.createGlobalScalePanel(
            baseContext = context,
            initialScalePercent = ControllerConfigStore.buttonScalePercent.value,
            onScaleChanged = { newScale ->
                ControllerConfigStore.setButtonScalePercent(context, newScale)
            },
            onClose = {
                closeConfigPanel()
            }
        )

        val panelWidth = dpToPx(310).coerceAtMost((screenWidth * 0.9f).toInt())
        val lp = WindowManager.LayoutParams(
            panelWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutFlag,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            height = WindowManager.LayoutParams.WRAP_CONTENT
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        }

        try {
            wm.addView(panel, lp)
            configPanelView = panel
            configPanelWm = wm
            attachEditForwardLayoutWatcher(panel)
            recordHideHelper.protectNewWindow(panel)
            publishInteractionRects()
        } catch (t: Throwable) {
            Logger.log("Controller", "Gagal membuka panel skala tombol: ${t.message}")
        }
    }

    private fun openJoystickConfigPanel(config: ControllerJoystickConfig) {
        closeAddChooser()
        closeConfigPanel()
        val (targetWm, layoutFlag) = resolveTarget()
        val wm = targetWm ?: return

        val panel = ControllerEditorPanelView.createJoystickConfigPanel(
            baseContext = context,
            initialConfig = config,
            onConfigChanged = { updated ->
                ControllerConfigStore.updateJoystick(context, updated)
            },
            onDelete = { id ->
                closeConfigPanel()
                selectedButtonId = null
                selectedElementType = null
                dispatcher.releaseJoystick(id)
                ControllerConfigStore.removeJoystick(context, id)
            },
            onClose = {
                closeConfigPanel()
            }
        )

        val panelWidth = dpToPx(320).coerceAtMost((screenWidth * 0.92f).toInt())
        val maxHeight = (screenHeight * 0.78f).toInt().coerceAtLeast(dpToPx(260))

        // Tanpa FLAG_NOT_FOCUSABLE agar kolom angka custom bisa fokus & membuka keyboard angka
        val lp = WindowManager.LayoutParams(
            panelWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutFlag,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            height = WindowManager.LayoutParams.WRAP_CONTENT
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        }

        panel.measure(
            View.MeasureSpec.makeMeasureSpec(panelWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST)
        )
        if (panel.measuredHeight > maxHeight) {
            lp.height = maxHeight
        }

        try {
            wm.addView(panel, lp)
            configPanelView = panel
            configPanelWm = wm
            attachEditForwardLayoutWatcher(panel)
            recordHideHelper.protectNewWindow(panel)
            publishInteractionRects()
        } catch (t: Throwable) {
            Logger.log("Controller", "Gagal membuka panel atur joystick: ${t.message}")
        }
    }

    private fun closeConfigPanel() {
        val view = configPanelView ?: return
        val wm = configPanelWm
        configPanelView = null
        configPanelWm = null
        try {
            val imm = context.getSystemService(InputMethodManager::class.java)
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
        } catch (_: Throwable) {}
        try {
            wm?.removeView(view)
        } catch (_: Throwable) {}
        publishInteractionRects()
    }

    private fun removeToolbar() {
        val view = toolbarView ?: return
        val wm = toolbarWm
        toolbarView = null
        toolbarLp = null
        toolbarWm = null
        toolbarSelectionUpdater = null
        toolbarLayoutLabelUpdater = null
        try {
            wm?.removeView(view)
        } catch (_: Throwable) {}
        publishInteractionRects()
    }

    private fun removeAllButtonViews() {
        for ((_, attached) in attachedButtons) {
            try {
                attached.wm.removeView(attached.view)
            } catch (_: Throwable) {}
        }
        attachedButtons.clear()
    }

    private fun removeAllJoystickViews() {
        for ((id, attached) in attachedJoysticks) {
            attached.view.resetState()
            dispatcher.releaseJoystick(id)
            try {
                attached.wm.removeView(attached.view)
            } catch (_: Throwable) {}
        }
        attachedJoysticks.clear()
    }
}
