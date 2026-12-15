package com.sanny.pointertest

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import com.google.android.material.card.MaterialCardView

/**
 * Membangun panel toolbar Mode Edit dan panel pengaturan tombol di atas overlay
 * sehingga pengguna bisa menambah, menghapus, mengubah fungsi, ukuran, dan transparansi
 * langsung di atas layar game.
 */
object ControllerEditorPanelView {

    data class ToolbarHandle(
        val view: View,
        val updateSelection: (Boolean, Boolean) -> Unit,
        val updateLayoutLabel: (String) -> Unit
    )

    @SuppressLint("ClickableViewAccessibility")
    fun createToolbarView(
        baseContext: Context,
        initialLayoutLabel: String,
        onAddClicked: () -> Unit,
        onConfigClicked: () -> Unit,
        onDeleteClicked: () -> Unit,
        onScaleClicked: () -> Unit,
        onDoneClicked: () -> Unit,
        onDragToolbar: (Float, Float) -> Unit
    ): ToolbarHandle {
        val ctx = ContextThemeWrapper(baseContext, R.style.Theme_PointerTest)
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val card = MaterialCardView(ctx).apply {
            radius = dp(22).toFloat()
            cardElevation = dp(6).toFloat()
            setCardBackgroundColor(Color.parseColor("#EE1C1C1E"))
            strokeWidth = dp(1)
            strokeColor = Color.parseColor("#55FFFFFF")
        }

        val hScroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
        }

        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }

        val dragHandle = TextView(ctx).apply {
            text = "⋮⋮"
            setTextColor(Color.parseColor("#AAFFFFFF"))
            textSize = 16f
            setPadding(dp(4), dp(8), dp(6), dp(8))
        }
        var lastX = 0f
        var lastY = 0f
        dragHandle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.rawX
                    lastY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - lastX
                    val dy = event.rawY - lastY
                    lastX = event.rawX
                    lastY = event.rawY
                    onDragToolbar(dx, dy)
                    true
                }
                else -> true
            }
        }
        row.addView(dragHandle)

        val tvLayoutBadge = TextView(ctx).apply {
            text = initialLayoutLabel
            textSize = 11f
            setTextColor(Color.parseColor("#DCEBFF"))
            maxLines = 1
            maxWidth = dp(110)
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#2A3E91FF"))
                setStroke(dp(1), Color.parseColor("#663E91FF"))
            }
        }
        row.addView(
            tvLayoutBadge,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(4)
            }
        )

        fun makeActionBtn(label: String, bgHex: String, onClick: () -> Unit): Button {
            return Button(ctx).apply {
                text = label
                textSize = 12f
                isAllCaps = false
                setTextColor(Color.WHITE)
                minWidth = 0
                minimumWidth = 0
                minHeight = dp(38)
                minimumHeight = dp(38)
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(Color.parseColor(bgHex))
                }
                setOnClickListener { onClick() }
            }
        }

        val btnAdd = makeActionBtn("+ Tambah", "#3E91FF", onAddClicked)
        val btnConfig = makeActionBtn("Atur", "#2C2C2E", onConfigClicked)
        val btnDelete = makeActionBtn("Hapus", "#B91C1C", onDeleteClicked)
        val btnScale = makeActionBtn("Skala", "#0F766E", onScaleClicked)
        val btnDone = makeActionBtn("Selesai", "#15803D", onDoneClicked)

        val btnMargin = dp(3)
        for (b in listOf(btnAdd, btnConfig, btnDelete, btnScale, btnDone)) {
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = btnMargin
                marginEnd = btnMargin
            }
            row.addView(b, lp)
        }

        hScroll.addView(row)
        card.addView(hScroll)

        val updateSelectionState: (Boolean, Boolean) -> Unit = { hasSelection, canDelete ->
            btnConfig.isEnabled = hasSelection
            btnConfig.alpha = if (hasSelection) 1f else 0.45f
            val deleteEnabled = hasSelection && canDelete
            btnDelete.isEnabled = deleteEnabled
            btnDelete.alpha = if (deleteEnabled) 1f else 0.40f
        }
        updateSelectionState(false, false)

        val updateLayoutLabel: (String) -> Unit = { newLabel ->
            tvLayoutBadge.text = newLabel
        }

        return ToolbarHandle(card, updateSelectionState, updateLayoutLabel)
    }

    private class BoundedDialogLayout(
        context: Context,
        private val maxHeightPx: Int
    ) : LinearLayout(context) {
        init {
            orientation = VERTICAL
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val hMode = MeasureSpec.getMode(heightMeasureSpec)
            val hSize = MeasureSpec.getSize(heightMeasureSpec)
            val capHeight = when (hMode) {
                MeasureSpec.UNSPECIFIED -> maxHeightPx
                else -> minOf(maxHeightPx, hSize)
            }.coerceAtLeast(1)

            val wMode = MeasureSpec.getMode(widthMeasureSpec)
            val wSize = MeasureSpec.getSize(widthMeasureSpec)
            val innerW = (wSize - paddingLeft - paddingRight).coerceAtLeast(0)
            val childWSpec = MeasureSpec.makeMeasureSpec(
                innerW,
                if (wMode == MeasureSpec.UNSPECIFIED) MeasureSpec.UNSPECIFIED else MeasureSpec.EXACTLY
            )

            var fixedHeight = paddingTop + paddingBottom
            var scrollChild: View? = null
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility == View.GONE) continue
                if (child is ScrollView) {
                    scrollChild = child
                } else {
                    measureChildWithMargins(
                        child,
                        widthMeasureSpec,
                        0,
                        MeasureSpec.makeMeasureSpec(capHeight, MeasureSpec.AT_MOST),
                        0
                    )
                    val lp = child.layoutParams as MarginLayoutParams
                    fixedHeight += child.measuredHeight + lp.topMargin + lp.bottomMargin
                }
            }

            var scrollHeight = 0
            if (scrollChild != null) {
                val availForScroll = (capHeight - fixedHeight).coerceAtLeast(0)
                val lp = scrollChild.layoutParams as MarginLayoutParams
                val scrollMaxH = (availForScroll - lp.topMargin - lp.bottomMargin).coerceAtLeast(0)
                scrollChild.measure(
                    childWSpec,
                    MeasureSpec.makeMeasureSpec(scrollMaxH, MeasureSpec.AT_MOST)
                )
                scrollHeight = scrollChild.measuredHeight + lp.topMargin + lp.bottomMargin
            }

            val desiredTotalH = (fixedHeight + scrollHeight).coerceAtMost(capHeight)
            val resolvedW = View.resolveSize(wSize, widthMeasureSpec)
            val resolvedH = View.resolveSize(desiredTotalH, heightMeasureSpec)
            setMeasuredDimension(resolvedW, resolvedH)
        }
    }

    fun createButtonConfigPanel(
        baseContext: Context,
        initialConfig: ControllerButtonConfig,
        onConfigChanged: (ControllerButtonConfig) -> Unit,
        onDelete: (String) -> Unit,
        onClose: () -> Unit,
        maxHeightPx: Int = Int.MAX_VALUE,
        isControllerHidden: Boolean = false
    ): View {
        val ctx = ContextThemeWrapper(baseContext, R.style.Theme_PointerTest)
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        var working = initialConfig
        var isBinding = true
        var isClosed = false
        var isSyncingQuickKey = false
        val finalizePendingEdits = ArrayList<() -> Unit>()

        fun hideKeyboard(v: View) {
            try {
                val imm = ctx.getSystemService(InputMethodManager::class.java)
                imm?.hideSoftInputFromWindow(v.windowToken, 0)
            } catch (_: Throwable) {}
        }

        val card = MaterialCardView(ctx).apply {
            radius = dp(22).toFloat()
            cardElevation = dp(8).toFloat()
            setCardBackgroundColor(Color.parseColor("#F51C1C1E"))
            strokeWidth = dp(1)
            strokeColor = Color.parseColor("#55FFFFFF")
        }

        val dialogShell = BoundedDialogLayout(ctx, maxHeightPx)

        // Header tetap di atas (tidak ikut tergulir)
        val headerContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(8))
        }
        val tvHeader = TextView(ctx).apply {
            text = "Atur Tombol: ${working.label}"
            setTextColor(Color.WHITE)
            textSize = 15f
            paint.isFakeBoldText = true
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        headerContainer.addView(tvHeader)
        dialogShell.addView(
            headerContainer,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        val topDivider = View(ctx).apply {
            setBackgroundColor(Color.parseColor("#2AFFFFFF"))
        }
        dialogShell.addView(
            topDivider,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1))
        )

        val scroll = ScrollView(ctx).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = true
            scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
        }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(12))
        }

        fun updateAndNotify(updated: ControllerButtonConfig) {
            if (isClosed) return
            val autoLabel = ControllerKeyCatalog.buildDefaultLabel(
                updated.actionType,
                updated.keyCode,
                updated.useCtrl,
                updated.useShift,
                updated.useAlt
            )
            working = updated.copy(label = autoLabel)
            tvHeader.text = "Atur Tombol: ${working.label}"
            onConfigChanged(working)
        }

        // Tipe aksi: Keyboard / Klik Kiri / Klik Kanan / Edit / Hide
        val tvTypeLabel = TextView(ctx).apply {
            text = "Fungsi Tombol"
            setTextColor(Color.parseColor("#B0B0B5"))
            textSize = 12f
            setPadding(0, dp(4), 0, dp(4))
        }
        root.addView(tvTypeLabel)

        val typeRow1 = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val typeRow2 = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val typeButtons = mutableMapOf<ControllerActionType, Button>()
        val keyboardSection = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }
        val tvTypeHelper = TextView(ctx).apply {
            setTextColor(Color.parseColor("#9CC2FF"))
            textSize = 11f
            setPadding(0, dp(6), 0, dp(2))
            visibility = View.GONE
        }
        val lockHideTypeWhileHidden =
            isControllerHidden && initialConfig.actionType == ControllerActionType.HIDE
        var deleteStateUpdater: (() -> Unit)? = null
        var behaviorStateUpdater: (() -> Unit)? = null

        fun refreshTypeHighlight() {
            for ((t, b) in typeButtons) {
                val active = (t == working.actionType)
                val locked = lockHideTypeWhileHidden && t != ControllerActionType.HIDE
                b.isEnabled = !locked
                b.alpha = if (locked) 0.45f else 1f
                b.background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(Color.parseColor(if (active) "#3E91FF" else "#2C2C2E"))
                }
            }
            keyboardSection.visibility =
                if (working.actionType == ControllerActionType.KEYBOARD) View.VISIBLE else View.GONE
            when (working.actionType) {
                ControllerActionType.EDIT -> {
                    tvTypeHelper.text = "Ketuk tombol ini saat bermain untuk langsung membuka mode Edit controller."
                    tvTypeHelper.visibility = View.VISIBLE
                }
                ControllerActionType.HIDE -> {
                    tvTypeHelper.text = if (lockHideTypeWhileHidden) {
                        "Controller sedang tersembunyi. Ketuk tombol Hide untuk menampilkan kembali; fungsi dan penghapusan dikunci sementara."
                    } else {
                        "Ketuk tombol ini untuk menyembunyikan tombol & joystick lain. Ketuk lagi untuk menampilkan kembali."
                    }
                    tvTypeHelper.visibility = View.VISIBLE
                }
                else -> {
                    tvTypeHelper.visibility = View.GONE
                }
            }
            deleteStateUpdater?.invoke()
            behaviorStateUpdater?.invoke()
        }

        val typesRow1 = listOf(
            ControllerActionType.KEYBOARD to "Keyboard",
            ControllerActionType.MOUSE_LEFT to "Klik Kiri",
            ControllerActionType.MOUSE_RIGHT to "Klik Kanan"
        )
        val typesRow2 = listOf(
            ControllerActionType.EDIT to "Edit",
            ControllerActionType.HIDE to "Hide"
        )

        fun buildTypeButton(type: ControllerActionType, title: String): Button {
            return Button(ctx).apply {
                text = title
                textSize = 12f
                isAllCaps = false
                setTextColor(Color.WHITE)
                minWidth = 0
                minimumWidth = 0
                minHeight = dp(38)
                minimumHeight = dp(38)
                setPadding(dp(6), dp(4), dp(6), dp(4))
                setOnClickListener {
                    if (!isBinding && working.actionType != type) {
                        if (lockHideTypeWhileHidden && type != ControllerActionType.HIDE) {
                            return@setOnClickListener
                        }
                        updateAndNotify(working.copy(actionType = type))
                        refreshTypeHighlight()
                    }
                }
            }
        }

        for ((index, pair) in typesRow1.withIndex()) {
            val (type, title) = pair
            val btn = buildTypeButton(type, title)
            typeButtons[type] = btn
            typeRow1.addView(
                btn,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (index < typesRow1.lastIndex) marginEnd = dp(4)
                }
            )
        }
        for ((index, pair) in typesRow2.withIndex()) {
            val (type, title) = pair
            val btn = buildTypeButton(type, title)
            typeButtons[type] = btn
            typeRow2.addView(
                btn,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (index < typesRow2.lastIndex) marginEnd = dp(4)
                }
            )
        }
        root.addView(typeRow1)
        root.addView(
            typeRow2,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
            }
        )
        root.addView(tvTypeHelper)

        // Bagian Keyboard (Modifier + Ketik Cepat + Grid Ringkas per Kelompok)
        val modLabel = TextView(ctx).apply {
            text = "Kombinasi Modifier (opsional)"
            setTextColor(Color.parseColor("#B0B0B5"))
            textSize = 12f
            setPadding(0, dp(10), 0, dp(2))
        }
        keyboardSection.addView(modLabel)

        val modRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val cbCtrl = CheckBox(ctx).apply {
            text = "Ctrl"
            setTextColor(Color.WHITE)
            textSize = 12f
            isChecked = working.useCtrl
            setOnCheckedChangeListener { _, checked ->
                if (!isBinding) updateAndNotify(working.copy(useCtrl = checked))
            }
        }
        val cbShift = CheckBox(ctx).apply {
            text = "Shift"
            setTextColor(Color.WHITE)
            textSize = 12f
            isChecked = working.useShift
            setOnCheckedChangeListener { _, checked ->
                if (!isBinding) updateAndNotify(working.copy(useShift = checked))
            }
        }
        val cbAlt = CheckBox(ctx).apply {
            text = "Alt"
            setTextColor(Color.WHITE)
            textSize = 12f
            isChecked = working.useAlt
            setOnCheckedChangeListener { _, checked ->
                if (!isBinding) updateAndNotify(working.copy(useAlt = checked))
            }
        }
        modRow.addView(cbCtrl)
        modRow.addView(cbShift)
        modRow.addView(cbAlt)
        keyboardSection.addView(modRow)

        // Kolom ketik cepat: ketik 1 huruf (A-Z) atau angka (0-9) untuk memilih tombol itu
        val quickRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val tvQuickLabel = TextView(ctx).apply {
            text = "Ketik tombol (A-Z / 0-9)"
            setTextColor(Color.parseColor("#B0B0B5"))
            textSize = 12f
        }
        quickRow.addView(
            tvQuickLabel,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        )

        val initialQuickChar = ControllerKeyCatalog.findByKeyCode(working.keyCode)
            ?.label
            ?.takeIf { it.length == 1 && (it[0] in 'A'..'Z' || it[0] in '0'..'9') }
            ?: ""

        val etQuickKey = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_DONE
            hint = "mis. Z"
            setText(initialQuickChar)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#77FFFFFF"))
            textSize = 13f
            gravity = Gravity.CENTER
            isSingleLine = true
            maxLines = 1
            setSelectAllOnFocus(true)
            minWidth = dp(76)
            minHeight = dp(36)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Color.parseColor("#2C2C2E"))
                setStroke(dp(1), Color.parseColor("#44FFFFFF"))
            }
        }
        quickRow.addView(
            etQuickKey,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        keyboardSection.addView(quickRow)

        val keyChipButtons = LinkedHashMap<Int, Button>()

        fun syncQuickFieldToKey(keyCode: Int) {
            val def = ControllerKeyCatalog.findByKeyCode(keyCode)
            val quickText = def?.label
                ?.takeIf { it.length == 1 && (it[0] in 'A'..'Z' || it[0] in '0'..'9') }
                ?: ""
            if (etQuickKey.text?.toString() != quickText) {
                isSyncingQuickKey = true
                etQuickKey.setText(quickText)
                if (quickText.isNotEmpty()) {
                    etQuickKey.setSelection(quickText.length)
                }
                isSyncingQuickKey = false
            }
        }

        fun refreshKeyGridHighlight() {
            for ((code, btn) in keyChipButtons) {
                val active = (code == working.keyCode)
                btn.background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(Color.parseColor(if (active) "#3E91FF" else "#2C2C2E"))
                    if (active) {
                        setStroke(dp(1), Color.parseColor("#99FFFFFF"))
                    }
                }
            }
        }

        fun selectKeyboardKey(keyCode: Int, updateQuickField: Boolean) {
            if (!isBinding && working.keyCode != keyCode) {
                updateAndNotify(working.copy(keyCode = keyCode))
            }
            refreshKeyGridHighlight()
            if (updateQuickField) {
                syncQuickFieldToKey(keyCode)
            }
        }

        var lastTypedStart = -1
        var lastTypedCount = 0
        etQuickKey.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                lastTypedStart = start
                lastTypedCount = count
            }

            override fun afterTextChanged(s: Editable?) {
                if (isSyncingQuickKey || isBinding) return
                val raw = s?.toString() ?: return
                if (raw.isEmpty()) return

                var matched: ControllerKeyDef? = null
                if (lastTypedCount > 0 && lastTypedStart >= 0 && lastTypedStart + lastTypedCount <= raw.length) {
                    val inserted = raw.substring(lastTypedStart, lastTypedStart + lastTypedCount)
                    for (i in inserted.length - 1 downTo 0) {
                        val candidate = ControllerKeyCatalog.findByQuickChar(inserted[i])
                        if (candidate != null) {
                            matched = candidate
                            break
                        }
                    }
                }
                if (matched == null) {
                    for (i in raw.length - 1 downTo 0) {
                        val candidate = ControllerKeyCatalog.findByQuickChar(raw[i])
                        if (candidate != null) {
                            matched = candidate
                            break
                        }
                    }
                }

                if (matched != null) {
                    selectKeyboardKey(matched.androidKeyCode, updateQuickField = false)
                    val normalized = matched.label
                    if (raw != normalized) {
                        isSyncingQuickKey = true
                        etQuickKey.setText(normalized)
                        etQuickKey.setSelection(normalized.length)
                        isSyncingQuickKey = false
                    }
                } else {
                    isSyncingQuickKey = true
                    etQuickKey.setText("")
                    isSyncingQuickKey = false
                }
            }
        })
        etQuickKey.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                v.clearFocus()
                hideKeyboard(v)
                true
            } else {
                false
            }
        }

        fun addKeyGroupGrid(
            title: String,
            items: List<Pair<ControllerKeyDef, String>>,
            columns: Int
        ) {
            val tvGroup = TextView(ctx).apply {
                text = title
                setTextColor(Color.parseColor("#B0B0B5"))
                textSize = 11f
                paint.isFakeBoldText = true
                setPadding(0, dp(6), 0, dp(3))
            }
            keyboardSection.addView(tvGroup)

            val gap = dp(3)
            var index = 0
            while (index < items.size) {
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                for (col in 0 until columns) {
                    if (index < items.size) {
                        val (def, displayLabel) = items[index]
                        index++
                        val chip = Button(ctx).apply {
                            text = displayLabel
                            textSize = if (displayLabel.length > 5) 10f else 11f
                            isAllCaps = false
                            setTextColor(Color.WHITE)
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            minWidth = 0
                            minimumWidth = 0
                            minHeight = dp(33)
                            minimumHeight = dp(33)
                            setPadding(dp(2), dp(2), dp(2), dp(2))
                            setOnClickListener {
                                hideKeyboard(etQuickKey)
                                etQuickKey.clearFocus()
                                selectKeyboardKey(def.androidKeyCode, updateQuickField = true)
                            }
                        }
                        keyChipButtons[def.androidKeyCode] = chip
                        row.addView(
                            chip,
                            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                if (col < columns - 1) marginEnd = gap
                            }
                        )
                    } else {
                        val spacer = View(ctx)
                        row.addView(
                            spacer,
                            LinearLayout.LayoutParams(0, dp(33), 1f).apply {
                                if (col < columns - 1) marginEnd = gap
                            }
                        )
                    }
                }
                keyboardSection.addView(
                    row,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = gap
                    }
                )
            }
        }

        addKeyGroupGrid(
            title = "Huruf (A-Z)",
            items = ControllerKeyCatalog.letterKeys.map { it to it.label },
            columns = 6
        )
        addKeyGroupGrid(
            title = "Angka (0-9)",
            items = ControllerKeyCatalog.digitKeys.map { it to it.label },
            columns = 5
        )
        addKeyGroupGrid(
            title = "F1-F12",
            items = ControllerKeyCatalog.functionKeys.map { it to it.label },
            columns = 4
        )
        addKeyGroupGrid(
            title = "Panah",
            items = ControllerKeyCatalog.arrowKeys.map { def ->
                val chipText = when (def.androidKeyCode) {
                    android.view.KeyEvent.KEYCODE_DPAD_LEFT -> "← Kiri"
                    android.view.KeyEvent.KEYCODE_DPAD_UP -> "↑ Atas"
                    android.view.KeyEvent.KEYCODE_DPAD_DOWN -> "↓ Bawah"
                    android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> "→ Kanan"
                    else -> def.label
                }
                def to chipText
            },
            columns = 4
        )
        addKeyGroupGrid(
            title = "Khusus",
            items = ControllerKeyCatalog.specialKeys.map { it to it.label },
            columns = 4
        )

        val modOnlyDef = ControllerKeyCatalog.modifierOnlyKey
        val btnModOnly = Button(ctx).apply {
            text = modOnlyDef.label
            textSize = 11f
            isAllCaps = false
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(33)
            minimumHeight = dp(33)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            setOnClickListener {
                hideKeyboard(etQuickKey)
                etQuickKey.clearFocus()
                selectKeyboardKey(modOnlyDef.androidKeyCode, updateQuickField = true)
            }
        }
        keyChipButtons[modOnlyDef.androidKeyCode] = btnModOnly
        keyboardSection.addView(
            btnModOnly,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2)
            }
        )

        root.addView(keyboardSection)
        refreshTypeHighlight()
        refreshKeyGridHighlight()

        // Ukuran Tombol: kolom angka custom (40-400 dp) + slider cepat (40-120 dp)
        val sizeHeaderRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(2))
        }
        val tvSize = TextView(ctx).apply {
            text = "Ukuran (${ControllerButtonConfig.MIN_SIZE_DP}–${ControllerButtonConfig.MAX_SIZE_DP} dp)"
            setTextColor(Color.WHITE)
            textSize = 12f
        }
        sizeHeaderRow.addView(
            tvSize,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )

        var isSyncingSize = false
        lateinit var seekSize: SeekBar
        val etSizeNumber = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            imeOptions = EditorInfo.IME_ACTION_DONE
            setText(working.sizeDp.toString())
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#88FFFFFF"))
            textSize = 13f
            gravity = Gravity.CENTER
            setSelectAllOnFocus(true)
            minWidth = dp(68)
            minHeight = dp(36)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Color.parseColor("#2C2C2E"))
                setStroke(dp(1), Color.parseColor("#44FFFFFF"))
            }
        }

        fun applySizeDp(newSize: Int, updateFieldText: Boolean) {
            if (isClosed) return
            val clamped = newSize.coerceIn(
                ControllerButtonConfig.MIN_SIZE_DP,
                ControllerButtonConfig.MAX_SIZE_DP
            )
            isSyncingSize = true
            if (updateFieldText && etSizeNumber.text?.toString() != clamped.toString()) {
                etSizeNumber.setText(clamped.toString())
                etSizeNumber.setSelection(etSizeNumber.text.length)
            }
            seekSize.progress = (clamped - ControllerButtonConfig.MIN_SIZE_DP).coerceIn(0, seekSize.max)
            isSyncingSize = false
            if (!isBinding && working.sizeDp != clamped) {
                working = working.copy(sizeDp = clamped)
                onConfigChanged(working)
            }
        }

        fun commitSizeFieldValue() {
            val parsed = etSizeNumber.text?.toString()?.trim()?.toIntOrNull()
            val clamped = (parsed ?: working.sizeDp).coerceIn(
                ControllerButtonConfig.MIN_SIZE_DP,
                ControllerButtonConfig.MAX_SIZE_DP
            )
            applySizeDp(clamped, updateFieldText = true)
        }
        finalizePendingEdits.add(::commitSizeFieldValue)

        etSizeNumber.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                commitSizeFieldValue()
                v.clearFocus()
                hideKeyboard(v)
                true
            } else {
                false
            }
        }
        etSizeNumber.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                commitSizeFieldValue()
            }
        }
        etSizeNumber.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (isSyncingSize || isBinding) return
                val parsed = s?.toString()?.trim()?.toIntOrNull() ?: return
                if (parsed in ControllerButtonConfig.MIN_SIZE_DP..ControllerButtonConfig.MAX_SIZE_DP) {
                    applySizeDp(parsed, updateFieldText = false)
                }
            }
        })

        sizeHeaderRow.addView(
            etSizeNumber,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(4)
            }
        )
        sizeHeaderRow.addView(
            TextView(ctx).apply {
                text = "dp"
                setTextColor(Color.parseColor("#B0B0B5"))
                textSize = 12f
            }
        )
        root.addView(sizeHeaderRow)

        seekSize = SeekBar(ctx).apply {
            max = ControllerButtonConfig.SLIDER_MAX_SIZE_DP - ControllerButtonConfig.MIN_SIZE_DP
            progress = (working.sizeDp - ControllerButtonConfig.MIN_SIZE_DP).coerceIn(0, max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, prog: Int, fromUser: Boolean) {
                    if (!fromUser || isSyncingSize || isBinding) return
                    val newSize = ControllerButtonConfig.MIN_SIZE_DP + prog
                    applySizeDp(newSize, updateFieldText = true)
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        root.addView(seekSize)

        // Slider Transparansi
        val tvAlpha = TextView(ctx).apply {
            text = "Transparansi (Opasitas): ${working.alphaPercent}%"
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding(0, dp(8), 0, dp(2))
        }
        root.addView(tvAlpha)

        val seekAlpha = SeekBar(ctx).apply {
            max = ControllerButtonConfig.MAX_ALPHA_PERCENT - ControllerButtonConfig.MIN_ALPHA_PERCENT
            progress = (working.alphaPercent - ControllerButtonConfig.MIN_ALPHA_PERCENT).coerceIn(0, max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, prog: Int, fromUser: Boolean) {
                    if (!fromUser || isBinding) return
                    val newAlpha = ControllerButtonConfig.MIN_ALPHA_PERCENT + prog
                    tvAlpha.text = "Transparansi (Opasitas): $newAlpha%"
                    working = working.copy(alphaPercent = newAlpha)
                    onConfigChanged(working)
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        root.addView(seekAlpha)

        // Perilaku tombol: Tombol & Tuas (lever) tepat di bawah ukuran dan transparansi
        val behaviorSection = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        behaviorSection.addView(
            View(ctx).apply {
                setBackgroundColor(Color.parseColor("#2AFFFFFF"))
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1)).apply {
                bottomMargin = dp(8)
            }
        )
        behaviorSection.addView(
            TextView(ctx).apply {
                text = "Perilaku tombol"
                setTextColor(Color.parseColor("#B0B0B5"))
                textSize = 12f
                paint.isFakeBoldText = true
                setPadding(0, 0, 0, dp(4))
            }
        )

        var isSyncingBehavior = false
        val cbBehaviorButton = CheckBox(ctx).apply {
            text = "Tombol"
            setTextColor(Color.WHITE)
            textSize = 13f
            isChecked = working.allowButtonMode || !working.allowLeverMode
        }
        val tvBehaviorButtonDesc = TextView(ctx).apply {
            text = "Tekan dan lepas (aktif selama jari menempel), seperti sekarang."
            setTextColor(Color.parseColor("#B0B0B5"))
            textSize = 11f
            setPadding(dp(32), 0, 0, dp(4))
        }
        val cbBehaviorLever = CheckBox(ctx).apply {
            text = "Tuas (lever)"
            setTextColor(Color.WHITE)
            textSize = 13f
            isChecked = working.allowLeverMode
        }
        val tvBehaviorLeverDesc = TextView(ctx).apply {
            text = "Ketuk lalu angkat jari, perintah tetap dikirim (tertahan). Ketuk lagi untuk mematikan."
            setTextColor(Color.parseColor("#B0B0B5"))
            textSize = 11f
            setPadding(dp(32), 0, 0, dp(4))
        }
        val tvBehaviorMinWarning = TextView(ctx).apply {
            text = "Minimal satu pilihan (Tombol atau Tuas) harus tercentang."
            setTextColor(Color.parseColor("#FBBF24"))
            textSize = 11f
            setPadding(0, dp(2), 0, dp(2))
            visibility = View.GONE
        }

        val doubleTapSection = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, dp(2))
        }
        val tvDoubleTapWait = TextView(ctx).apply {
            text = "Jeda ketuk dua kali cepat: ${working.leverDoubleTapMs} ms"
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding(0, 0, 0, dp(2))
        }
        val seekDoubleTapWait = SeekBar(ctx).apply {
            val minMs = ControllerButtonConfig.MIN_LEVER_DOUBLE_TAP_MS
            val maxMs = ControllerButtonConfig.MAX_LEVER_DOUBLE_TAP_MS
            max = (maxMs - minMs) / 10
            progress = ((working.leverDoubleTapMs - minMs) / 10).coerceIn(0, max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, prog: Int, fromUser: Boolean) {
                    if (!fromUser || isBinding || isSyncingBehavior) return
                    val newMs = (minMs + prog * 10).coerceIn(minMs, maxMs)
                    tvDoubleTapWait.text = "Jeda ketuk dua kali cepat: $newMs ms"
                    working = working.copy(leverDoubleTapMs = newMs)
                    onConfigChanged(working)
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        val tvDoubleTapHint = TextView(ctx).apply {
            text = "150–500 ms. Ketukan biasa = tombol; ketuk 2x cepat = tuas menyala; ketukan berikutnya mematikan tuas."
            setTextColor(Color.parseColor("#9CC2FF"))
            textSize = 11f
            setPadding(0, dp(2), 0, 0)
        }
        doubleTapSection.addView(tvDoubleTapWait)
        doubleTapSection.addView(seekDoubleTapWait)
        doubleTapSection.addView(tvDoubleTapHint)

        val tvBehaviorSummary = TextView(ctx).apply {
            setTextColor(Color.parseColor("#9CC2FF"))
            textSize = 11f
            setPadding(0, dp(4), 0, 0)
        }

        fun refreshBehaviorUi() {
            val supported = working.supportsLeverBehavior()
            behaviorSection.visibility = if (supported) View.VISIBLE else View.GONE
            if (!supported) return

            val btnChecked = cbBehaviorButton.isChecked
            val leverChecked = cbBehaviorLever.isChecked
            val bothChecked = btnChecked && leverChecked
            doubleTapSection.visibility = if (bothChecked) View.VISIBLE else View.GONE
            tvBehaviorSummary.visibility = if (bothChecked) View.GONE else View.VISIBLE
            tvBehaviorSummary.text = when {
                !btnChecked && leverChecked ->
                    "Hanya Tuas: setiap ketukan membalik status nyala/mati."
                else ->
                    "Hanya Tombol: aktif selama jari menempel."
            }
        }

        cbBehaviorButton.setOnCheckedChangeListener { _, checked ->
            if (isBinding || isSyncingBehavior) return@setOnCheckedChangeListener
            if (!checked && !cbBehaviorLever.isChecked) {
                isSyncingBehavior = true
                cbBehaviorButton.isChecked = true
                isSyncingBehavior = false
                tvBehaviorMinWarning.visibility = View.VISIBLE
                return@setOnCheckedChangeListener
            }
            tvBehaviorMinWarning.visibility = View.GONE
            working = working.copy(
                allowButtonMode = checked,
                allowLeverMode = cbBehaviorLever.isChecked
            )
            onConfigChanged(working)
            refreshBehaviorUi()
        }

        cbBehaviorLever.setOnCheckedChangeListener { _, checked ->
            if (isBinding || isSyncingBehavior) return@setOnCheckedChangeListener
            if (!checked && !cbBehaviorButton.isChecked) {
                isSyncingBehavior = true
                cbBehaviorLever.isChecked = true
                isSyncingBehavior = false
                tvBehaviorMinWarning.visibility = View.VISIBLE
                return@setOnCheckedChangeListener
            }
            tvBehaviorMinWarning.visibility = View.GONE
            working = working.copy(
                allowButtonMode = cbBehaviorButton.isChecked,
                allowLeverMode = checked
            )
            onConfigChanged(working)
            refreshBehaviorUi()
        }

        behaviorSection.addView(cbBehaviorButton)
        behaviorSection.addView(tvBehaviorButtonDesc)
        behaviorSection.addView(cbBehaviorLever)
        behaviorSection.addView(tvBehaviorLeverDesc)
        behaviorSection.addView(tvBehaviorMinWarning)
        behaviorSection.addView(doubleTapSection)
        behaviorSection.addView(tvBehaviorSummary)
        behaviorStateUpdater = ::refreshBehaviorUi
        refreshBehaviorUi()
        root.addView(behaviorSection)

        // Hapus Tombol di dalam area gulir (Batal & Selesai tetap di footer bawah)
        val tvDeleteLockedNote = TextView(ctx).apply {
            text = "Tombol Hide tidak dapat dihapus saat controller tersembunyi."
            setTextColor(Color.parseColor("#FCA5A5"))
            textSize = 11f
            setPadding(0, dp(6), 0, 0)
            visibility = View.GONE
        }
        val btnDelete = Button(ctx).apply {
            text = "Hapus Tombol"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            minHeight = dp(38)
            minimumHeight = dp(38)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#B91C1C"))
            }
            setOnClickListener {
                if (isControllerHidden && working.actionType == ControllerActionType.HIDE) {
                    return@setOnClickListener
                }
                isClosed = true
                hideKeyboard(this)
                onDelete(working.id)
            }
        }
        deleteStateUpdater = {
            val deleteBlocked = isControllerHidden && working.actionType == ControllerActionType.HIDE
            btnDelete.isEnabled = !deleteBlocked
            btnDelete.alpha = if (deleteBlocked) 0.40f else 1f
            tvDeleteLockedNote.visibility = if (deleteBlocked) View.VISIBLE else View.GONE
        }
        deleteStateUpdater.invoke()
        root.addView(
            btnDelete,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            }
        )
        root.addView(tvDeleteLockedNote)

        scroll.addView(root)
        dialogShell.addView(
            scroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        // Footer Tetap di Bawah (Batal & Selesai, tidak ikut tergulir)
        val bottomDivider = View(ctx).apply {
            setBackgroundColor(Color.parseColor("#2AFFFFFF"))
        }
        dialogShell.addView(
            bottomDivider,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1))
        )

        val footer = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(10), dp(16), dp(12))
        }
        val btnCancel = Button(ctx).apply {
            text = "Batal"
            textSize = 13f
            isAllCaps = false
            setTextColor(Color.WHITE)
            minHeight = dp(40)
            minimumHeight = dp(40)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#2C2C2E"))
            }
            setOnClickListener {
                isClosed = true
                onConfigChanged(initialConfig)
                hideKeyboard(this)
                onClose()
            }
        }
        val btnDone = Button(ctx).apply {
            text = "Selesai"
            textSize = 13f
            isAllCaps = false
            setTextColor(Color.WHITE)
            minHeight = dp(40)
            minimumHeight = dp(40)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#3E91FF"))
            }
            setOnClickListener {
                finalizePendingEdits.forEach { it() }
                isClosed = true
                onConfigChanged(working)
                hideKeyboard(this)
                onClose()
            }
        }
        footer.addView(
            btnCancel,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
        )
        footer.addView(
            btnDone,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(6) }
        )
        dialogShell.addView(
            footer,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        card.addView(dialogShell)
        isBinding = false
        return card
    }

    fun createGlobalScalePanel(
        baseContext: Context,
        initialScalePercent: Int,
        onScaleChanged: (Int) -> Unit,
        onClose: () -> Unit
    ): View {
        val ctx = ContextThemeWrapper(baseContext, R.style.Theme_PointerTest)
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val minScale = ControllerConfigStore.MIN_BUTTON_SCALE_PERCENT
        val maxScale = ControllerConfigStore.MAX_BUTTON_SCALE_PERCENT
        var workingScale = initialScalePercent.coerceIn(minScale, maxScale)
        var isBinding = true
        var isSyncing = false

        fun hideKeyboard(v: View) {
            try {
                val imm = ctx.getSystemService(InputMethodManager::class.java)
                imm?.hideSoftInputFromWindow(v.windowToken, 0)
            } catch (_: Throwable) {}
        }

        val card = MaterialCardView(ctx).apply {
            radius = dp(22).toFloat()
            cardElevation = dp(8).toFloat()
            setCardBackgroundColor(Color.parseColor("#F51C1C1E"))
            strokeWidth = dp(1)
            strokeColor = Color.parseColor("#55FFFFFF")
        }

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        val tvHeader = TextView(ctx).apply {
            text = "Skala Semua Tombol"
            setTextColor(Color.WHITE)
            textSize = 15f
            paint.isFakeBoldText = true
        }
        root.addView(tvHeader)

        val tvSubtitle = TextView(ctx).apply {
            text = "Mengubah ukuran seluruh tombol controller (50%–300%)"
            setTextColor(Color.parseColor("#B0B0B5"))
            textSize = 12f
            setPadding(0, dp(4), 0, dp(10))
        }
        root.addView(tvSubtitle)

        val headerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tvLabel = TextView(ctx).apply {
            text = "Skala"
            setTextColor(Color.WHITE)
            textSize = 13f
        }
        headerRow.addView(
            tvLabel,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )

        lateinit var seekScale: SeekBar
        val etScale = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            imeOptions = EditorInfo.IME_ACTION_DONE
            setText(workingScale.toString())
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#88FFFFFF"))
            textSize = 13f
            gravity = Gravity.CENTER
            setSelectAllOnFocus(true)
            minWidth = dp(68)
            minHeight = dp(38)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Color.parseColor("#2C2C2E"))
                setStroke(dp(1), Color.parseColor("#44FFFFFF"))
            }
        }

        fun applyScale(newScale: Int, updateField: Boolean) {
            val clamped = newScale.coerceIn(minScale, maxScale)
            workingScale = clamped
            isSyncing = true
            if (updateField && etScale.text?.toString() != clamped.toString()) {
                etScale.setText(clamped.toString())
                etScale.setSelection(etScale.text.length)
            }
            seekScale.progress = clamped - minScale
            isSyncing = false
            if (!isBinding) {
                onScaleChanged(clamped)
            }
        }

        fun commitField() {
            val parsed = etScale.text?.toString()?.trim()?.toIntOrNull()
            val clamped = (parsed ?: workingScale).coerceIn(minScale, maxScale)
            applyScale(clamped, updateField = true)
        }

        etScale.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                commitField()
                v.clearFocus()
                hideKeyboard(v)
                true
            } else {
                false
            }
        }
        etScale.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                commitField()
            }
        }
        etScale.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (isSyncing || isBinding) return
                val parsed = s?.toString()?.trim()?.toIntOrNull() ?: return
                if (parsed in minScale..maxScale) {
                    applyScale(parsed, updateField = false)
                }
            }
        })

        headerRow.addView(
            etScale,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(4)
            }
        )
        headerRow.addView(
            TextView(ctx).apply {
                text = "%"
                setTextColor(Color.parseColor("#B0B0B5"))
                textSize = 12f
            }
        )
        root.addView(headerRow)

        seekScale = SeekBar(ctx).apply {
            max = maxScale - minScale
            progress = (workingScale - minScale).coerceIn(0, max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, prog: Int, fromUser: Boolean) {
                    if (!fromUser || isSyncing || isBinding) return
                    applyScale(minScale + prog, updateField = true)
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        root.addView(
            seekScale,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
            }
        )

        val footer = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        val btnReset = Button(ctx).apply {
            text = "Reset 100%"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#2C2C2E"))
            }
            setOnClickListener {
                applyScale(ControllerConfigStore.DEFAULT_BUTTON_SCALE_PERCENT, updateField = true)
            }
        }
        val btnClose = Button(ctx).apply {
            text = "Tutup"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#3E91FF"))
            }
            setOnClickListener {
                commitField()
                hideKeyboard(this)
                onClose()
            }
        }
        footer.addView(
            btnReset,
            LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(6) }
        )
        footer.addView(
            btnClose,
            LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginStart = dp(6) }
        )
        root.addView(footer)

        card.addView(root)
        isBinding = false
        return card
    }

    fun createAddElementChooserPanel(
        baseContext: Context,
        onAddButton: () -> Unit,
        onAddJoystick: () -> Unit,
        onCancel: () -> Unit
    ): View {
        val ctx = ContextThemeWrapper(baseContext, R.style.Theme_PointerTest)
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val card = MaterialCardView(ctx).apply {
            radius = dp(20).toFloat()
            cardElevation = dp(8).toFloat()
            setCardBackgroundColor(Color.parseColor("#F51C1C1E"))
            strokeWidth = dp(1)
            strokeColor = Color.parseColor("#55FFFFFF")
        }

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        val title = TextView(ctx).apply {
            text = "Tambah Elemen Controller"
            setTextColor(Color.WHITE)
            textSize = 15f
            paint.isFakeBoldText = true
            setPadding(0, 0, 0, dp(10))
        }
        root.addView(title)

        fun makeChoiceButton(label: String, bgHex: String, onClick: () -> Unit): Button {
            return Button(ctx).apply {
                text = label
                textSize = 13f
                isAllCaps = false
                setTextColor(Color.WHITE)
                minHeight = dp(48)
                minimumHeight = dp(48)
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(Color.parseColor(bgHex))
                }
                setOnClickListener { onClick() }
            }
        }

        val btnAddButton = makeChoiceButton("+ Tombol (Keyboard / Klik / Edit / Hide)", "#3E91FF", onAddButton)
        root.addView(
            btnAddButton,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        )

        val btnAddJoystick = makeChoiceButton("+ Joystick WASD", "#0284C7", onAddJoystick)
        root.addView(
            btnAddJoystick,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        )

        val btnCancel = makeChoiceButton("Batal", "#2C2C2E", onCancel)
        root.addView(
            btnCancel,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        card.addView(root)
        return card
    }

    fun createJoystickConfigPanel(
        baseContext: Context,
        initialConfig: ControllerJoystickConfig,
        onConfigChanged: (ControllerJoystickConfig) -> Unit,
        onDelete: (String) -> Unit,
        onClose: () -> Unit
    ): View {
        val ctx = ContextThemeWrapper(baseContext, R.style.Theme_PointerTest)
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        var working = initialConfig
        var isBinding = true
        val finalizePendingEdits = ArrayList<() -> Unit>()

        val card = MaterialCardView(ctx).apply {
            radius = dp(22).toFloat()
            cardElevation = dp(8).toFloat()
            setCardBackgroundColor(Color.parseColor("#F51C1C1E"))
            strokeWidth = dp(1)
            strokeColor = Color.parseColor("#55FFFFFF")
        }

        val scroll = ScrollView(ctx)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        val tvHeader = TextView(ctx).apply {
            text = "Atur Joystick WASD"
            setTextColor(Color.WHITE)
            textSize = 15f
            paint.isFakeBoldText = true
        }
        root.addView(tvHeader)

        fun hideKeyboard(v: View) {
            try {
                val imm = ctx.getSystemService(InputMethodManager::class.java)
                imm?.hideSoftInputFromWindow(v.windowToken, 0)
            } catch (_: Throwable) {}
        }

        fun updateWorking(updated: ControllerJoystickConfig) {
            working = updated
            onConfigChanged(updated)
        }

        // Mode Joystick: Tetap vs Mengambang
        val tvModeLabel = TextView(ctx).apply {
            text = "Mode Joystick"
            setTextColor(Color.parseColor("#B0B0B5"))
            textSize = 12f
            setPadding(0, dp(10), 0, dp(4))
        }
        root.addView(tvModeLabel)

        val modeRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val modeButtons = mutableMapOf<ControllerJoystickMode, Button>()
        val floatingAreaSection = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun refreshModeUi() {
            for ((m, b) in modeButtons) {
                val active = (m == working.mode)
                b.background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(Color.parseColor(if (active) "#3E91FF" else "#2C2C2E"))
                }
            }
            floatingAreaSection.visibility =
                if (working.mode == ControllerJoystickMode.FLOATING) View.VISIBLE else View.GONE
        }

        val modeEntries = listOf(
            ControllerJoystickMode.FIXED to "Tetap",
            ControllerJoystickMode.FLOATING to "Mengambang"
        )
        for ((mode, title) in modeEntries) {
            val btn = Button(ctx).apply {
                text = title
                textSize = 12f
                isAllCaps = false
                setTextColor(Color.WHITE)
                minHeight = dp(40)
                minimumHeight = dp(40)
                setOnClickListener {
                    if (!isBinding && working.mode != mode) {
                        updateWorking(working.copy(mode = mode))
                        refreshModeUi()
                    }
                }
            }
            modeButtons[mode] = btn
            modeRow.addView(
                btn,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(4)
                }
            )
        }
        root.addView(modeRow)

        fun addNumericSliderControl(
            parent: LinearLayout,
            label: String,
            unit: String,
            minVal: Int,
            maxVal: Int,
            initialVal: Int,
            onValueChanged: (Int) -> Unit
        ) {
            val headerRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(10), 0, dp(2))
            }
            val tvTitle = TextView(ctx).apply {
                text = label
                setTextColor(Color.WHITE)
                textSize = 12f
            }
            headerRow.addView(
                tvTitle,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )

            var isSyncing = false
            lateinit var seekBar: SeekBar
            val etNumber = EditText(ctx).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                imeOptions = EditorInfo.IME_ACTION_DONE
                setText(initialVal.toString())
                setTextColor(Color.WHITE)
                setHintTextColor(Color.parseColor("#88FFFFFF"))
                textSize = 13f
                gravity = Gravity.CENTER
                setSelectAllOnFocus(true)
                minWidth = dp(64)
                minHeight = dp(38)
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(Color.parseColor("#2C2C2E"))
                    setStroke(dp(1), Color.parseColor("#44FFFFFF"))
                }
            }

            fun commitFieldValue() {
                val parsed = etNumber.text?.toString()?.trim()?.toIntOrNull()
                val clamped = (parsed ?: minVal).coerceIn(minVal, maxVal)
                isSyncing = true
                if (etNumber.text?.toString() != clamped.toString()) {
                    etNumber.setText(clamped.toString())
                    etNumber.setSelection(etNumber.text.length)
                }
                seekBar.progress = clamped - minVal
                isSyncing = false
                if (!isBinding) {
                    onValueChanged(clamped)
                }
            }
            finalizePendingEdits.add(::commitFieldValue)

            etNumber.setOnEditorActionListener { v, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    commitFieldValue()
                    v.clearFocus()
                    hideKeyboard(v)
                    true
                } else {
                    false
                }
            }
            etNumber.setOnFocusChangeListener { _, hasFocus ->
                if (!hasFocus) {
                    commitFieldValue()
                }
            }
            etNumber.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (isSyncing || isBinding) return
                    val parsed = s?.toString()?.trim()?.toIntOrNull() ?: return
                    if (parsed in minVal..maxVal) {
                        isSyncing = true
                        seekBar.progress = parsed - minVal
                        isSyncing = false
                        onValueChanged(parsed)
                    }
                }
            })

            headerRow.addView(
                etNumber,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(4)
                }
            )
            val tvUnit = TextView(ctx).apply {
                text = unit
                setTextColor(Color.parseColor("#B0B0B5"))
                textSize = 12f
            }
            headerRow.addView(tvUnit)
            parent.addView(headerRow)

            seekBar = SeekBar(ctx).apply {
                max = (maxVal - minVal).coerceAtLeast(1)
                progress = (initialVal - minVal).coerceIn(0, max)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, prog: Int, fromUser: Boolean) {
                        if (!fromUser || isSyncing || isBinding) return
                        val newVal = minVal + prog
                        isSyncing = true
                        etNumber.setText(newVal.toString())
                        etNumber.setSelection(etNumber.text.length)
                        isSyncing = false
                        onValueChanged(newVal)
                    }

                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {}
                })
            }
            parent.addView(seekBar)
        }

        // Zona Mati (default 20%)
        addNumericSliderControl(
            parent = root,
            label = "Zona Mati",
            unit = "%",
            minVal = ControllerJoystickConfig.MIN_DEADZONE_PERCENT,
            maxVal = ControllerJoystickConfig.MAX_DEADZONE_PERCENT,
            initialVal = working.deadzonePercent
        ) { v ->
            updateWorking(working.copy(deadzonePercent = v))
        }

        // Ukuran Joystick (kolom angka custom)
        addNumericSliderControl(
            parent = root,
            label = "Ukuran Joystick",
            unit = "dp",
            minVal = ControllerJoystickConfig.MIN_SIZE_DP,
            maxVal = ControllerJoystickConfig.MAX_SIZE_DP,
            initialVal = working.sizeDp
        ) { v ->
            updateWorking(working.copy(sizeDp = v))
        }

        // Transparansi (kolom angka custom)
        addNumericSliderControl(
            parent = root,
            label = "Transparansi (Opasitas)",
            unit = "%",
            minVal = ControllerJoystickConfig.MIN_ALPHA_PERCENT,
            maxVal = ControllerJoystickConfig.MAX_ALPHA_PERCENT,
            initialVal = working.alphaPercent
        ) { v ->
            updateWorking(working.copy(alphaPercent = v))
        }

        // Pengaturan Ukuran Area Sentuh Mengambang
        val tvAreaTitle = TextView(ctx).apply {
            text = "Ukuran Area Sentuh Mengambang"
            setTextColor(Color.parseColor("#B0B0B5"))
            textSize = 12f
            setPadding(0, dp(10), 0, 0)
        }
        floatingAreaSection.addView(tvAreaTitle)

        addNumericSliderControl(
            parent = floatingAreaSection,
            label = "Lebar Area",
            unit = "dp",
            minVal = ControllerJoystickConfig.MIN_AREA_SIZE_DP,
            maxVal = ControllerJoystickConfig.MAX_AREA_SIZE_DP,
            initialVal = working.areaWidthDp
        ) { v ->
            updateWorking(working.copy(areaWidthDp = v))
        }

        addNumericSliderControl(
            parent = floatingAreaSection,
            label = "Tinggi Area",
            unit = "dp",
            minVal = ControllerJoystickConfig.MIN_AREA_SIZE_DP,
            maxVal = ControllerJoystickConfig.MAX_AREA_SIZE_DP,
            initialVal = working.areaHeightDp
        ) { v ->
            updateWorking(working.copy(areaHeightDp = v))
        }
        root.addView(floatingAreaSection)
        refreshModeUi()

        // Opsi sentuh joystick menyentuh ujung = tahan terus
        val cbEdgeLock = CheckBox(ctx).apply {
            text = "Sentuh joystick menyentuh ujung = tahan terus"
            setTextColor(Color.WHITE)
            textSize = 12f
            isChecked = working.edgeLockEnabled
            setPadding(0, dp(8), 0, dp(4))
            setOnCheckedChangeListener { _, checked ->
                if (!isBinding) {
                    updateWorking(working.copy(edgeLockEnabled = checked))
                }
            }
        }
        root.addView(cbEdgeLock)

        // Tombol Bawah: Hapus & Tutup
        val footer = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        val btnDelete = Button(ctx).apply {
            text = "Hapus Joystick"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#B91C1C"))
            }
            setOnClickListener {
                hideKeyboard(this)
                onDelete(working.id)
            }
        }
        val btnClose = Button(ctx).apply {
            text = "Tutup"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#3E91FF"))
            }
            setOnClickListener {
                finalizePendingEdits.forEach { it() }
                hideKeyboard(this)
                onClose()
            }
        }
        footer.addView(
            btnDelete,
            LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(6) }
        )
        footer.addView(
            btnClose,
            LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginStart = dp(6) }
        )
        root.addView(footer)

        scroll.addView(root)
        card.addView(scroll)
        isBinding = false
        return card
    }
}
